package com.btcminer.pixel.solo

import com.btcminer.pixel.solo.net.ChainTip
import com.btcminer.pixel.solo.net.PayloadReader
import com.btcminer.pixel.solo.net.SoloNetStatus
import com.btcminer.pixel.solo.net.SubmitReport
import com.btcminer.pixel.solo.net.TipSource
import com.btcminer.pixel.solo.tx.FakeApis
import com.btcminer.pixel.solo.tx.TestTxs
import com.btcminer.pixel.solo.tx.Tx
import com.btcminer.pixel.solo.tx.TxManager
import com.btcminer.pixel.solo.tx.TxPool
import com.btcminer.pixel.solo.tx.TxVerifier
import com.btcminer.pixel.stratum.hashHeader
import com.btcminer.pixel.stratum.headerWithNonce
import com.btcminer.pixel.stratum.sha256d
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

private class TxFakeTips : TipSource {
    override val tip = MutableStateFlow<ChainTip?>(null)
    override val status = MutableStateFlow(SoloNetStatus(0, 6, null, "", 0, 0, 0, null))
    val submitted = ArrayList<ByteArray>()
    override fun start() {}
    override fun stop() {}
    override suspend fun submitBlock(block: ByteArray): SubmitReport { submitted.add(block); return SubmitReport(1, 1) }
}

private class TxFakeEngine : SoloEngine {
    class Job(val gen: Long, val headers: ByteArray, val target: ByteArray)
    val jobs = ArrayList<Job>()
    var shares = LongArray(0)
    override fun setJob(generation: Long, headers: ByteArray, shareTarget: ByteArray) { jobs.add(Job(generation, headers, shareTarget)) }
    override fun setThreadHeader(thread: Int, generation: Long, header76: ByteArray) {}
    override fun pollShares(): LongArray = shares.also { shares = LongArray(0) }
    override fun exhaustedMask(): Long = 0
}

class SoloSessionTxTest {
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val tips = TxFakeTips()
    private val engine = TxFakeEngine()
    private val apis = FakeApis()
    private val pool = TxPool()
    private val mgr = TxManager(pool, TxVerifier(apis.fetcher), politeDelayMs = 0)
    private var nowMs = 10_000_000L
    private val session = SoloSession(
        scope, tips, engine, "bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq", "t", threads = 4, nowSec = { 1_700_000_000L },
        txs = mgr, clockMs = { nowMs }, txIntervalMs = Long.MAX_VALUE / 4,
    )

    private val parent = TestTxs.simple(1)
    private val child = TestTxs.spending(parent)
    private val other = TestTxs.tx(listOf(TestTxs.confirmedPrev(3) to 0L), witness = false)

    @After fun tearDown() { scope.cancel() }

    private fun tip(height: Long, c: Char = 'a') = ChainTip(
        height, c.toString().repeat(64), 0x20000000, 1_699_999_000L, 0x207fffffL, 1_699_990_000L, 0x207fffffL,
    )

    private fun setupTxs() {
        apis.synced(tip(840_000))
        for (t in listOf(parent, child, other)) { pool.noteAnnounce(t.txidHex, 1); pool.noteAnnounce(t.txidHex, 2); pool.add(t) }
        apis.parent(parent.inputs[0].prevTxidHex, true)
        apis.parent(other.inputs[0].prevTxidHex, true)
        apis.tx(parent, 300, 300); apis.tx(child, 5_000, 5_001); apis.tx(other, 1_000, 1_000)
    }

    private fun mineNonce(prefix: ByteArray, target: ByteArray): Int {
        val t = BigInteger(1, target)
        var n = 0
        while (BigInteger(1, hashHeader(headerWithNonce(prefix, n))) > t) n++
        return n
    }

    private fun start(height: Long = 840_000) {
        session.start()
        tips.status.value = SoloNetStatus(2, 6, 100, "ok", 10, 2, 2, 1)
        tips.tip.value = tip(height)
    }

    @Test
    fun firstJobIsCoinbaseOnlyThenTxsAreAddedAfterVerification() = runBlocking {
        setupTxs()
        start()
        assertEquals(1, engine.jobs.size)
        assertEquals(0, session.txIncluded)
        assertEquals(3, session.txPoolSize)
        session.txRefresh()                                   // verifica pero aun no ha pasado el minimo entre reconstrucciones
        assertEquals(1, engine.jobs.size)
        nowMs += 31_000
        session.txRefresh()
        assertEquals(2, engine.jobs.size)
        assertEquals(3, session.txIncluded)
        assertEquals(300L + 5_000L + 1_000L, session.txFeesSats)
        assertEquals(parent.weight + child.weight + other.weight, session.txWeight)
        assertTrue(engine.jobs[1].gen > engine.jobs[0].gen)
        assertEquals(4 * 76, engine.jobs[1].headers.size)
        nowMs += 31_000
        session.txRefresh()                                   // sin cambios: no se reconstruye
        assertEquals(2, engine.jobs.size)
    }

