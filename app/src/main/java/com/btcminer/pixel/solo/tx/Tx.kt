package com.btcminer.pixel.solo.tx

import com.btcminer.pixel.solo.BlockBuilder
import com.btcminer.pixel.solo.TxOut
import com.btcminer.pixel.solo.net.PayloadReader
import com.btcminer.pixel.solo.net.ProtocolException
import com.btcminer.pixel.stratum.sha256d
import com.btcminer.pixel.util.toHex
import java.io.ByteArrayOutputStream

/** Entrada de transaccion. [prevTxid] en orden interno (el hash crudo). [witness] vacio si no hay datos de testigo. */
class TxIn(val prevTxid: ByteArray, val vout: Long, val scriptSig: ByteArray, val sequence: Long, val witness: List<ByteArray>) {
    /** Clave estable del outpoint gastado (para detectar dobles gastos). */
    val outpointKey: String get() = prevTxid.toHex() + ":" + vout
    val prevTxidHex: String get() = prevTxid.reversedArray().toHex()
}

/**
 * Transaccion Bitcoin parseada. Se valida la forma (no hay UTXO, asi que no se valida nada mas): la serializacion se
 * reconstruye desde los campos y debe coincidir byte a byte con la recibida (forma canonica).
 *
 * [legacy] = sin witness (sirve para el txid); [full] = con marker/flag/witness (igual a [legacy] si no hay witness).
 */
