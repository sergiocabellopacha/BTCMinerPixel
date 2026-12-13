package com.btcminer.pixel.solo.tx

import com.btcminer.pixel.solo.TxOut

/** Constructores de transacciones sinteticas (forma valida, sin firmas reales) para las pruebas. */
internal object TestTxs {
    fun confirmedPrev(seed: Int): ByteArray = ByteArray(32) { (seed + it * 7).toByte() }

    /**
     * Tx con una entrada por cada elemento de [prevs] (txid interno, indice). [witnessBytes] > 0 anade un elemento de
     * witness de ese tamano (hace la tx mas pesada); [witness] = false genera una tx legacy.
     */
    fun tx(
        prevs: List<Pair<ByteArray, Long>>,
        value: Long = 1_000,
        lockTime: Long = 0,
        sequence: Long = 0xFFFFFFFDL,
        witness: Boolean = true,
        witnessBytes: Int = 0,
        outScript: ByteArray = byteArrayOf(0, 20) + ByteArray(20) { 5 },
        version: Int = 2,
        nOut: Int = 1,
    ): Tx {
        val ins = prevs.map { (p, v) ->
            TxIn(
                p, v, if (witness) ByteArray(0) else ByteArray(107) { 3 }, sequence,
                if (witness) listOf(ByteArray(71) { 1 }, ByteArray(33) { 2 }) + (if (witnessBytes > 0) listOf(ByteArray(witnessBytes) { 4 }) else emptyList()) else emptyList(),
            )
        }
        val outs = List(nOut) { TxOut(value + it, outScript) }
        return Tx.parse(Tx.serialize(version, ins, outs, lockTime, witness))
    }

    fun simple(seed: Int, lockTime: Long = 0, sequence: Long = 0xFFFFFFFDL): Tx =
        tx(listOf(confirmedPrev(seed) to 0L), lockTime = lockTime, sequence = sequence)

    fun spending(parent: Tx, vout: Long = 0, seed: Int = 0): Tx = tx(listOf(parent.txid to vout), value = 500L + seed)
}
