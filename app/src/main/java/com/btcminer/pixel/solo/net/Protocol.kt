package com.btcminer.pixel.solo.net

import com.btcminer.pixel.stratum.sha256d
import com.btcminer.pixel.util.toHex
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.math.BigInteger

/** Proof-of-work arithmetic (mainnet): compact <-> target conversion and the 2016-block retarget rule. */
object Pow {
    /** Mainnet proof-of-work limit (nbits 0x1d00ffff). */
    val POW_LIMIT: BigInteger = BigInteger.valueOf(0xFFFF).shiftLeft(208)
    const val POW_LIMIT_BITS = 0x1d00ffffL
    const val RETARGET_INTERVAL = 2016L
    const val TARGET_TIMESPAN = 1_209_600L // two weeks

    /** Decodes compact [nbits]; null when negative, overflowing or zero (invalid for PoW). */
    fun compactToTarget(nbits: Long): BigInteger? {
        val bits = nbits and 0xFFFFFFFFL
        val size = (bits ushr 24).toInt()
        var word = bits and 0x007FFFFFL
        if (size <= 3) word = word ushr (8 * (3 - size))
        val negative = word != 0L && (bits and 0x00800000L) != 0L
        val overflow = word != 0L && (size > 34 || (word > 0xFF && size > 33) || (word > 0xFFFF && size > 32))
        if (negative || overflow || word == 0L) return null
        val target = BigInteger.valueOf(word)
        return if (size <= 3) target else target.shiftLeft(8 * (size - 3))
    }

    /** Encodes [target] as compact nbits (same rounding as Bitcoin Core GetCompact). */
    fun targetToCompact(target: BigInteger): Long {
        if (target.signum() <= 0) return 0
        var size = (target.bitLength() + 7) / 8
        var compact = if (size <= 3) {
            target.toLong() shl (8 * (3 - size))
        } else {
            target.shiftRight(8 * (size - 3)).toLong()
        }
        if ((compact and 0x00800000L) != 0L) {
            compact = compact ushr 8
            size++
        }
        return (compact and 0x007FFFFFL) or (size.toLong() shl 24)
    }

    /**
     * nbits of the first block of a new period. [oldBits] = nbits of the last block of the previous period,
     * [firstTime]/[lastTime] = timestamps of the first and last block of that period (height h-2015 and h).
     * Returns 0 if [oldBits] is invalid.
     */
    fun retarget(oldBits: Long, firstTime: Long, lastTime: Long, powLimit: BigInteger = POW_LIMIT): Long {
        val old = compactToTarget(oldBits) ?: return 0
        val timespan = (lastTime - firstTime).coerceIn(TARGET_TIMESPAN / 4, TARGET_TIMESPAN * 4)
        var next = old.multiply(BigInteger.valueOf(timespan)).divide(BigInteger.valueOf(TARGET_TIMESPAN))
        if (next > powLimit) next = powLimit
        return targetToCompact(next)
    }
}

/** An 80-byte block header. [hashHex] is in display order (zeros first). */
class BlockHeader(val raw: ByteArray) {
    init { require(raw.size == 80) { "Header must be 80 bytes" } }

    val version: Int get() = le32(0).toInt()
    val timeSec: Long get() = le32(68)
    val nbits: Long get() = le32(72)
    val nonce: Long get() = le32(76)
    val prevHashHex: String get() = raw.copyOfRange(4, 36).reversedArray().toHex()
    val hashHex: String by lazy { sha256d(raw).reversedArray().toHex() }

    private fun le32(o: Int): Long =
        (raw[o].toLong() and 0xFF) or ((raw[o + 1].toLong() and 0xFF) shl 8) or
            ((raw[o + 2].toLong() and 0xFF) shl 16) or ((raw[o + 3].toLong() and 0xFF) shl 24)

