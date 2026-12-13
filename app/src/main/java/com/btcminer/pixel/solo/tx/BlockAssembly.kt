package com.btcminer.pixel.solo.tx

import com.btcminer.pixel.solo.BlockBuilder
import com.btcminer.pixel.solo.TxOut

/**
 * Montaje de un bloque con transacciones seleccionadas ([txs], en orden: padres antes que hijos) y comisiones
 * reclamadas [feesSats]. Todo lo que no depende del extranonce (rama de Merkle, compromiso de witness) se calcula una
 * sola vez; por hilo solo cambia la coinbase y se recalcula la raiz con log2(n) hashes.
 *
 * El compromiso de witness (BIP141) solo se anade si alguna tx tiene datos de witness; entonces la coinbase se
 * serializa con witness (valor reservado de 32 ceros) en el bloque, pero su txid usa la serializacion legacy.
 */
class BlockAssembly(
    val height: Long,
    private val tag: String,
    private val scriptPubKey: ByteArray,
    val txs: List<Tx>,
    val feesSats: Long,
) {
    class Coinbase(val legacy: ByteArray, val full: ByteArray)

    private val branch = BlockBuilder.merkleBranch(txs.map { it.txid })

    /** scriptPubKey de la salida de compromiso, o null si ninguna tx tiene witness. */
    val commitmentScript: ByteArray? =
        if (txs.any { it.hasWitness }) BlockBuilder.witnessCommitmentScript(BlockBuilder.witnessMerkleRoot(txs.map { it.wtxid })) else null

    val txWeight: Long = txs.sumOf { it.weight }

    fun coinbase(extranonce: ByteArray): Coinbase {
        val sig = BlockBuilder.coinbaseScriptSig(height, extranonce, tag)
        val outs = ArrayList<TxOut>(2)
        outs.add(TxOut(BlockBuilder.subsidySats(height) + feesSats, scriptPubKey))
        commitmentScript?.let { outs.add(TxOut(0L, it)) }
        val legacy = BlockBuilder.serializeCoinbase(sig, outs)
        val full = if (commitmentScript != null) BlockBuilder.serializeCoinbase(sig, outs, witnessReserved = true) else legacy
        return Coinbase(legacy, full)
    }

    /** Raiz de Merkle (orden interno) para una coinbase de txid [coinbaseTxid]. */
    fun merkleRoot(coinbaseTxid: ByteArray): ByteArray = BlockBuilder.merkleRootFromBranch(coinbaseTxid, branch)

    /** Bloque completo: cabecera | varint(1 + n) | coinbase (con witness si hay compromiso) | txs (con witness). */
    fun serializeBlock(header80: ByteArray, cb: Coinbase): ByteArray {
        require(header80.size == 80) { "Header must be 80 bytes" }
        val out = java.io.ByteArrayOutputStream()
        out.write(header80)
        out.write(BlockBuilder.varint(1L + txs.size))
        out.write(cb.full)
        for (t in txs) out.write(t.full)
        return out.toByteArray()
    }

    /** Peso del bloque (BIP141) con la coinbase [cb]; debe ser <= [MAX_BLOCK_WEIGHT]. */
    fun blockWeight(cb: Coinbase): Long =
        4L * (80 + BlockBuilder.varint(1L + txs.size).size) + (cb.legacy.size * 3L + cb.full.size) + txWeight

    companion object {
        const val MAX_BLOCK_WEIGHT = 4_000_000L
    }
}
