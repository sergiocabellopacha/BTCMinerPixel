/*
 * Prueba en PC del camino portable (no prueba ARM SHA2 ni los hilos).
 *   gcc -O2 -o host_test host_test.c ../sha256_portable.c && ./host_test
 */
#include <stdio.h>
#include <string.h>

#include "../sha256_portable.h"

static int hex_to_bytes(const char *hex, uint8_t *out, size_t n) {
    if (strlen(hex) != n * 2) return 0;
    for (size_t i = 0; i < n; i++) {
        unsigned v;
        if (sscanf(hex + 2 * i, "%2x", &v) != 1) return 0;
        out[i] = (uint8_t)v;
    }
    return 1;
}

static int failures = 0;
#define CHECK(cond, msg)                                  \
    do {                                                  \
        if (!(cond)) {                                    \
            printf("FAIL: %s\n", msg);                    \
            failures++;                                   \
        } else {                                          \
            printf("ok:   %s\n", msg);                    \
        }                                                 \
    } while (0)

int main(void) {
    /* Merkle root mostrada (display) 4a5e1e4baab89f3a32518a88c31bc87f618f76673e2cc77ab2127b7afdeda33b;
       en la cabecera va invertida. */
    const char *merkle_display = "4a5e1e4baab89f3a32518a88c31bc87f618f76673e2cc77ab2127b7afdeda33b";
    const char *hash_display = "000000000019d6689c085ae165831e934ff763ae46a2a6c172b3f1b60a8ce26f";
    const uint32_t genesis_nonce = 2083236893u;

    uint8_t header[80] = {0}, merkle[32], expected[32];
    hex_to_bytes(merkle_display, merkle, 32);
    hex_to_bytes(hash_display, expected, 32);
    header[0] = 1; /* version 1 LE */
    /* prevhash = 32 ceros (bytes 4..35) */
    for (int i = 0; i < 32; i++) header[36 + i] = merkle[31 - i];
    uint32_t ntime = 1231006505u, nbits = 0x1d00ffffu;
    for (int i = 0; i < 4; i++) {
        header[68 + i] = (uint8_t)(ntime >> (8 * i));
        header[72 + i] = (uint8_t)(nbits >> (8 * i));
        header[76 + i] = (uint8_t)(genesis_nonce >> (8 * i));
    }

    /* SHA-256("abc") */
    uint8_t abc[32], abc_exp[32];
    sha256_hash_portable((const uint8_t *)"abc", 3, abc);
    hex_to_bytes("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", abc_exp, 32);
    CHECK(memcmp(abc, abc_exp, 32) == 0, "SHA-256(\"abc\")");

    /* SHA-256d completo de la cabecera genesis */
    uint8_t digest[32], display[32];
    sha256d_portable(header, 80, digest);
    sha256_digest_to_display(digest, display);
    CHECK(memcmp(display, expected, 32) == 0, "SHA-256d genesis (display order)");

    /* Midstate + hash de un nonce */
    uint32_t mid[8], tail[3], st[8];
    sha256_midstate(header, mid);
    sha256_header_tail(header, tail);
    sha256d_hash_portable(mid, tail, genesis_nonce, st);
    sha256_state_to_display(st, display);
    CHECK(memcmp(display, expected, 32) == 0, "midstate hash genesis");
    CHECK(st[7] == 0, "H7 == 0 (32 bits altos cero)");

    /* Bucle de escaneo */
    uint32_t cand[64], processed = 0, bk = 0, bn = 0;
    int n = sha256d_scan_portable(mid, tail, genesis_nonce - 5000u, 10000u, 0u, cand, 64,
                                  &processed, &bk, &bn);
    int found = 0;
    for (int i = 0; i < n; i++)
        if (cand[i] == genesis_nonce) found = 1;
    CHECK(processed == 10000u, "scan processed count");
    CHECK(found, "scan encuentra el nonce 2083236893");
    CHECK(bk == 0 && bn == genesis_nonce, "scan best key/nonce");

    printf(failures ? "RESULT: FAIL (%d)\n" : "RESULT: PASS\n", failures);
    return failures ? 1 : 0;
}
