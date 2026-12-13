package com.btcminer.pixel.solo.tx

import com.btcminer.pixel.solo.BlockBuilder
import com.btcminer.pixel.solo.TxOut
import com.btcminer.pixel.solo.net.PayloadReader
import com.btcminer.pixel.stratum.hashHeader
import com.btcminer.pixel.stratum.headerWithNonce
import com.btcminer.pixel.stratum.sha256d
import com.btcminer.pixel.util.toHex
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

class BlockAssemblyTest {
    private val spk = BlockBuilder.scriptPubKeyFor("bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq")
    private val easy = 0x207fffffL
    private val height = 840_001L
    private val prev = ByteArray(32) { (it + 1).toByte() }

    private fun mixedTxs(): List<Tx> {
        val a = TestTxs.simple(1)
        val b = TestTxs.tx(listOf(TestTxs.confirmedPrev(2) to 0L), witness = false)
        val c = TestTxs.spending(a)
        val d = TestTxs.tx(listOf(TestTxs.confirmedPrev(4) to 3L, TestTxs.confirmedPrev(5) to 0L), nOut = 2, witnessBytes = 500)
        val e = TestTxs.tx(listOf(TestTxs.confirmedPrev(6) to 0L), witness = false)
        return listOf(a, b, c, d, e)
    }

    private fun mineNonce(prefix: ByteArray, target: BigInteger): Int {
        var n = 0
        while (BigInteger(1, hashHeader(headerWithNonce(prefix, n)).copyOf()) > target) n++
        return n
    }

    private fun mineBlock(asm: BlockAssembly, extranonce: Long): Triple<ByteArray, BlockAssembly.Coinbase, ByteArray> {
        val cb = asm.coinbase(BlockBuilder.extranonceBytes(extranonce))
        val root = asm.merkleRoot(sha256d(cb.legacy))
        val prefix = BlockBuilder.headerPrefix76(BlockBuilder.BLOCK_VERSION, prev, root, 1_700_000_000L, easy)
        val nonce = mineNonce(prefix, BlockBuilder.compactToTarget(easy))
        val header = headerWithNonce(prefix, nonce)
        return Triple(asm.serializeBlock(header, cb), cb, root)
    }

    @Test
    fun endToEndBlockWithMixedTxsParsesBackAndIsConsistent() {
        val txs = mixedTxs()
        val fees = 12_345L
        val asm = BlockAssembly(height, "tag", spk, txs, fees)
        assertTrue(asm.commitmentScript != null)
        val (block, cb, root) = mineBlock(asm, 7)

        // cabecera
        val header = block.copyOfRange(0, 80)
        assertTrue(BigInteger(1, hashHeader(header)) <= BlockBuilder.compactToTarget(easy))
        assertArrayEquals(root, header.copyOfRange(36, 68))
        val r = PayloadReader(block)
        r.skip(80)
        assertEquals(1L + txs.size, r.varInt())

        // coinbase con witness
        assertEquals(2, r.i32())
        assertEquals(0, r.u8()); assertEquals(1, r.u8())
        assertEquals(1L, r.varInt())
        assertArrayEquals(ByteArray(32), r.bytes(32)); assertEquals(0xFFFFFFFFL, r.u32())
        val sig = r.bytes(r.varInt().toInt()); assertEquals(0xFFFFFFFFL, r.u32())
        assertTrue(sig.size <= BlockBuilder.MAX_SCRIPTSIG)
        assertEquals(2L, r.varInt())
        assertEquals(BlockBuilder.subsidySats(height) + fees, r.u64())
        assertArrayEquals(spk, r.bytes(r.varInt().toInt()))
        assertEquals(0L, r.u64())
        val commit = r.bytes(r.varInt().toInt())
        assertEquals(1L, r.varInt()); assertEquals(32L, r.varInt()); assertArrayEquals(ByteArray(32), r.bytes(32)) // witness reservado
        assertEquals(0L, r.u32())

        // txs en orden, con witness, re-parseables
        val parsed = ArrayList<Tx>()
        for (t in txs) {
            val bytes = r.bytes(t.full.size)
            assertArrayEquals(t.full, bytes)
            parsed.add(Tx.parse(bytes))
        }
        assertEquals(0, r.remaining)

        // merkle: coinbase legacy + txids de las txs parseadas
        val cbLegacy = BlockBuilder.serializeCoinbase(sig, listOf(TxOut(BlockBuilder.subsidySats(height) + fees, spk), TxOut(0, commit)))
        assertArrayEquals(cb.legacy, cbLegacy)
        val txids = listOf(sha256d(cbLegacy)) + parsed.map { it.txid }
        assertArrayEquals(root, BlockBuilder.merkleRoot(txids))
        // compromiso de witness: raiz sobre wtxids (coinbase = 32 ceros)
        val wroot = BlockBuilder.witnessMerkleRoot(parsed.map { it.wtxid })
        assertArrayEquals(BlockBuilder.witnessCommitmentScript(wroot), commit)

        // peso: 3 x tamano sin witness + tamano total, <= 4M
        val stripped = 80 + BlockBuilder.varint(1L + txs.size).size + cb.legacy.size + parsed.sumOf { it.legacy.size }
        val weight = 3L * stripped + block.size
        assertEquals(weight, asm.blockWeight(cb))
        assertTrue(weight <= BlockAssembly.MAX_BLOCK_WEIGHT)
        assertEquals(txs.sumOf { it.weight }, asm.txWeight)
    }

