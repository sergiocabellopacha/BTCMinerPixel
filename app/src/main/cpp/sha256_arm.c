#include "sha256_arm.h"

#if defined(__aarch64__) && defined(__ARM_FEATURE_SHA2)

#include <arm_neon.h>

int sha256_arm_compiled(void) { return 1; }

#if defined(__clang__)
#define SHA_UNROLL _Pragma("clang loop unroll(full)")
#else
#define SHA_UNROLL
#endif

void sha256_compress_words_arm(uint32_t state[8], const uint32_t w[16]) {
    uint32x4_t abcd = vld1q_u32(&state[0]);
    uint32x4_t efgh = vld1q_u32(&state[4]);
    const uint32x4_t abcd_save = abcd;
    const uint32x4_t efgh_save = efgh;
    uint32x4_t msg[4];
    msg[0] = vld1q_u32(w);
    msg[1] = vld1q_u32(w + 4);
    msg[2] = vld1q_u32(w + 8);
    msg[3] = vld1q_u32(w + 12);

    SHA_UNROLL
    for (int i = 0; i < 16; i++) {
        uint32x4_t cur;
        if (i < 4) {
            cur = msg[i];
        } else {
            /* W[4i..4i+3] a partir de las cuatro palabras de 4 anteriores (buffer rotativo). */
            uint32x4_t t = vsha256su0q_u32(msg[i & 3], msg[(i + 1) & 3]);
            cur = vsha256su1q_u32(t, msg[(i + 2) & 3], msg[(i + 3) & 3]);
            msg[i & 3] = cur;
        }
        uint32x4_t wk = vaddq_u32(cur, vld1q_u32(&sha256_k[4 * i]));
        uint32x4_t prev_abcd = abcd;
        abcd = vsha256hq_u32(abcd, efgh, wk);
        efgh = vsha256h2q_u32(efgh, prev_abcd, wk);
    }

    vst1q_u32(&state[0], vaddq_u32(abcd, abcd_save));
    vst1q_u32(&state[4], vaddq_u32(efgh, efgh_save));
}

#define SHA_COMPRESS(st, w) sha256_compress_words_arm((st), (w))
#define SHA_HASH_NAME sha256d_hash_arm
#define SHA_SCAN_NAME sha256d_scan_arm
#include "sha256_scan_impl.h"

#else /* sin SHA2 en tiempo de compilacion: stubs */

int sha256_arm_compiled(void) { return 0; }

void sha256_compress_words_arm(uint32_t state[8], const uint32_t w[16]) {
    sha256_compress_words_portable(state, w);
}

void sha256d_hash_arm(const uint32_t mid[8], const uint32_t tail[3], uint32_t nonce,
                      uint32_t out_state[8]) {
    sha256d_hash_portable(mid, tail, nonce, out_state);
}

int sha256d_scan_arm(const uint32_t mid[8], const uint32_t tail[3], uint32_t first,
                     uint32_t count, uint32_t threshold, uint32_t *out, int max_out,
                     uint32_t *processed, uint32_t *best_key, uint32_t *best_nonce) {
    return sha256d_scan_portable(mid, tail, first, count, threshold, out, max_out, processed,
                                 best_key, best_nonce);
}

#endif
