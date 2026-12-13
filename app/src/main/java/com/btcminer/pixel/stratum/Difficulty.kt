package com.btcminer.pixel.stratum

import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.security.MessageDigest

/** Difficulty-1 target: 0x00000000FFFF0000...0000 (256 bits). */
val DIFF1_TARGET: BigInteger = BigInteger.valueOf(0xFFFF).shiftLeft(208)

private val MAX_TARGET: BigInteger = BigInteger.ONE.shiftLeft(256).subtract(BigInteger.ONE)

/** Double SHA-256 of [bytes] (raw digest order, not reversed). */
fun sha256d(bytes: ByteArray): ByteArray {
    val md = MessageDigest.getInstance("SHA-256")
    return md.digest(md.digest(bytes))
}

/** Converts a non-negative [BigInteger] (< 2^256) to exactly 32 big-endian bytes. */
internal fun bigToBytes32(value: BigInteger): ByteArray {
    val raw = value.toByteArray()
    val out = ByteArray(32)
    val src = if (raw.size > 32) raw.size - 32 else 0 // drop sign byte
    val len = raw.size - src
    System.arraycopy(raw, src, out, 32 - len, len)
    return out
}

/**
 * Share target for [difficulty]: floor(diff1 / difficulty) as 32 big-endian bytes (clamped to 2^256-1).
 * @throws IllegalArgumentException if difficulty is not a positive finite number.
 */
fun shareTarget(difficulty: Double): ByteArray {
    require(difficulty > 0.0 && difficulty.isFinite()) { "Difficulty must be positive and finite" }
    val t = BigDecimal(DIFF1_TARGET).divide(BigDecimal(difficulty), 0, RoundingMode.DOWN).toBigInteger()
    return bigToBytes32(t.min(MAX_TARGET))
}

/**
 * Difficulty achieved by a hash given in display order (big-endian, leading zeros first, as returned by
 * [hashHeader]). A zero hash yields [Double.POSITIVE_INFINITY].
 */
fun difficultyOfHash(hashDisplayBytes32: ByteArray): Double {
    require(hashDisplayBytes32.size == 32) { "Hash must be 32 bytes" }
    val h = BigInteger(1, hashDisplayBytes32)
    if (h.signum() == 0) return Double.POSITIVE_INFINITY
    return DIFF1_TARGET.toDouble() / h.toDouble()
}

/** SHA256d of an 80-byte header, returned in display order (bytes reversed, zeros first). */
fun hashHeader(header80: ByteArray): ByteArray {
    require(header80.size == 80) { "Header must be 80 bytes" }
    return sha256d(header80).reversedArray()
}

/**
 * True if the header (prefix76 + [nonce]) hashes to a value <= [target] (32 bytes big-endian,
 * e.g. from [shareTarget]).
 */
fun verifyShare(prefix76: ByteArray, nonce: Int, target: ByteArray): Boolean {
    require(target.size == 32) { "Target must be 32 bytes" }
    val hash = hashHeader(headerWithNonce(prefix76, nonce))
    for (i in 0 until 32) {
        val a = hash[i].toInt() and 0xFF
        val b = target[i].toInt() and 0xFF
        if (a != b) return a < b
    }
    return true
}
