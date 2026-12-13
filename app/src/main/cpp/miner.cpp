#include "miner.h"

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cstring>
#include <deque>
#include <memory>
#include <mutex>
#include <thread>

#include <sched.h>

#if defined(__linux__)
#include <sys/auxv.h>
#endif

#include "sha256_arm.h"
#include "sha256_portable.h"

#if defined(__aarch64__) && !defined(HWCAP_SHA2)
#define HWCAP_SHA2 (1 << 6)
#endif

namespace miner {

namespace {

constexpr uint32_t kChunk = 8192;               // hashes entre comprobaciones (contador, duty, job)
constexpr uint32_t kSampleEvery = 1u << 20;     // una muestra periodica cada 2^20 hashes
constexpr size_t kMaxSamples = 512;
constexpr size_t kMaxShares = 1024;
constexpr int kMaxCandidates = 64;
constexpr uint64_t kNonceSpace = 1ull << 32;
constexpr int kPeriodMs = 100;

using Clock = std::chrono::steady_clock;

struct Impl {
    sha256d_scan_fn scan;
    sha256d_hash_fn hash;
    bool arm;
};

const Impl &impl() {
    static const Impl i = has_sha_extension()
                              ? Impl{sha256d_scan_arm, sha256d_hash_arm, true}
                              : Impl{sha256d_scan_portable, sha256d_hash_portable, false};
    return i;
}

struct ThreadCtx {
    std::atomic<uint64_t> hashes{0};
    std::atomic<uint64_t> ver{0}; // sube cada vez que cambia el header (o el target)
    // Protegidos por g_job_mu:
    bool has_header = false;
    uint64_t gen = 0;
    uint8_t header[kHeaderLen] = {0};
    std::thread th;
};

std::mutex g_ctl_mu; // start/stop y acceso al vector de hilos
std::vector<std::unique_ptr<ThreadCtx>> g_threads;
std::atomic<bool> g_stop{false};
std::atomic<int> g_active{0};
std::atomic<int> g_duty{100};
std::atomic<uint64_t> g_exhausted{0};

std::mutex g_job_mu;
uint8_t g_target[32] = {0};

std::mutex g_out_mu;
std::vector<uint64_t> g_shares;
std::deque<std::array<uint8_t, 32>> g_samples;
uint8_t g_best[32];
std::atomic<uint32_t> g_best_key{0xFFFFFFFFu};
// bestHash() antes de start() debe devolver "ninguno" (todo 0xFF).
const bool g_best_init = (std::memset(g_best, 0xFF, 32), true);

void reset_outputs() {
    std::lock_guard<std::mutex> lk(g_out_mu);
    g_shares.clear();
    g_samples.clear();
    std::memset(g_best, 0xFF, 32);
    g_best_key.store(0xFFFFFFFFu);
}

void push_sample_locked(const uint8_t display[32]) {
    std::array<uint8_t, 32> a;
    std::memcpy(a.data(), display, 32);
    g_samples.push_back(a);
    if (g_samples.size() > kMaxSamples) g_samples.pop_front();
}

void record_best_locked(const uint8_t display[32]) {
    if (std::memcmp(display, g_best, 32) < 0) {
        std::memcpy(g_best, display, 32);
        uint32_t key = (uint32_t)display[0] << 24 | (uint32_t)display[1] << 16 |
                       (uint32_t)display[2] << 8 | display[3];
        g_best_key.store(key);
    }
}

void display_of(const uint32_t mid[8], const uint32_t tail[3], uint32_t nonce, uint8_t display[32]) {
    uint32_t st[8];
    impl().hash(mid, tail, nonce, st);
    sha256_state_to_display(st, display);
}

void pin_thread(int idx, uint64_t mask) {
#if defined(__linux__)
    if (mask == 0) return;
    int count = __builtin_popcountll(mask);
    int want = idx % count;
    int cpu = -1;
    for (int b = 0, seen = 0; b < 64; b++) {
        if (mask & (1ull << b)) {
            if (seen == want) {
                cpu = b;
                break;
            }
            seen++;
        }
    }
    if (cpu < 0 || cpu >= CPU_SETSIZE) return;
    cpu_set_t set;
    CPU_ZERO(&set);
    CPU_SET(cpu, &set);
    sched_setaffinity(0, sizeof(set), &set); // 0 = hilo llamante; el fallo se ignora
#else
    (void)idx;
    (void)mask;
#endif
}

void sleep_ms(int ms) { std::this_thread::sleep_for(std::chrono::milliseconds(ms)); }

void worker(ThreadCtx *c, int idx, uint64_t cpu_mask) {
    pin_thread(idx, cpu_mask);
    const Impl &im = impl();

    uint64_t seen = ~0ull;
    bool have = false;
    uint64_t gen = 0;
    uint64_t next = 0; // siguiente nonce a probar (0..2^32)
    uint32_t mid[8] = {0}, tail[3] = {0};
    uint8_t target[32] = {0};
    uint32_t threshold = 0;
    uint64_t since_sample = 0;
    auto period_start = Clock::now();

    while (!g_stop.load(std::memory_order_relaxed)) {
        uint64_t v = c->ver.load(std::memory_order_acquire);
        if (v != seen) {
            uint8_t header[kHeaderLen];
            {
                std::lock_guard<std::mutex> lk(g_job_mu);
                have = c->has_header;
                gen = c->gen;
                std::memcpy(header, c->header, kHeaderLen);
                std::memcpy(target, g_target, 32);
            }
            seen = v;
            threshold = (uint32_t)target[0] << 24 | (uint32_t)target[1] << 16 |
                        (uint32_t)target[2] << 8 | target[3];
            if (have) {
                sha256_midstate(header, mid); // primeros 64 bytes
                sha256_header_tail(header, tail);
            }
            next = 0;
            since_sample = 0;
            g_exhausted.fetch_and(~(1ull << idx));
            period_start = Clock::now();
            continue;
        }

        if (!have || idx >= g_active.load(std::memory_order_relaxed)) {
            sleep_ms(10);
            period_start = Clock::now();
            continue;
        }

        if (next >= kNonceSpace) { // espacio de nonces agotado: esperar nuevo header
            g_exhausted.fetch_or(1ull << idx);
            sleep_ms(5);
            continue;
        }

        uint64_t remaining = kNonceSpace - next;
        uint32_t count = remaining < kChunk ? (uint32_t)remaining : kChunk;
        uint32_t first = (uint32_t)next;

        uint32_t cand[kMaxCandidates];
        uint32_t processed = 0, best_key = 0xFFFFFFFFu, best_nonce = first;
        int n = im.scan(mid, tail, first, count, threshold, cand, kMaxCandidates, &processed, &best_key,
                        &best_nonce);
        c->hashes.fetch_add(processed, std::memory_order_relaxed);
        next += processed;
        since_sample += processed;

        if (n > 0) {
            for (int i = 0; i < n; i++) {
                uint8_t display[32];
                display_of(mid, tail, cand[i], display);
                bool ok = std::memcmp(display, target, 32) <= 0;
                // Con dificultad < 1 el prefiltro deja pasar mas que los "casi share" (32 bits altos
                // a cero): solo esos o los shares reales entran en la cola de muestras.
                bool near = display[0] == 0 && display[1] == 0 && display[2] == 0 && display[3] == 0;
                if (!ok && !near) continue; // el mejor hash ya lo cubre best_key del escaneo
                std::lock_guard<std::mutex> lk(g_out_mu);
                push_sample_locked(display); // "casi share" / share
                record_best_locked(display);
                if (ok && g_shares.size() < kMaxShares * 3) {
                    g_shares.push_back((uint64_t)idx);
                    g_shares.push_back(gen);
                    g_shares.push_back((uint64_t)cand[i]);
                }
            }
        }
        if (best_key < g_best_key.load(std::memory_order_relaxed)) {
            uint8_t display[32];
            display_of(mid, tail, best_nonce, display);
            std::lock_guard<std::mutex> lk(g_out_mu);
            record_best_locked(display);
        }
        if (since_sample >= kSampleEvery) {
            since_sample = 0;
            uint8_t display[32];
            display_of(mid, tail, (uint32_t)(next - 1), display);
            std::lock_guard<std::mutex> lk(g_out_mu);
            push_sample_locked(display);
            record_best_locked(display);
        }

        // Ciclo de trabajo: minar duty ms de cada periodo de ~100 ms y dormir el resto.
        int duty = g_duty.load(std::memory_order_relaxed);
        if (duty < 100) {
            if (duty < 1) duty = 1;
            auto now = Clock::now();
            auto busy = std::chrono::duration_cast<std::chrono::milliseconds>(now - period_start);
            if (busy.count() >= duty) {
                sleep_ms(kPeriodMs - duty);
                period_start = Clock::now();
            }
        }
    }
}

bool hex_to_bytes(const char *hex, uint8_t *out, size_t n) {
    auto val = [](char ch) -> int {
        if (ch >= '0' && ch <= '9') return ch - '0';
        if (ch >= 'a' && ch <= 'f') return ch - 'a' + 10;
        if (ch >= 'A' && ch <= 'F') return ch - 'A' + 10;
        return -1;
    };
    if (std::strlen(hex) != n * 2) return false;
    for (size_t i = 0; i < n; i++) {
        int a = val(hex[2 * i]), b = val(hex[2 * i + 1]);
        if (a < 0 || b < 0) return false;
        out[i] = (uint8_t)(a << 4 | b);
    }
    return true;
}

// Cabecera del bloque genesis en wire layout (80 bytes). Merkle root en orden interno
// (inverso del mostrado 4a5e1e4b...a33b); ntime 1231006505 = 0x495FAB29; nbits 0x1d00ffff;
// nonce 2083236893 = 0x7C2BAC1D.
const char kGenesisHeaderHex[] =
    "01000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "3ba3edfd7a7b12b27ac72c3e67768f617fc81bc3888a51323a9fb8aa4b1e5e4a"
    "29ab5f49"
    "ffff001d"
    "1dac2b7c";
const char kGenesisHashHex[] = "000000000019d6689c085ae165831e934ff763ae46a2a6c172b3f1b60a8ce26f";
constexpr uint32_t kGenesisNonce = 2083236893u;

bool test_impl(sha256d_scan_fn scan, sha256d_hash_fn hash) {
    uint8_t header[80], expected[32];
    if (!hex_to_bytes(kGenesisHeaderHex, header, 80)) return false;
    if (!hex_to_bytes(kGenesisHashHex, expected, 32)) return false;
    uint32_t mid[8], tail[3];
    sha256_midstate(header, mid);
    sha256_header_tail(header, tail);

    uint32_t st[8];
    hash(mid, tail, kGenesisNonce, st);
    uint8_t display[32];
    sha256_state_to_display(st, display);
    if (std::memcmp(display, expected, 32) != 0) return false;

    // Target nbits 0x1d00ffff = 0x00000000FFFF0000...0000 (big-endian).
    uint8_t target[32] = {0};
    target[4] = 0xFF;
    target[5] = 0xFF;
    if (std::memcmp(display, target, 32) > 0) return false;

    uint32_t cand[kMaxCandidates], processed = 0, bk = 0, bn = 0;
    const uint32_t first = kGenesisNonce - 5000;
    int n = scan(mid, tail, first, 10000, 0u, cand, kMaxCandidates, &processed, &bk, &bn);
    if (processed != 10000) return false;
    bool found = false;
    for (int i = 0; i < n; i++)
        if (cand[i] == kGenesisNonce) found = true;
    return found && bn == kGenesisNonce && bk == 0;
}

} // namespace

bool has_sha_extension() {
#if defined(__aarch64__) && defined(__linux__)
    return (getauxval(AT_HWCAP) & HWCAP_SHA2) != 0 && sha256_arm_compiled() != 0;
#else
    return false;
#endif
}

bool self_test() {
    // SHA-256d completo portable sobre los 80 bytes.
    uint8_t header[80], expected[32];
    if (!hex_to_bytes(kGenesisHeaderHex, header, 80)) return false;
    if (!hex_to_bytes(kGenesisHashHex, expected, 32)) return false;
    uint8_t digest[32], display[32];
    sha256d_portable(header, 80, digest);
    sha256_digest_to_display(digest, display);
    if (std::memcmp(display, expected, 32) != 0) return false;

    if (!test_impl(sha256d_scan_portable, sha256d_hash_portable)) return false;
    if (has_sha_extension() && !test_impl(sha256d_scan_arm, sha256d_hash_arm)) return false;
    return true;
}

double benchmark(int seconds) {
    seconds = std::max(1, std::min(seconds, 60));
    const Impl &im = impl();
    uint8_t header[kHeaderLen];
    for (int i = 0; i < kHeaderLen; i++) header[i] = (uint8_t)(i * 7 + 1);
    uint32_t mid[8], tail[3];
    sha256_midstate(header, mid);
    sha256_header_tail(header, tail);

    uint64_t total = 0;
    uint32_t nonce = 0;
    uint32_t cand[kMaxCandidates];
    auto t0 = Clock::now();
    double elapsed = 0;
    do {
        uint32_t processed = 0, bk = 0, bn = 0;
        im.scan(mid, tail, nonce, 65536, 0u, cand, kMaxCandidates, &processed, &bk, &bn);
        nonce += processed;
        total += processed;
        elapsed = std::chrono::duration<double>(Clock::now() - t0).count();
    } while (elapsed < seconds);
    return elapsed > 0 ? (double)total / elapsed : 0.0;
}

void stop() {
    std::lock_guard<std::mutex> lk(g_ctl_mu);
    g_stop.store(true);
    for (auto &t : g_threads)
        if (t->th.joinable()) t->th.join();
    g_threads.clear();
    g_exhausted.store(0);
    g_active.store(0);
}

void start(int threads, uint64_t cpu_mask) {
    stop();
    std::lock_guard<std::mutex> lk(g_ctl_mu);
    threads = std::max(1, std::min(threads, kMaxThreads));
    reset_outputs();
    g_stop.store(false);
    g_active.store(threads);
    g_duty.store(100);
    g_exhausted.store(0);
    for (int i = 0; i < threads; i++) g_threads.push_back(std::make_unique<ThreadCtx>());
    for (int i = 0; i < threads; i++) {
        ThreadCtx *c = g_threads[i].get();
        c->th = std::thread(worker, c, i, cpu_mask);
    }
}

bool set_job(uint64_t generation, const uint8_t *headers, int headers_len, const uint8_t *target32) {
    std::lock_guard<std::mutex> lk(g_ctl_mu);
    int n = (int)g_threads.size();
    if (n == 0 || headers_len != n * kHeaderLen) return false;
    {
        std::lock_guard<std::mutex> jl(g_job_mu);
        std::memcpy(g_target, target32, 32);
        for (int i = 0; i < n; i++) {
            ThreadCtx *c = g_threads[i].get();
            std::memcpy(c->header, headers + (size_t)i * kHeaderLen, kHeaderLen);
            c->gen = generation;
            c->has_header = true;
        }
    }
    for (int i = 0; i < n; i++) g_threads[i]->ver.fetch_add(1, std::memory_order_release);
    return true;
}

bool set_thread_header(int thread, uint64_t generation, const uint8_t *header76) {
    std::lock_guard<std::mutex> lk(g_ctl_mu);
    if (thread < 0 || thread >= (int)g_threads.size()) return false;
    ThreadCtx *c = g_threads[thread].get();
    {
        std::lock_guard<std::mutex> jl(g_job_mu);
        std::memcpy(c->header, header76, kHeaderLen);
        c->gen = generation;
        c->has_header = true;
    }
    c->ver.fetch_add(1, std::memory_order_release);
    return true;
}

void set_power(int active_threads, int duty_percent) {
    g_active.store(std::max(0, std::min(active_threads, kMaxThreads)));
    g_duty.store(std::max(1, std::min(duty_percent, 100)));
}

uint64_t total_hashes() {
    std::lock_guard<std::mutex> lk(g_ctl_mu);
    uint64_t t = 0;
    for (auto &c : g_threads) t += c->hashes.load(std::memory_order_relaxed);
    return t;
}

uint64_t exhausted_mask() { return g_exhausted.load(); }

void poll_shares(std::vector<uint64_t> &out) {
    std::lock_guard<std::mutex> lk(g_out_mu);
    out.swap(g_shares);
    g_shares.clear();
}

void poll_samples(std::vector<uint8_t> &out) {
    std::lock_guard<std::mutex> lk(g_out_mu);
    out.clear();
    out.reserve(g_samples.size() * 32);
    for (auto &s : g_samples) out.insert(out.end(), s.begin(), s.end());
    g_samples.clear();
}

void best_hash(uint8_t out[32]) {
    std::lock_guard<std::mutex> lk(g_out_mu);
    std::memcpy(out, g_best, 32);
}

} // namespace miner
