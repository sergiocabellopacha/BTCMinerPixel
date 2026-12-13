package com.btcminer.pixel.util

/** Minimal hex helpers (lower-case output, accepts upper/lower case input). */
object Hex {
    private const val DIGITS = "0123456789abcdef"

    /** Encodes [bytes] as lower-case hex. */
    fun encode(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(DIGITS[v ushr 4]).append(DIGITS[v and 0x0F])
        }
        return sb.toString()
    }

    /**
     * Decodes a hex string (even length, only 0-9a-fA-F).
     * @throws IllegalArgumentException on odd length or invalid characters.
     */
    fun decode(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "Odd hex length: ${hex.length}" }
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(hex[2 * i], 16)
            val lo = Character.digit(hex[2 * i + 1], 16)
            require(hi >= 0 && lo >= 0) { "Invalid hex character near index ${2 * i}" }
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }
}

/** Lower-case hex of this byte array. */
fun ByteArray.toHex(): String = Hex.encode(this)

/** Decodes this hex string; see [Hex.decode]. */
fun String.hexToBytes(): ByteArray = Hex.decode(this)
