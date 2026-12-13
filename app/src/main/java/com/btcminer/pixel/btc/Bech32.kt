package com.btcminer.pixel.btc

/** Strict Bech32 (BIP-173) / Bech32m (BIP-350) decoding. */
object Bech32 {
    enum class Encoding { BECH32, BECH32M }

    /**
     * Result of [decode].
     * @property hrp human-readable part, lower-case.
     * @property data 5-bit values after the separator, checksum removed (for addresses: witness version first).
     */
    class Decoded(val hrp: String, val data: ByteArray, val encoding: Encoding)

    private const val CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
    private const val BECH32M_CONST = 0x2bc830a3
    private val GEN = intArrayOf(0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3)

    private fun polymod(values: IntArray): Int {
        var chk = 1
        for (v in values) {
            val top = chk ushr 25
            chk = ((chk and 0x1ffffff) shl 5) xor v
            for (i in 0 until 5) {
                if (((top ushr i) and 1) == 1) chk = chk xor GEN[i]
            }
        }
        return chk
    }

    /**
     * Decodes a Bech32/Bech32m string (max 90 chars, no mixed case, valid checksum of either kind).
     * Returns null on any violation.
     */
    fun decode(str: String): Decoded? {
        if (str.length > 90) return null
        var hasLower = false
        var hasUpper = false
        for (c in str) {
            if (c.code < 33 || c.code > 126) return null
            if (c in 'a'..'z') hasLower = true
            if (c in 'A'..'Z') hasUpper = true
        }
        if (hasLower && hasUpper) return null
        val s = str.lowercase()
        val pos = s.lastIndexOf('1')
        if (pos < 1 || pos + 7 > s.length) return null // hrp >= 1 char, data part >= 6 (checksum)
        val hrp = s.substring(0, pos)
        val values = ByteArray(s.length - pos - 1)
        for (i in values.indices) {
            val idx = CHARSET.indexOf(s[pos + 1 + i])
            if (idx < 0) return null
            values[i] = idx.toByte()
        }
        val expanded = IntArray(hrp.length * 2 + 1 + values.size)
        var n = 0
        for (c in hrp) expanded[n++] = c.code ushr 5
        expanded[n++] = 0
        for (c in hrp) expanded[n++] = c.code and 31
        for (v in values) expanded[n++] = v.toInt()
        val encoding = when (polymod(expanded)) {
            1 -> Encoding.BECH32
            BECH32M_CONST -> Encoding.BECH32M
            else -> return null
        }
        return Decoded(hrp, values.copyOfRange(0, values.size - 6), encoding)
    }

    /**
     * Regroups bits (BIP-173 `convertbits`). With [pad] = false, leftover bits must be < [from] and zero,
     * otherwise null is returned.
     */
    fun convertBits(data: ByteArray, from: Int, to: Int, pad: Boolean): ByteArray? {
        var acc = 0
        var bits = 0
        val maxv = (1 shl to) - 1
        val out = java.io.ByteArrayOutputStream()
        for (b in data) {
            val v = b.toInt() and 0xFF
            if ((v ushr from) != 0) return null
            acc = (acc shl from) or v
            bits += from
            while (bits >= to) {
                bits -= to
                out.write((acc ushr bits) and maxv)
            }
            acc = acc and ((1 shl bits) - 1) // keep accumulator small
        }
        if (pad) {
            if (bits > 0) out.write((acc shl (to - bits)) and maxv)
        } else if (bits >= from || ((acc shl (to - bits)) and maxv) != 0) {
            return null
        }
        return out.toByteArray()
    }
}
