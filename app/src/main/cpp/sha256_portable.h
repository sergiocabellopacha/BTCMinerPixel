/*
 * SHA-256 / SHA-256d portable (C11) + helpers para escanear nonces de una cabecera Bitcoin.
 *
 * CONVENCIONES DE BYTES (importante):
 *  - La cabecera de 80 bytes va en "wire layout" (little-endian por campos). El nonce son los
 *    bytes 76..79, little-endian.
 *  - SHA-256 produce un digest de 32 bytes (palabras de estado H0..H7 serializadas big-endian).
 *    Bitcoin interpreta ese digest como un numero de 256 bits LITTLE-ENDIAN: el byte digest[31]
 *    es el mas significativo. Por eso, para MOSTRAR un hash o COMPARARLO con un target hay que
 *    invertir los bytes ("display order": ceros a la izquierda, big-endian).
 *  - El target del share se pasa como 32 bytes big-endian; valido si display <= target (memcmp).
 *  - "Palabra alta cero" = digest[28..31] == 0 == estado H7 == 0. Como valor numerico, los 32
 *    bits altos del hash son bswap32(H7) (= display[0..3] leidos big-endian).
 */
#ifndef SHA256_PORTABLE_H
#define SHA256_PORTABLE_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

extern const uint32_t sha256_iv[8];
extern const uint32_t sha256_k[64];

/* Una compresion. w = 16 palabras del bloque ya interpretadas big-endian (valores de host). */
void sha256_compress_words_portable(uint32_t state[8], const uint32_t w[16]);
void sha256_compress_bytes_portable(uint32_t state[8], const uint8_t block[64]);

/* SHA-256 de un buffer cualquiera y SHA-256d (doble). */
void sha256_hash_portable(const uint8_t *data, size_t len, uint8_t out[32]);
void sha256d_portable(const uint8_t *data, size_t len, uint8_t out[32]);

/* Midstate: estado tras comprimir los primeros 64 bytes de la cabecera (no depende del nonce). */
void sha256_midstate(const uint8_t header64[64], uint32_t mid[8]);
/* Palabras w0..w2 del segundo bloque (bytes 64..75 de la cabecera, cargados big-endian). */
void sha256_header_tail(const uint8_t header76[76], uint32_t tail[3]);

/* Estado final (H0..H7) -> digest de 32 bytes, y digest -> orden de visualizacion (invertido). */
void sha256_state_to_digest(const uint32_t st[8], uint8_t out[32]);
void sha256_digest_to_display(const uint8_t digest[32], uint8_t out[32]);
/* Atajo: estado final -> display order. */
void sha256_state_to_display(const uint32_t st[8], uint8_t out[32]);

/*
 * Hash de un solo nonce: out_state = estado final de SHA-256d(cabecera con ese nonce).
 * mid/tail vienen de sha256_midstate / sha256_header_tail. Siempre 2 compresiones.
 */
void sha256d_hash_portable(const uint32_t mid[8], const uint32_t tail[3], uint32_t nonce,
                           uint32_t out_state[8]);

/*
 * Escanea nonces first, first+1, ..., first+count-1 (aritmetica mod 2^32; el llamador evita el
 * desbordamiento si no lo quiere).
 *  - Rechazo rapido: guarda en out[] los nonces con bswap32(H7) <= threshold (32 bits altos del
 *    target de share, big-endian; maximo max_out; si se llena,
 *    se detiene y *processed indica cuantos nonces se llegaron a evaluar).
 *  - *best_key / *best_nonce: menor valor de bswap32(H7) visto (32 bits altos numericos del hash).
 * Devuelve el numero de candidatos escritos en out[].
 */
int sha256d_scan_portable(const uint32_t mid[8], const uint32_t tail[3], uint32_t first,
                          uint32_t count, uint32_t threshold, uint32_t *out, int max_out,
                          uint32_t *processed, uint32_t *best_key, uint32_t *best_nonce);

typedef int (*sha256d_scan_fn)(const uint32_t *mid, const uint32_t *tail, uint32_t first,
                               uint32_t count, uint32_t threshold, uint32_t *out, int max_out,
                               uint32_t *processed, uint32_t *best_key, uint32_t *best_nonce);
typedef void (*sha256d_hash_fn)(const uint32_t *mid, const uint32_t *tail, uint32_t nonce,
                                uint32_t *out_state);

#ifdef __cplusplus
}
#endif

#endif /* SHA256_PORTABLE_H */
