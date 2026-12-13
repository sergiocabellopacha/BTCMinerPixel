#include "sha256_portable.h"

#include <string.h>

const uint32_t sha256_iv[8] = {0x6a09e667u, 0xbb67ae85u, 0x3c6ef372u, 0xa54ff53au,
                               0x510e527fu, 0x9b05688cu, 0x1f83d9abu, 0x5be0cd19u};

const uint32_t sha256_k[64] = {
    0x428a2f98u, 0x71374491u, 0xb5c0fbcfu, 0xe9b5dba5u, 0x3956c25bu, 0x59f111f1u, 0x923f82a4u,
    0xab1c5ed5u, 0xd807aa98u, 0x12835b01u, 0x243185beu, 0x550c7dc3u, 0x72be5d74u, 0x80deb1feu,
    0x9bdc06a7u, 0xc19bf174u, 0xe49b69c1u, 0xefbe4786u, 0x0fc19dc6u, 0x240ca1ccu, 0x2de92c6fu,
    0x4a7484aau, 0x5cb0a9dcu, 0x76f988dau, 0x983e5152u, 0xa831c66du, 0xb00327c8u, 0xbf597fc7u,
    0xc6e00bf3u, 0xd5a79147u, 0x06ca6351u, 0x14292967u, 0x27b70a85u, 0x2e1b2138u, 0x4d2c6dfcu,
    0x53380d13u, 0x650a7354u, 0x766a0abbu, 0x81c2c92eu, 0x92722c85u, 0xa2bfe8a1u, 0xa81a664bu,
    0xc24b8b70u, 0xc76c51a3u, 0xd192e819u, 0xd6990624u, 0xf40e3585u, 0x106aa070u, 0x19a4c116u,
    0x1e376c08u, 0x2748774cu, 0x34b0bcb5u, 0x391c0cb3u, 0x4ed8aa4au, 0x5b9cca4fu, 0x682e6ff3u,
    0x748f82eeu, 0x78a5636fu, 0x84c87814u, 0x8cc70208u, 0x90befffau, 0xa4506cebu, 0xbef9a3f7u,
    0xc67178f2u};

#define ROR32(x, n) (((x) >> (n)) | ((x) << (32 - (n))))

void sha256_compress_words_portable(uint32_t state[8], const uint32_t win[16]) {
    uint32_t w[64];
    for (int i = 0; i < 16; i++) w[i] = win[i];
    for (int i = 16; i < 64; i++) {
        uint32_t s0 = ROR32(w[i - 15], 7) ^ ROR32(w[i - 15], 18) ^ (w[i - 15] >> 3);
        uint32_t s1 = ROR32(w[i - 2], 17) ^ ROR32(w[i - 2], 19) ^ (w[i - 2] >> 10);
        w[i] = w[i - 16] + s0 + w[i - 7] + s1;
    }
    uint32_t a = state[0], b = state[1], c = state[2], d = state[3];
    uint32_t e = state[4], f = state[5], g = state[6], h = state[7];
    for (int i = 0; i < 64; i++) {
        uint32_t S1 = ROR32(e, 6) ^ ROR32(e, 11) ^ ROR32(e, 25);
        uint32_t ch = (e & f) ^ (~e & g);
        uint32_t t1 = h + S1 + ch + sha256_k[i] + w[i];
        uint32_t S0 = ROR32(a, 2) ^ ROR32(a, 13) ^ ROR32(a, 22);
        uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
        uint32_t t2 = S0 + maj;
        h = g;
        g = f;
        f = e;
        e = d + t1;
        d = c;
        c = b;
        b = a;
        a = t1 + t2;
    }
    state[0] += a;
    state[1] += b;
    state[2] += c;
    state[3] += d;
    state[4] += e;
    state[5] += f;
    state[6] += g;
    state[7] += h;
}

static uint32_t load_be32(const uint8_t *p) {
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) | ((uint32_t)p[2] << 8) | p[3];
}

void sha256_compress_bytes_portable(uint32_t state[8], const uint8_t block[64]) {
    uint32_t w[16];
    for (int i = 0; i < 16; i++) w[i] = load_be32(block + 4 * i);
    sha256_compress_words_portable(state, w);
}

void sha256_state_to_digest(const uint32_t st[8], uint8_t out[32]) {
    for (int i = 0; i < 8; i++) {
        out[4 * i] = (uint8_t)(st[i] >> 24);
        out[4 * i + 1] = (uint8_t)(st[i] >> 16);
        out[4 * i + 2] = (uint8_t)(st[i] >> 8);
        out[4 * i + 3] = (uint8_t)st[i];
    }
}

void sha256_digest_to_display(const uint8_t digest[32], uint8_t out[32]) {
    for (int i = 0; i < 32; i++) out[i] = digest[31 - i];
}

void sha256_state_to_display(const uint32_t st[8], uint8_t out[32]) {
    uint8_t d[32];
    sha256_state_to_digest(st, d);
    sha256_digest_to_display(d, out);
}

void sha256_hash_portable(const uint8_t *data, size_t len, uint8_t out[32]) {
    uint32_t st[8];
    memcpy(st, sha256_iv, 32);
    size_t i = 0;
    for (; i + 64 <= len; i += 64) sha256_compress_bytes_portable(st, data + i);
    uint8_t buf[128];
    size_t rem = len - i;
    if (rem) memcpy(buf, data + i, rem);
    buf[rem] = 0x80;
    size_t padlen = (rem < 56) ? 64 : 128;
    memset(buf + rem + 1, 0, padlen - rem - 1);
    uint64_t bits = (uint64_t)len * 8u;
    for (int k = 0; k < 8; k++) buf[padlen - 1 - k] = (uint8_t)(bits >> (8 * k));
    sha256_compress_bytes_portable(st, buf);
    if (padlen == 128) sha256_compress_bytes_portable(st, buf + 64);
    sha256_state_to_digest(st, out);
}

void sha256d_portable(const uint8_t *data, size_t len, uint8_t out[32]) {
    uint8_t first[32];
    sha256_hash_portable(data, len, first);
    sha256_hash_portable(first, 32, out);
}

void sha256_midstate(const uint8_t header64[64], uint32_t mid[8]) {
    memcpy(mid, sha256_iv, 32);
    sha256_compress_bytes_portable(mid, header64);
}

void sha256_header_tail(const uint8_t header76[76], uint32_t tail[3]) {
    for (int i = 0; i < 3; i++) tail[i] = load_be32(header76 + 64 + 4 * i);
}

#define SHA_COMPRESS(st, w) sha256_compress_words_portable((st), (w))
#define SHA_HASH_NAME sha256d_hash_portable
#define SHA_SCAN_NAME sha256d_scan_portable
#include "sha256_scan_impl.h"