class Tx private constructor(
    val version: Int,
    val inputs: List<TxIn>,
    val outputs: List<TxOut>,
    val lockTime: Long,
    val legacy: ByteArray,
    val full: ByteArray,
) {
    val hasWitness: Boolean get() = full.size != legacy.size

    /** txid en orden interno. */
    val txid: ByteArray by lazy { sha256d(legacy) }

    /** wtxid en orden interno (= txid si no hay witness). */
    val wtxid: ByteArray by lazy { if (hasWitness) sha256d(full) else txid }

    /** txid en orden de visualizacion (hex). */
    val txidHex: String by lazy { txid.reversedArray().toHex() }

    /** Peso BIP141: 3 * tamano legacy + tamano completo. */
    val weight: Long get() = legacy.size * 3L + full.size
    val vsize: Long get() = (weight + 3) / 4

    /**
     * IsFinalTx de Bitcoin Core para el bloque de altura [nextHeight] con el MTP del bloque anterior [mtp] (BIP113).
     * No se comprueban los bloqueos relativos BIP68: dependen de los UTXO, y los pares ya los validaron para el tip actual.
     */
    fun isFinal(nextHeight: Long, mtp: Long): Boolean {
        if (lockTime == 0L) return true
        val cutoff = if (lockTime < LOCKTIME_THRESHOLD) nextHeight else mtp
        if (lockTime < cutoff) return true
        return inputs.all { it.sequence == 0xFFFFFFFFL }
    }

    /**
     * Estimacion CONSERVADORA del coste de sigops (BIP141) de esta tx, sin conocer los UTXO. Cubre exactamente: sigops
     * legacy de scriptSig y scriptPubKey de las salidas x4 (conteo no preciso, multisig = 20); el ultimo push de cada
     * scriptSig tratado como redeem script P2SH (x4, conteo preciso); y por cada entrada con witness, el ultimo elemento
     * tratado como script de witness (x1), con un minimo de 1 si el witness tiene exactamente 2 elementos y el ultimo
     * mide 33 bytes (P2WPKH, tambien anidado en P2SH).
     * Es el mismo recuento que hace Bitcoin Core (legacy + P2SH + witness) salvo que los scripts se analizan sin conocer el
     * tipo real del UTXO gastado, lo que solo puede sobreestimar; tapscript no cuenta para el limite de sigops del bloque.
     */
    fun sigopsCostUpperBound(): Int {
        var legacyOps = 0
        var cost = 0
        for (i in inputs) {
            legacyOps += scriptSigops(i.scriptSig, accurate = false)
            lastPush(i.scriptSig)?.let { cost += 4 * scriptSigops(it, accurate = true) }
            val last = i.witness.lastOrNull()
            if (last != null) {
                val ops = scriptSigops(last, accurate = false)
                // P2WPKH: el ultimo elemento es la clave publica (no un script) y cuenta 1 sigop
                cost += if (i.witness.size == 2 && last.size == 33) maxOf(1, ops) else ops
            }
        }
        for (o in outputs) legacyOps += scriptSigops(o.script, accurate = false)
        return cost + 4 * legacyOps
    }

    companion object {
        const val LOCKTIME_THRESHOLD = 500_000_000L
        const val MAX_MONEY = 2_100_000_000_000_000L
        private const val MAX_ITEMS = 100_000

        /** Parsea [bytes] (con o sin witness). @throws IllegalArgumentException si esta mal formada, no es canonica o es una coinbase. */
        fun parse(bytes: ByteArray): Tx {
            try {
                return parseInternal(bytes)
            } catch (e: ProtocolException) {
                throw IllegalArgumentException("tx truncada: ${e.message}")
            }
        }

        fun parseOrNull(bytes: ByteArray): Tx? = try { parse(bytes) } catch (e: IllegalArgumentException) { null }

        private fun count(r: PayloadReader): Int {
            val n = r.varInt()
            require(n in 0..MAX_ITEMS && n <= r.remaining) { "cantidad invalida" }
            return n.toInt()
        }

        private fun parseInternal(bytes: ByteArray): Tx {
            val r = PayloadReader(bytes)
            val version = r.i32()
            var nIn = count(r)
            var segwit = false
            if (nIn == 0) { // marker 0x00 + flag
                require(r.u8() == 1) { "flag de witness invalido" }
                segwit = true
                nIn = count(r)
            }
            require(nIn > 0) { "sin entradas" }
            val ins = ArrayList<TxIn>(nIn)
            val seen = HashSet<String>()
            repeat(nIn) {
                val prev = r.bytes(32)
                val vout = r.u32()
                val sl = r.varInt()
                require(sl in 0..r.remaining.toLong()) { "scriptSig invalido" }
                val sig = r.bytes(sl.toInt())
                val seq = r.u32()
                val tin = TxIn(prev, vout, sig, seq, emptyList())
                require(seen.add(tin.outpointKey)) { "entrada duplicada" }
                ins.add(tin)
            }
            val nOut = count(r)
            require(nOut > 0) { "sin salidas" }
            val outs = ArrayList<TxOut>(nOut)
            var total = 0L
            repeat(nOut) {
                val v = r.u64()
                require(v in 0..MAX_MONEY) { "valor fuera de rango" }
                total += v
                require(total in 0..MAX_MONEY) { "suma fuera de rango" }
                val sl = r.varInt()
                require(sl in 0..r.remaining.toLong()) { "scriptPubKey invalido" }
                outs.add(TxOut(v, r.bytes(sl.toInt())))
            }
            val withWit = if (segwit) {
                ins.map { tin ->
                    val n = count(r)
                    val items = ArrayList<ByteArray>(n)
                    repeat(n) {
                        val l = r.varInt()
                        require(l in 0..r.remaining.toLong()) { "elemento de witness invalido" }
                        items.add(r.bytes(l.toInt()))
                    }
                    TxIn(tin.prevTxid, tin.vout, tin.scriptSig, tin.sequence, items)
                }
            } else ins
            val lock = r.u32()
            require(r.remaining == 0) { "bytes sobrantes" }
            require(withWit.none { it.prevTxid.all { b -> b == 0.toByte() } && it.vout == 0xFFFFFFFFL }) { "prevout nulo" }
            val legacy = serialize(version, withWit, outs, lock, false)
            val full = serialize(version, withWit, outs, lock, withWit.any { it.witness.isNotEmpty() })
            require(full.contentEquals(bytes) || legacy.contentEquals(bytes)) { "serializacion no canonica" }
            return Tx(version, withWit, outs, lock, legacy, full)
        }

        /** Serializa los campos; con [witness] incluye marker/flag y las pilas de witness. */
        fun serialize(version: Int, ins: List<TxIn>, outs: List<TxOut>, lockTime: Long, witness: Boolean): ByteArray {
            val o = ByteArrayOutputStream()
            o.write(le(version.toLong() and 0xFFFFFFFFL, 4))
            if (witness) { o.write(0); o.write(1) }
            o.write(BlockBuilder.varint(ins.size.toLong()))
            for (i in ins) {
                o.write(i.prevTxid)
                o.write(le(i.vout, 4))
                o.write(BlockBuilder.varint(i.scriptSig.size.toLong()))
                o.write(i.scriptSig)
                o.write(le(i.sequence, 4))
            }
            o.write(BlockBuilder.varint(outs.size.toLong()))
            for (t in outs) {
                o.write(le(t.valueSats, 8))
                o.write(BlockBuilder.varint(t.script.size.toLong()))
                o.write(t.script)
            }
            if (witness) {
                for (i in ins) {
                    o.write(BlockBuilder.varint(i.witness.size.toLong()))
                    for (w in i.witness) { o.write(BlockBuilder.varint(w.size.toLong())); o.write(w) }
                }
            }
            o.write(le(lockTime, 4))
            return o.toByteArray()
        }

        private fun le(v: Long, size: Int): ByteArray = ByteArray(size) { (v ushr (8 * it)).toByte() }

        /** Ultimo push de datos de un script (null si el script no es solo pushes parseables o esta vacio). */
        private fun lastPush(script: ByteArray): ByteArray? {
            var i = 0
            var last: ByteArray? = null
            while (i < script.size) {
                val op = script[i].toInt() and 0xFF
                i++
                val len = when {
                    op in 1..0x4b -> op
                    op == 0x4c -> { if (i + 1 > script.size) return last; val l = script[i].toInt() and 0xFF; i += 1; l }
                    op == 0x4d -> { if (i + 2 > script.size) return last; val l = (script[i].toInt() and 0xFF) or ((script[i + 1].toInt() and 0xFF) shl 8); i += 2; l }
                    op == 0x4e -> { // PUSHDATA4: longitud de 4 bytes (little-endian)
                        if (i + 4 > script.size) return last
                        val l = (script[i].toLong() and 0xFF) or ((script[i + 1].toLong() and 0xFF) shl 8) or
                            ((script[i + 2].toLong() and 0xFF) shl 16) or ((script[i + 3].toLong() and 0xFF) shl 24)
                        i += 4
                        if (l > script.size - i) return last // push truncado: el script no es valido
                        l.toInt()
                    }
                    else -> { last = null; continue }
                }
                if (i + len > script.size) return last
                last = script.copyOfRange(i, i + len)
                i += len
            }
            return last
        }

        /** GetSigOpCount de Bitcoin Core. Con [accurate], un OP_CHECKMULTISIG tras OP_1..OP_16 cuenta N en vez de 20. */
        fun scriptSigops(script: ByteArray, accurate: Boolean): Int {
            var i = 0
            var n = 0
            var prev = -1
            while (i < script.size) {
                val op = script[i].toInt() and 0xFF
                i++
                when {
                    op in 1..0x4b -> i += op
                    op == 0x4c -> { if (i >= script.size) break; i += 1 + (script[i].toInt() and 0xFF) }
                    op == 0x4d -> { if (i + 1 >= script.size) break; i += 2 + ((script[i].toInt() and 0xFF) or ((script[i + 1].toInt() and 0xFF) shl 8)) }
                    op == 0x4e -> {
                        if (i + 3 >= script.size) break
                        val l = (script[i].toLong() and 0xFF) or ((script[i + 1].toLong() and 0xFF) shl 8) or
                            ((script[i + 2].toLong() and 0xFF) shl 16) or ((script[i + 3].toLong() and 0xFF) shl 24)
                        if (l > script.size - i - 4) break // push truncado: Core deja de analizar
                        i += 4 + l.toInt()
                    }
                    op == 0xac || op == 0xad -> n += 1
                    op == 0xae || op == 0xaf -> n += if (accurate && prev in 0x51..0x60) prev - 0x50 else 20
                }
                prev = op
            }
            return n
        }
    }
}