    /** True if hash <= target(nbits) and the target is valid and not easier than [powLimit]. */
    fun hasValidPow(powLimit: BigInteger = Pow.POW_LIMIT): Boolean {
        val target = Pow.compactToTarget(nbits) ?: return false
        if (target > powLimit) return false
        return BigInteger(1, sha256d(raw).reversedArray()) <= target
    }

    companion object {
        /** Builds a header from its fields (hashes in display order). */
        fun build(version: Int, prevHashHex: String, merkleRootRaw: ByteArray, timeSec: Long, nbits: Long, nonce: Long): BlockHeader {
            val b = ByteArray(80)
            fun put(o: Int, v: Long) { for (i in 0..3) b[o + i] = (v ushr (8 * i)).toByte() }
            put(0, version.toLong())
            val prev = com.btcminer.pixel.util.Hex.decode(prevHashHex).reversedArray()
            System.arraycopy(prev, 0, b, 4, 32)
            System.arraycopy(merkleRootRaw, 0, b, 36, 32)
            put(68, timeSec); put(72, nbits); put(76, nonce)
            return BlockHeader(b)
        }
    }
}

class WireMessage(val command: String, val payload: ByteArray)

class ProtocolException(message: String) : IOException(message)

/** Little-endian payload writer. */
class PayloadWriter {
    private val out = ByteArrayOutputStream()
    fun u8(v: Int) = apply { out.write(v) }
    fun u16be(v: Int) = apply { out.write(v ushr 8); out.write(v) }
    fun u32(v: Long) = apply { for (i in 0..3) out.write((v ushr (8 * i)).toInt()) }
    fun i32(v: Int) = u32(v.toLong())
    fun u64(v: Long) = apply { for (i in 0..7) out.write((v ushr (8 * i)).toInt()) }
    fun bytes(b: ByteArray) = apply { out.write(b) }
    fun varInt(v: Long) = apply {
        when {
            v < 0xFD -> out.write(v.toInt())
            v <= 0xFFFF -> { out.write(0xFD); u16le(v.toInt()) }
            v <= 0xFFFFFFFFL -> { out.write(0xFE); u32(v) }
            else -> { out.write(0xFF); u64(v) }
        }
    }
    private fun u16le(v: Int) { out.write(v); out.write(v ushr 8) }
    fun varStr(s: String) = apply { val b = s.toByteArray(Charsets.US_ASCII); varInt(b.size.toLong()); out.write(b) }
    fun toByteArray(): ByteArray = out.toByteArray()
}

/** Bounds-checked little-endian payload reader; throws [ProtocolException] on truncated data. */
class PayloadReader(private val b: ByteArray) {
    var pos = 0
        private set
    val remaining get() = b.size - pos
    private fun need(n: Int) { if (n < 0 || remaining < n) throw ProtocolException("payload truncado") }
    fun u8(): Int { need(1); return b[pos++].toInt() and 0xFF }
    fun u32(): Long { need(4); var v = 0L; for (i in 0..3) v = v or ((b[pos + i].toLong() and 0xFF) shl (8 * i)); pos += 4; return v }
    fun i32(): Int = u32().toInt()
    fun u64(): Long { need(8); var v = 0L; for (i in 0..7) v = v or ((b[pos + i].toLong() and 0xFF) shl (8 * i)); pos += 8; return v }
    fun bytes(n: Int): ByteArray { need(n); val r = b.copyOfRange(pos, pos + n); pos += n; return r }
    fun skip(n: Int) { need(n); pos += n }
    fun varInt(): Long {
        return when (val f = u8()) {
            0xFD -> { need(2); val v = (b[pos].toLong() and 0xFF) or ((b[pos + 1].toLong() and 0xFF) shl 8); pos += 2; v }
            0xFE -> u32()
            0xFF -> u64()
            else -> f.toLong()
        }
    }
    fun varStr(maxLen: Int = 256): String {
        val n = varInt()
        if (n < 0 || n > maxLen) throw ProtocolException("cadena demasiado larga")
        return String(bytes(n.toInt()), Charsets.US_ASCII)
    }
}

