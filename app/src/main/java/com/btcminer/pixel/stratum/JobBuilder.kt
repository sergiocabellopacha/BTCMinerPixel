package com.btcminer.pixel.stratum

import com.btcminer.pixel.util.hexToBytes

/**
 * Builds block header material from a Stratum [MiningJob].
 *
 * Header layout (80 bytes): version(4 LE) | prevhash(32, internal order) | merkle_root(32, internal order)
 * | ntime(4 LE) | nbits(4 LE) | nonce(4 LE).
 */
object JobBuilder {
    const val PREFIX_SIZE = 76

    /** coinbase = coinb1 | extranonce1 | extranonce2 | coinb2 (raw bytes). */
    fun buildCoinbase(job: MiningJob, extranonce1Hex: String, extranonce2: ByteArray): ByteArray =
        job.coinb1.hexToBytes() + extranonce1Hex.hexToBytes() + extranonce2 + job.coinb2.hexToBytes()

    /** Folds [branchHex] into [coinbaseHash]: h = sha256d(h | branch[i]) for each entry. Result in internal byte order. */
    fun merkleRoot(coinbaseHash: ByteArray, branchHex: List<String>): ByteArray {
        var h = coinbaseHash
        for (b in branchHex) h = sha256d(h + b.hexToBytes())
        return h
    }

    /**
     * Stratum prevhash (64 hex chars) to header byte order: each 4-byte word is byte-reversed.
     * @throws IllegalArgumentException if not 32 bytes.
     */
    fun normalizePrevHash(prevHashHex: String): ByteArray {
        val raw = prevHashHex.hexToBytes()
        require(raw.size == 32) { "prevhash must be 32 bytes" }
        val out = ByteArray(32)
        for (w in 0 until 8) for (i in 0 until 4) out[w * 4 + i] = raw[w * 4 + 3 - i]
        return out
    }

    /** Big-endian hex string (e.g. version, ntime, nbits) to little-endian 4 header bytes. */
    fun hex32ToLittleEndian(hex: String): ByteArray {
        val raw = hex.hexToBytes()
        require(raw.size == 4) { "Expected 4 bytes" }
        return raw.reversedArray()
    }

    /** The 76-byte header prefix (everything before the nonce) for the given job and extranonces. */
    fun buildHeaderPrefix(job: MiningJob, extranonce1Hex: String, extranonce2: ByteArray): ByteArray {
        val coinbaseHash = sha256d(buildCoinbase(job, extranonce1Hex, extranonce2))
        val root = merkleRoot(coinbaseHash, job.merkleBranch)
        return hex32ToLittleEndian(job.versionHex) +
            normalizePrevHash(job.prevHashHex) +
            root +
            hex32ToLittleEndian(job.ntimeHex) +
            hex32ToLittleEndian(job.nbitsHex)
    }

    /** Nonce as the 8-char lower-case hex string expected by `mining.submit` (numeric value, big-endian text). */
    fun nonceToHex(nonce: Int): String = String.format("%08x", nonce)
}

/** Appends [nonce] (little-endian) to a 76-byte prefix, giving the 80-byte header. */
fun headerWithNonce(prefix76: ByteArray, nonce: Int): ByteArray {
    require(prefix76.size == JobBuilder.PREFIX_SIZE) { "Prefix must be 76 bytes" }
    val out = prefix76.copyOf(80)
    out[76] = nonce.toByte()
    out[77] = (nonce ushr 8).toByte()
    out[78] = (nonce ushr 16).toByte()
    out[79] = (nonce ushr 24).toByte()
    return out
}
