package com.btcminer.pixel.solo.tx

import com.btcminer.pixel.solo.BlockBuilder
import com.btcminer.pixel.stratum.sha256d
import com.btcminer.pixel.util.hexToBytes
import com.btcminer.pixel.util.toHex
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Pruebas contra datos REALES de mainnet (ver [RealMainnetData]); sin red. */
class RealDataTest {
    private fun internal(displayHex: String) = displayHex.hexToBytes().reversedArray()
    private val blockTxs = RealMainnetData.BLOCK_977255_TXS

    /** Coinbase del bloque 977255: (completa con witness, legacy sin marker/flag/witness). */
    private fun coinbase(): Pair<ByteArray, ByteArray> {
        val full = blockTxs[0].hexToBytes()
        assertEquals(0, full[4].toInt()); assertEquals(1, full[5].toInt()) // marker + flag
        // witness de la coinbase: 01 20 <32 bytes> justo antes del locktime (4 bytes)
        val legacy = full.copyOfRange(0, 4) + full.copyOfRange(6, full.size - 4 - 34) + full.copyOfRange(full.size - 4, full.size)
        return full to legacy
    }

    @Test
    fun legacyTxRoundTripAndTxid() {
        val raw = blockTxs[11].hexToBytes()
        val tx = Tx.parse(raw)
        assertFalse(tx.hasWitness)
        assertArrayEquals(raw, tx.legacy); assertArrayEquals(raw, tx.full)
        assertEquals(RealMainnetData.TXIDS_B17[11], tx.txidHex)
        assertEquals(raw.size * 4L, tx.weight)
        assertArrayEquals(tx.txid, tx.wtxid)
    }

    @Test
    fun segwitTxRoundTripTxidWtxidWeightAndVsizeMatchApi() {
        val raw = RealMainnetData.SEGWIT_HEX.hexToBytes()
        val tx = Tx.parse(raw)
        assertTrue(tx.hasWitness)
        assertEquals(RealMainnetData.SEGWIT_TXID, tx.txidHex)
        assertArrayEquals(raw, tx.full)
        assertNotEquals(tx.txid.toHex(), tx.wtxid.toHex())
        assertArrayEquals(sha256d(raw), tx.wtxid)
        assertArrayEquals(sha256d(tx.legacy), tx.txid)
        assertEquals(RealMainnetData.SEGWIT_WEIGHT, tx.weight) // peso informado por la API
        assertEquals(RealMainnetData.SEGWIT_VSIZE, tx.vsize)
        assertEquals(3L * tx.legacy.size + raw.size, tx.weight)
        assertEquals(1, tx.inputs.size); assertEquals(2, tx.inputs[0].witness.size)
        // locktime real 979847 con secuencia 0xfffffffe: final solo para bloques de altura > 979847
        assertEquals(979_847L, tx.lockTime)
        assertTrue(tx.isFinal(979_848, 0)); assertFalse(tx.isFinal(979_847, 0))
    }

    @Test
    fun everyTxOfRealBlockParsesAndMatchesApiTxids() {
        for (i in 1 until blockTxs.size) {
            val raw = blockTxs[i].hexToBytes()
            val tx = Tx.parse(raw)
            assertArrayEquals("tx $i", raw, tx.full)
            assertEquals("tx $i", RealMainnetData.TXIDS_B17[i], tx.txidHex)
        }
    }

    @Test
    fun merkleRootMatchesRealBlocksWith1To4And17Txs() {
        fun check(txids: List<String>, merkle: String) {
            val hashes = txids.map { internal(it) }
            assertEquals(merkle, BlockBuilder.merkleRoot(hashes).reversedArray().toHex())
            // rama de la coinbase: mismo resultado con log2(n) hashes
            val branch = BlockBuilder.merkleBranch(hashes.drop(1))
            assertEquals(merkle, BlockBuilder.merkleRootFromBranch(hashes[0], branch).reversedArray().toHex())
        }
        check(RealMainnetData.TXIDS_B1, RealMainnetData.MERKLE_B1)
        check(RealMainnetData.TXIDS_B2, RealMainnetData.MERKLE_B2)
        check(RealMainnetData.TXIDS_B3, RealMainnetData.MERKLE_B3)
        check(RealMainnetData.TXIDS_B4, RealMainnetData.MERKLE_B4)
        check(RealMainnetData.TXIDS_B5, RealMainnetData.MERKLE_B5)
        check(RealMainnetData.TXIDS_B17, RealMainnetData.MERKLE_B17)
        assertEquals(1, RealMainnetData.TXIDS_B1.size)
        assertEquals(2, RealMainnetData.TXIDS_B2.size)
        assertEquals(3, RealMainnetData.TXIDS_B3.size)
        assertEquals(4, RealMainnetData.TXIDS_B4.size)
        assertEquals(5, RealMainnetData.TXIDS_B5.size)
        assertEquals(17, RealMainnetData.TXIDS_B17.size)
    }

