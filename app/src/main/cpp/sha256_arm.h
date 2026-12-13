/*
 * Version con extensiones SHA2 de ARMv8. Este fichero se compila con -march=armv8-a+crypto, asi que
 * NO se puede llamar a estas funciones sin comprobar antes HWCAP_SHA2 en tiempo de ejecucion
 * (ver miner.cpp). Si no se compila con SHA2 (otra ABI), son stubs que delegan en la portable y
 * sha256_arm_compiled() devuelve 0.
 */
#ifndef SHA256_ARM_H
#define SHA256_ARM_H

#include <stdint.h>

#include "sha256_portable.h"

#ifdef __cplusplus
extern "C" {
#endif

int sha256_arm_compiled(void);

void sha256_compress_words_arm(uint32_t state[8], const uint32_t w[16]);

void sha256d_hash_arm(const uint32_t mid[8], const uint32_t tail[3], uint32_t nonce,
                      uint32_t out_state[8]);

int sha256d_scan_arm(const uint32_t mid[8], const uint32_t tail[3], uint32_t first,
                     uint32_t count, uint32_t threshold, uint32_t *out, int max_out,
                     uint32_t *processed, uint32_t *best_key, uint32_t *best_nonce);

#ifdef __cplusplus
}
#endif

#endif /* SHA256_ARM_H */
