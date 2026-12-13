/*
 * Motor de minado nativo: hilos pthread, contadores atomicos, colas de shares y muestras.
 * JNI se cruza solo en operaciones poco frecuentes; nunca por hash.
 *
 * Convenciones: ver sha256_portable.h (digest little-endian; "display order" = bytes invertidos;
 * el target del share son 32 bytes big-endian y un hash es valido si display <= target).
 */
#ifndef MINER_H
#define MINER_H

#include <stdint.h>

#include <vector>

namespace miner {

constexpr int kHeaderLen = 76; /* cabecera sin nonce (bytes 0..75) */
constexpr int kMaxThreads = 64;

bool has_sha_extension();
bool self_test();
double benchmark(int seconds); /* H/s de un hilo con la mejor implementacion disponible */

void start(int threads, uint64_t cpu_mask);
void stop();

/* headers = n_threads * 76 bytes; target32 = 32 bytes big-endian. Devuelve false si no coincide. */
bool set_job(uint64_t generation, const uint8_t *headers, int headers_len, const uint8_t *target32);
bool set_thread_header(int thread, uint64_t generation, const uint8_t *header76);
void set_power(int active_threads, int duty_percent);

uint64_t total_hashes();
uint64_t exhausted_mask();

/* Vacia la cola: triples [thread, generation, nonce]. */
void poll_shares(std::vector<uint64_t> &out);
/* Vacia el anillo: hashes de 32 bytes en display order concatenados. */
void poll_samples(std::vector<uint8_t> &out);
void best_hash(uint8_t out[32]);

} // namespace miner

#endif