    @Test
    fun merkleRootAlsoMatchesTheHeaderOfTheRealSegwitBlock() {
        val header = RealMainnetData.BLOCK_977255_HEADER.hexToBytes()
        val (_, cbLegacy) = coinbase()
        assertEquals(RealMainnetData.TXIDS_B17[0], sha256d(cbLegacy).reversedArray().toHex())
        val txids = listOf(sha256d(cbLegacy)) + (1 until blockTxs.size).map { Tx.parse(blockTxs[it].hexToBytes()).txid }
        assertArrayEquals(header.copyOfRange(36, 68), BlockBuilder.merkleRoot(txids))
    }

    @Test
    fun witnessCommitmentMatchesTheRealSegwitBlockCoinbase() {
        val txs = (1 until blockTxs.size).map { Tx.parse(blockTxs[it].hexToBytes()) }
        assertTrue(txs.any { it.hasWitness })
        val root = BlockBuilder.witnessMerkleRoot(txs.map { it.wtxid })
        val script = BlockBuilder.witnessCommitmentScript(root)
        assertEquals(38, script.size)
        assertEquals("6a24aa21a9ed" + RealMainnetData.BLOCK_977255_COMMITMENT, script.toHex())
        // y esta presente como salida de la coinbase real
        assertTrue(blockTxs[0].contains(script.toHex()))
        // BlockAssembly calcula el mismo script desde las mismas txs
        val asm = BlockAssembly(977_255, "", byteArrayOf(0), txs, 0)
        assertArrayEquals(script, asm.commitmentScript)
    }

    @Test
    fun blockWeightMatchesApiWeight() {
        val (full, legacy) = coinbase()
        val cbWeight = 3L * legacy.size + full.size
        val txsWeight = (1 until blockTxs.size).sumOf { Tx.parse(blockTxs[it].hexToBytes()).weight }
        val total = 4L * (80 + 1) + cbWeight + txsWeight // varint(17) = 1 byte
        assertEquals(RealMainnetData.BLOCK_977255_WEIGHT.toLong(), total)
    }

    @Test
    fun rejectsMalformedAndCoinbaseTransactions() {
        val raw = RealMainnetData.SEGWIT_HEX.hexToBytes()
        assertNull(Tx.parseOrNull(raw.copyOf(raw.size - 1)))                 // truncada
        assertNull(Tx.parseOrNull(raw + byteArrayOf(0)))                      // bytes sobrantes
        assertNull(Tx.parseOrNull(ByteArray(0)))
        assertNull(Tx.parseOrNull(raw.copyOf().also { it[5] = 2 }))           // flag de witness invalido
        val noWitnessItems = Tx.serialize(2, listOf(TxIn(TestTxs.confirmedPrev(1), 0, ByteArray(0), 0xFFFFFFFFL, emptyList())),
            listOf(com.btcminer.pixel.solo.TxOut(1, byteArrayOf(0x51))), 0, witness = true)
        assertNull(Tx.parseOrNull(noWitnessItems))                            // marker/flag sin datos de witness: no canonica
        assertNotNull(Tx.parseOrNull(blockTxs[11].hexToBytes()))
        val cb = coinbase().second
        assertNull(Tx.parseOrNull(cb))                                        // la coinbase no se admite como tx suelta
        try { Tx.parse(cb); fail() } catch (e: IllegalArgumentException) { /* esperado */ }
    }

    @Test
    fun sigopsBoundIsAtLeastTheLegacyCount() {
        // P2PKH real (scriptPubKey con OP_CHECKSIG): cada salida legacy cuenta >= 4
        var checked = 0
        for (i in 1 until blockTxs.size) {
            val tx = Tx.parse(blockTxs[i].hexToBytes())
            val legacyOutOps = tx.outputs.sumOf { Tx.scriptSigops(it.script, false) }
            assertTrue(tx.sigopsCostUpperBound() >= 4 * legacyOutOps)
            checked++
        }
        assertEquals(16, checked)
        assertEquals(1, Tx.scriptSigops(byteArrayOf(0x76, 0xa9.toByte(), 0x14) + ByteArray(20) + byteArrayOf(0x88.toByte(), 0xac.toByte()), false))
        assertEquals(20, Tx.scriptSigops(byteArrayOf(0x52, 0xae.toByte()), false)) // OP_2 OP_CHECKMULTISIG sin conteo preciso
        assertEquals(2, Tx.scriptSigops(byteArrayOf(0x52, 0xae.toByte()), true))
    }
}
