/*
 * Plantilla del bucle de escaneo SHA-256d con midstate. Se incluye desde sha256_portable.c y
 * sha256_arm.c; antes de incluirla hay que definir:
 *   SHA_COMPRESS(state, words)  - funcion de compresion (uint32_t state[8], const uint32_t w[16])
 *   SHA_HASH_NAME               - nombre de la funcion de hash de un nonce
 *   SHA_SCAN_NAME               - nombre de la funcion de escaneo
 * Sin include guard a proposito.
 */
#include <string.h>

#include "sha256_portable.h"

#define SHA_BSWAP32(x) __builtin_bswap32(x)

static inline void sha_prepare_block2(uint32_t w[16], const uint32_t tail[3]) {
    w[0] = tail[0];
    w[1] = tail[1];
    w[2] = tail[2];
    w[3] = 0; /* nonce, se rellena por iteracion */
    w[4] = 0x80000000u;
    for (int i = 5; i < 15; i++) w[i] = 0;
    w[15] = 640; /* 80 bytes * 8 bits */
}

static inline void sha_prepare_block_second(uint32_t w2[16]) {
    w2[8] = 0x80000000u;
    for (int i = 9; i < 15; i++) w2[i] = 0;
    w2[15] = 256; /* 32 bytes * 8 bits */
}

void SHA_HASH_NAME(const uint32_t mid[8], const uint32_t tail[3], uint32_t nonce,
                   uint32_t out_state[8]) {
    uint32_t w[16], w2[16], s[8];
    sha_prepare_block2(w, tail);
    sha_prepare_block_second(w2);
    /* El nonce va en la cabecera como 4 bytes little-endian; cargado big-endian = bswap32. */
    w[3] = SHA_BSWAP32(nonce);
    memcpy(s, mid, 32);
    SHA_COMPRESS(s, w);
    memcpy(w2, s, 32);
    memcpy(out_state, sha256_iv, 32);
    SHA_COMPRESS(out_state, w2);
}

int SHA_SCAN_NAME(const uint32_t mid[8], const uint32_t tail[3], uint32_t first, uint32_t count,
                  uint32_t threshold, uint32_t *out, int max_out, uint32_t *processed, uint32_t *best_key,
                  uint32_t *best_nonce) {
    uint32_t w[16], w2[16], s[8], h[8];
    int n = 0;
    uint32_t bk = 0xFFFFFFFFu, bn = first;
    sha_prepare_block2(w, tail);
    sha_prepare_block_second(w2);
    for (uint32_t i = 0; i < count; i++) {
        uint32_t nonce = first + i;
        w[3] = SHA_BSWAP32(nonce);
        memcpy(s, mid, 32);
        SHA_COMPRESS(s, w);
        memcpy(w2, s, 32);
        memcpy(h, sha256_iv, 32);
        SHA_COMPRESS(h, w2);
        uint32_t key = SHA_BSWAP32(h[7]);
        if (key < bk) {
            bk = key;
            bn = nonce;
        }
        if (key <= threshold) { /* rechazo rapido: 32 bits altos del hash <= 32 bits altos del target */
            out[n++] = nonce;
            if (n >= max_out) {
                *processed = i + 1;
                *best_key = bk;
                *best_nonce = bn;
                return n;
            }
        }
    }
    *processed = count;
    *best_key = bk;
    *best_nonce = bn;
    return n;
}