data class VersionInfo(val protocol: Int, val services: Long, val userAgent: String, val startHeight: Int, val timeSec: Long = 0L)
data class InvItem(val type: Long, val hashRaw: ByteArray)

/** Bitcoin P2P wire format (mainnet) and message builders/parsers. */
object Wire {
    val MAGIC = byteArrayOf(0xf9.toByte(), 0xbe.toByte(), 0xb4.toByte(), 0xd9.toByte())
    const val PROTOCOL_VERSION = 70016
    const val USER_AGENT = "/btcminer:0.1/"
    const val MAX_PAYLOAD = 4_194_304
    const val MAX_HEADERS = 2000
    const val MAX_INV = 50_000

    /** Commands whose payload we actually process; every other payload is skipped without buffering. */
    private val PROCESSED = setOf("version", "verack", "ping", "pong", "headers", "inv", "reject", "sendheaders", "tx")

    /**
     * Tamano maximo de payload por comando (se comprueba ANTES de reservar memoria o saltar el payload). Un par que lo
     * supera viola el protocolo y se desconecta. Los comandos que no figuran aqui (addr, block, ...) se descartan en
     * streaming sin buffer, con el tope general [MAX_PAYLOAD].
     */
    private val MAX_LEN = mapOf(
        "version" to 1024L,
        "verack" to 0L,
        "sendheaders" to 0L,
        "ping" to 8L,
        "pong" to 8L,
        "feefilter" to 8L,
        "reject" to 1024L,
        "headers" to MAX_HEADERS * 81L + 9,
        "inv" to MAX_INV * 36L + 9,
        "getdata" to MAX_INV * 36L + 9,
    )

    /** Tamano maximo de payload de un mensaje `tx` que se procesa (las txs mas grandes se descartan sin leerlas). */
    const val MAX_TX_PAYLOAD = 400_000

    /** Tipos de inventario: MSG_TX y MSG_WITNESS_TX (0x40000001, pide la tx con datos de witness). */
    const val MSG_TX = 1L
    const val MSG_WITNESS_TX = 0x40000001L

    fun encode(command: String, payload: ByteArray): ByteArray {
        require(command.length <= 12 && payload.size <= MAX_PAYLOAD) { "mensaje invalido" }
        val out = ByteArray(24 + payload.size)
        System.arraycopy(MAGIC, 0, out, 0, 4)
        val c = command.toByteArray(Charsets.US_ASCII)
        System.arraycopy(c, 0, out, 4, c.size)
        for (i in 0..3) out[16 + i] = (payload.size ushr (8 * i)).toByte()
        System.arraycopy(sha256d(payload), 0, out, 20, 4)
        System.arraycopy(payload, 0, out, 24, payload.size)
        return out
    }

    /**
     * Reads one message. [first] is an already-consumed first byte (or -1). Unknown/uninteresting commands are
     * skipped and returned with an empty payload. Throws [ProtocolException] on bad magic/size/checksum.
     */
    fun read(input: InputStream, first: Int = -1): WireMessage {
        val h = ByteArray(24)
        var off = 0
        if (first >= 0) { h[0] = first.toByte(); off = 1 }
        readFully(input, h, off, 24 - off)
        for (i in 0..3) if (h[i] != MAGIC[i]) throw ProtocolException("magic invalido")
        var end = 4
        while (end < 16 && h[end] != 0.toByte()) end++
        val command = String(h, 4, end - 4, Charsets.US_ASCII)
        var len = 0L
        for (i in 0..3) len = len or ((h[16 + i].toLong() and 0xFF) shl (8 * i))
        if (len > MAX_PAYLOAD) throw ProtocolException("mensaje demasiado grande: $len")
        MAX_LEN[command]?.let { if (len > it) throw ProtocolException("$command demasiado grande: $len > $it") }
        if (command !in PROCESSED || (command == "tx" && len > MAX_TX_PAYLOAD)) {
            skipFully(input, len)
            return WireMessage(command, ByteArray(0))
        }
        val payload = ByteArray(len.toInt())
        readFully(input, payload, 0, payload.size)
        val sum = sha256d(payload)
        for (i in 0..3) if (sum[i] != h[20 + i]) throw ProtocolException("checksum invalido ($command)")
        return WireMessage(command, payload)
    }