    @Test
    fun differentExtranoncesGiveDifferentMerkleRootsButSameCommitment() {
        val asm = BlockAssembly(height, "", spk, mixedTxs(), 100)
        val c0 = asm.coinbase(BlockBuilder.extranonceBytes(0)); val c1 = asm.coinbase(BlockBuilder.extranonceBytes(1))
        assertNotEquals(sha256d(c0.legacy).toHex(), sha256d(c1.legacy).toHex())
        assertNotEquals(asm.merkleRoot(sha256d(c0.legacy)).toHex(), asm.merkleRoot(sha256d(c1.legacy)).toHex())
        // la salida de compromiso es identica: solo cambia el scriptSig
        val tail0 = c0.legacy.copyOfRange(c0.legacy.size - 80, c0.legacy.size)
        val tail1 = c1.legacy.copyOfRange(c1.legacy.size - 80, c1.legacy.size)
        assertArrayEquals(tail0, tail1)
        // rama por hilo == raiz completa
        val others = mixedTxs().map { it.txid }
        for (c in listOf(c0, c1)) {
            assertArrayEquals(BlockBuilder.merkleRoot(listOf(sha256d(c.legacy)) + others), asm.merkleRoot(sha256d(c.legacy)))
        }
    }

    @Test
    fun merkleBranchWorksForAnyTxCount() {
        for (n in 0..40) {
            val others = (1..n).map { i -> ByteArray(32) { (it * 3 + i).toByte() } }
            val cb = ByteArray(32) { 99 }
            val full = BlockBuilder.merkleRoot(listOf(cb) + others)
            assertArrayEquals("n=$n", full, BlockBuilder.merkleRootFromBranch(cb, BlockBuilder.merkleBranch(others)))
        }
    }

    @Test
    fun legacyOnlyTxsGetNoCommitmentAndNoWitnessCoinbase() {
        val txs = listOf(
            TestTxs.tx(listOf(TestTxs.confirmedPrev(1) to 0L), witness = false),
            TestTxs.tx(listOf(TestTxs.confirmedPrev(2) to 0L), witness = false),
        )
        val asm = BlockAssembly(height, "", spk, txs, 0)
        assertNull(asm.commitmentScript)
        val (block, cb, root) = mineBlock(asm, 1)
        assertArrayEquals(cb.legacy, cb.full)
        assertFalse(block[81 + 4] == 0.toByte() && block[81 + 5] == 1.toByte())
        assertEquals(3, block[80].toInt())
        assertArrayEquals(BlockBuilder.merkleRoot(listOf(sha256d(cb.legacy)) + txs.map { it.txid }), root)
        assertEquals(4L * block.size, asm.blockWeight(cb)) // sin witness: peso = 4 x tamano
    }

    @Test
    fun emptyTxListEqualsTheCoinbaseOnlyBuilder() {
        val asm = BlockAssembly(height, "test-tag", spk, emptyList(), 0)
        val en = BlockBuilder.extranonceBytes(5)
        val cb = asm.coinbase(en)
        assertArrayEquals(BlockBuilder.buildCoinbase(height, en, "test-tag", spk), cb.legacy)
        assertArrayEquals(cb.legacy, cb.full)
        assertArrayEquals(sha256d(cb.legacy), asm.merkleRoot(sha256d(cb.legacy)))
        val header = ByteArray(80)
        assertArrayEquals(BlockBuilder.serializeBlock(header, cb.legacy), asm.serializeBlock(header, cb))
    }

    @Test
    fun coinbaseValueIsSubsidyPlusFeesOnly() {
        val asm = BlockAssembly(height, "", spk, mixedTxs(), 777)
        val cb = asm.coinbase(BlockBuilder.extranonceBytes(0))
        val r = PayloadReader(cb.full)
        r.skip(4 + 2 + 1 + 32 + 4); r.skip(r.varInt().toInt()); r.skip(4); r.varInt()
        assertEquals(BlockBuilder.subsidySats(height) + 777, r.u64())
    }
}
