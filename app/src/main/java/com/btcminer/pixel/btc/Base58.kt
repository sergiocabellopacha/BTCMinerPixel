package com.btcminer.pixel.btc

import com.btcminer.pixel.stratum.sha256d
import java.math.BigInteger

/** Base58 / Base58Check decoding (decode only; the app never creates addresses). */
object Base58 {
    private const val ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    private val BASE = BigInteger.valueOf(58)

    /** Decodes plain Base58. Returns null if [input] is empty or has a character outside the alphabet. */
    fun decode(input: String): ByteArray? {
        if (input.isEmpty()) return null
        var n = BigInteger.ZERO
        for (c in input) {
            val idx = ALPHABET.indexOf(c)
            if (idx < 0) return null
            n = n.multiply(BASE).add(BigInteger.valueOf(idx.toLong()))
        }
        var leadingZeros = 0
        while (leadingZeros < input.length && input[leadingZeros] == '1') leadingZeros++
        var body = n.toByteArray()
        // BigInteger.toByteArray() may add a sign byte, and yields [0] for zero: drop leading zero bytes.
        var start = 0
        while (start < body.size && body[start] == 0.toByte()) start++
        body = body.copyOfRange(start, body.size)
        return ByteArray(leadingZeros) + body
    }

    /**
     * Decodes Base58Check and verifies the 4-byte double-SHA256 checksum.
     * Returns the payload (version byte + data, checksum removed) or null if invalid.
     */
    fun decodeChecked(input: String): ByteArray? {
        val raw = decode(input) ?: return null
        if (raw.size < 5) return null
        val payload = raw.copyOfRange(0, raw.size - 4)
        val checksum = raw.copyOfRange(raw.size - 4, raw.size)
        val expected = sha256d(payload).copyOfRange(0, 4)
        return if (checksum.contentEquals(expected)) payload else null
    }
}