    private fun readFully(input: InputStream, buf: ByteArray, off: Int, len: Int) {
        var n = 0
        while (n < len) {
            val r = input.read(buf, off + n, len - n)
            if (r < 0) throw EOFException("conexion cerrada")
            n += r
        }
    }

    private fun skipFully(input: InputStream, len: Long) {
        val tmp = ByteArray(8192)
        var left = len
        while (left > 0) {
            val r = input.read(tmp, 0, minOf(left, tmp.size.toLong()).toInt())
            if (r < 0) throw EOFException("conexion cerrada")
            left -= r
        }
    }

    fun versionPayload(startHeight: Int, nonce: Long, timeSec: Long, userAgent: String = USER_AGENT, relay: Boolean = false): ByteArray {
        val w = PayloadWriter()
        w.i32(PROTOCOL_VERSION).u64(0).u64(timeSec)
        repeat(2) { w.u64(0).bytes(ByteArray(16)).u16be(0) } // addr_recv, addr_from (unspecified)
        w.u64(nonce).varStr(userAgent).i32(startHeight).u8(if (relay) 1 else 0) // relay: solo true si queremos recibir anuncios de txs
        return w.toByteArray()
    }

    fun parseVersion(payload: ByteArray): VersionInfo {
        val r = PayloadReader(payload)
        val protocol = r.i32()
        val services = r.u64()
        val time = r.u64()
        r.skip(26 + 26 + 8)
        val ua = r.varStr()
        val height = r.i32()
        return VersionInfo(protocol, services, ua, height, time)
    }

    /** [locatorRaw] hashes in internal (raw) byte order, newest first. */
    fun getHeadersPayload(locatorRaw: List<ByteArray>): ByteArray {
        val w = PayloadWriter().u32(PROTOCOL_VERSION.toLong()).varInt(locatorRaw.size.toLong())
        for (h in locatorRaw) { require(h.size == 32); w.bytes(h) }
        w.bytes(ByteArray(32))
        return w.toByteArray()
    }

    fun headersPayload(headers: List<BlockHeader>): ByteArray {
        val w = PayloadWriter().varInt(headers.size.toLong())
        for (h in headers) w.bytes(h.raw).u8(0)
        return w.toByteArray()
    }

    fun parseHeaders(payload: ByteArray): List<BlockHeader> {
        val r = PayloadReader(payload)
        val n = r.varInt()
        if (n < 0 || n > MAX_HEADERS) throw ProtocolException("demasiadas cabeceras: $n")
        val out = ArrayList<BlockHeader>(n.toInt())
        repeat(n.toInt()) {
            out.add(BlockHeader(r.bytes(80)))
            if (r.varInt() != 0L) throw ProtocolException("cabecera con tx")
        }
        return out
    }

    fun invPayload(items: List<InvItem>): ByteArray {
        val w = PayloadWriter().varInt(items.size.toLong())
        for (i in items) w.u32(i.type).bytes(i.hashRaw)
        return w.toByteArray()
    }

    /** Mensaje `feefilter` (BIP133): feerate minimo en sat/kvB. */
    fun feeFilterPayload(satPerKvB: Long): ByteArray = PayloadWriter().u64(satPerKvB).toByteArray()

    fun parseInv(payload: ByteArray): List<InvItem> {
        val r = PayloadReader(payload)
        val n = r.varInt()
        if (n < 0 || n > MAX_INV) throw ProtocolException("inv demasiado grande")
        return List(n.toInt()) { InvItem(r.u32(), r.bytes(32)) }
    }
}