    @Test
    fun foundBlockMatchesTheHeaderThatWasMined() = runBlocking {
        setupTxs()
        start()
        nowMs += 31_000
        session.txRefresh(); session.txRefresh()
        val job = engine.jobs.last()
        val prefix = job.headers.copyOfRange(2 * 76, 3 * 76)
        val nonce = mineNonce(prefix, job.target)
        engine.shares = longArrayOf(2, job.gen, nonce.toLong() and 0xFFFFFFFFL)
        session.poll()

        assertEquals(1, tips.submitted.size)
        val block = tips.submitted.single()
        assertEquals(session.lastBlockHash, com.btcminer.pixel.util.Hex.encode(hashHeader(block.copyOfRange(0, 80))))
        assertTrue(BigInteger(1, hashHeader(block.copyOfRange(0, 80))) <= BigInteger(1, job.target))
        assertArrayEquals(prefix, block.copyOfRange(0, 76))

        val r = PayloadReader(block); r.skip(80)
        assertEquals(4L, r.varInt())
        val cbStart = r.pos
        r.skip(4); assertEquals(0, r.u8()); assertEquals(1, r.u8())      // coinbase con witness (hay txs segwit)
        r.skip(1 + 32 + 4); r.skip(r.varInt().toInt()); r.skip(4)
        assertEquals(2L, r.varInt())
        assertEquals(BlockBuilder.subsidySats(840_001) + 6_300, r.u64())  // subsidio + comisiones reclamadas (min de las 2 APIs)
        r.skip(r.varInt().toInt()); r.skip(8); r.skip(r.varInt().toInt())
        r.skip(1 + 1 + 32 + 4)
        val cbFull = block.copyOfRange(cbStart, r.pos)
        // orden por feerate con padres antes que hijos: la legacy (mejor feerate que el padre), el padre, el hijo
        val order = listOf(other, parent, child)
        val parsed = order.map { Tx.parse(r.bytes(it.full.size)) }
        assertEquals(0, r.remaining)
        assertEquals(order.map { it.txidHex }, parsed.map { it.txidHex })
        // la raiz de Merkle de la cabecera se recalcula desde la coinbase serializada y los txids de las txs
        val cbLegacy = cbFull.copyOfRange(0, 4) + cbFull.copyOfRange(6, cbFull.size - 4 - 34) + cbFull.copyOfRange(cbFull.size - 4, cbFull.size)
        val root = BlockBuilder.merkleRoot(listOf(sha256d(cbLegacy)) + parsed.map { it.txid })
        assertArrayEquals(root, block.copyOfRange(36, 68))
        assertEquals(3, session.txIncluded)
    }

    @Test
    fun oldGenerationShareOfTheSameTipStillBuildsAValidBlock() = runBlocking {
        setupTxs()
        start()
        val job1 = engine.jobs.last()
        nowMs += 31_000
        session.txRefresh(); session.txRefresh()
        assertEquals(2, engine.jobs.size)
        val prefix = job1.headers.copyOfRange(0, 76)
        val nonce = mineNonce(prefix, job1.target)
        engine.shares = longArrayOf(0, job1.gen, nonce.toLong() and 0xFFFFFFFFL)
        session.poll()
        assertEquals(1, tips.submitted.size)
        assertEquals(1, tips.submitted[0][80].toInt())                  // el bloque del trabajo 1 es coinbase-only
        assertArrayEquals(sha256d(tips.submitted[0].copyOfRange(81, tips.submitted[0].size)), tips.submitted[0].copyOfRange(36, 68))
    }

    @Test
    fun newTipDropsTxsUntilReverified() = runBlocking {
        setupTxs()
        start()
        nowMs += 31_000
        session.txRefresh(); session.txRefresh()
        assertEquals(3, session.txIncluded)
        tips.tip.value = tip(840_001, 'b')
        assertEquals(3, engine.jobs.size)
        assertEquals(0, session.txIncluded)                              // nunca txs sin verificar contra el tip nuevo
        // el bloque nuevo confirma 'other'
        apis.tx(other, 1_000, 1_000, confirmed = true)
        apis.block("b".repeat(64), other.txidHex)
        apis.tipIs("b".repeat(64))
        nowMs += 31_000
        session.txRefresh(); session.txRefresh()
        assertEquals(4, engine.jobs.size)
        assertEquals(2, session.txIncluded)
        assertEquals(5_300L, session.txFeesSats)
    }

    @Test
    fun disabledModeIsCoinbaseOnly() {
        val plain = SoloSession(scope, tips, engine, "bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq", "t", threads = 4, nowSec = { 1_700_000_000L })
        plain.start()
        tips.status.value = SoloNetStatus(2, 6, 100, "ok", 10, 2, 2, 1)
        tips.tip.value = tip(840_000)
        assertEquals(false, plain.txEnabled)
        assertEquals(0, plain.txPoolSize)
        assertEquals(0, plain.txIncluded)
        runBlocking { plain.txRefresh() }
        assertEquals(1, engine.jobs.size)
    }
}
