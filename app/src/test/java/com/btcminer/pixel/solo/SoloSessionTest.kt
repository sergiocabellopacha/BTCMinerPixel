package com.btcminer.pixel.solo

import com.btcminer.pixel.solo.net.ChainTip
import com.btcminer.pixel.solo.net.SoloNetStatus
import com.btcminer.pixel.solo.net.SubmitReport
import com.btcminer.pixel.solo.net.TipSource
import com.btcminer.pixel.stratum.JobBuilder
import com.btcminer.pixel.stratum.hashHeader
import com.btcminer.pixel.stratum.headerWithNonce
import com.btcminer.pixel.stratum.sha256d
import com.btcminer.pixel.util.hexToBytes
import com.btcminer.pixel.util.toHex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder

private class FakeTips : TipSource {
    override val tip = MutableStateFlow<ChainTip?>(null)
    override val status = MutableStateFlow(SoloNetStatus(0, 6, null, "", 0, 0, 0, null))
    val submitted = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
    /** Resultados a devolver en orden; cuando se agotan, SubmitReport(3, 4). */
    val results = java.util.concurrent.ConcurrentLinkedQueue<SubmitReport>()
    override fun start() {}
    override fun stop() {}
    override suspend fun submitBlock(block: ByteArray): SubmitReport {
        submitted.add(block)
        return results.poll() ?: SubmitReport(3, 4)
    }
}

private class FakeEngine : SoloEngine {
    class Job(val gen: Long, val headers: ByteArray, val target: ByteArray)
    val jobs = ArrayList<Job>()
    val threadHeaders = ArrayList<Triple<Int, Long, ByteArray>>()
    var shares = LongArray(0)
    var exhausted = 0L
    override fun setJob(generation: Long, headers: ByteArray, shareTarget: ByteArray) { jobs.add(Job(generation, headers, shareTarget)) }
    override fun setThreadHeader(thread: Int, generation: Long, header76: ByteArray) { threadHeaders.add(Triple(thread, generation, header76)) }
    override fun pollShares(): LongArray = shares.also { shares = LongArray(0) }
    override fun exhaustedMask(): Long = exhausted.also { exhausted = 0 }
}

class SoloSessionTest {
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val tips = FakeTips()
    private val engine = FakeEngine()
    private val address = "bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq"
    private val found = ArrayList<FoundBlock>()
    private val session = SoloSession(
        scope, tips, engine, address, "test-tag", threads = 4, nowSec = { 1_700_000_000L }, onBlockFound = { found.add(it) },
    )

    @After fun tearDown() { scope.cancel() }

    private fun tip(height: Long, hash: Char = 'a', nextNbits: Long = 0x207fffffL) = ChainTip(
        height, hash.toString().repeat(64), 0x20000000, 1_699_999_000L, 0x207fffffL, 1_699_990_000L, nextNbits,
    )

    private fun peers(n: Int) { tips.status.value = SoloNetStatus(n, 6, 100, "ok", 10, 2, 2, 1) }

    private fun mineNonce(prefix: ByteArray, target: ByteArray): Int {
        val t = BigInteger(1, target)
        var n = 0
        while (BigInteger(1, hashHeader(headerWithNonce(prefix, n))) > t) n++
        return n
    }

    @Test
    fun doesNotMineWithoutPeersOrDifficulty() {
        session.start()
        tips.tip.value = tip(100)
        assertFalse(session.ready)
        assertTrue(engine.jobs.isEmpty())
        peers(1)
        assertFalse(session.ready)
        assertTrue(engine.jobs.isEmpty())
        tips.tip.value = tip(100, nextNbits = 0)
        peers(3)
        assertFalse(session.ready)
        assertTrue(session.stateText.contains("dificultad"))
        assertTrue(engine.jobs.isEmpty())
        tips.tip.value = tip(100)
        assertTrue(session.ready)
        assertEquals(1, engine.jobs.size)
    }

    @Test
    fun endToEndFindsBlockAndSubmitsIt() {
        session.start()
        peers(2)
        val t = tip(840_000)
        tips.tip.value = t
        assertTrue(session.ready)
        val job = engine.jobs.single()
        assertEquals(4 * 76, job.headers.size)
        val prefixes = (0 until 4).map { job.headers.copyOfRange(it * 76, it * 76 + 76) }
        assertEquals(4, prefixes.map { it.toHex() }.toSet().size) // merkle roots distintos
        assertEquals("7fffff" + "00".repeat(29), job.target.toHex())

        val nonce = mineNonce(prefixes[2], job.target)
        engine.shares = longArrayOf(2, job.gen, nonce.toLong() and 0xFFFFFFFFL)
        session.poll()

        assertEquals(1, session.blocksFound)
        assertEquals(1, tips.submitted.size)
        assertEquals(840_001L, found.single().height)
        val block = tips.submitted.single()
        assertEquals(session.lastBlockHash, hashHeader(block.copyOfRange(0, 80)).toHex())

        // Parseo del bloque
        val bb = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x20000000, bb.getInt(0))
        assertArrayEquals(t.hashHex.hexToBytes().reversedArray(), block.copyOfRange(4, 36))
        val merkle = block.copyOfRange(36, 68)
        assertEquals(1_700_000_000L, bb.getInt(68).toLong() and 0xFFFFFFFFL)
        assertEquals(0x207fffffL, bb.getInt(72).toLong() and 0xFFFFFFFFL)
        assertEquals(nonce, bb.getInt(76))
        assertEquals(1, block[80].toInt()) // varint tx count
        val cb = block.copyOfRange(81, block.size)
        assertArrayEquals(merkle, sha256d(cb)) // un solo tx: merkle root = txid
        assertTrue(BigInteger(1, hashHeader(block.copyOfRange(0, 80))) <= BigInteger(1, job.target))

        val c = ByteBuffer.wrap(cb).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(2, c.getInt(0))
        assertEquals(1, cb[4].toInt())
        assertArrayEquals(ByteArray(32), cb.copyOfRange(5, 37))
        assertEquals(-1, c.getInt(37))
        val sigLen = cb[41].toInt() and 0xFF
        val sig = cb.copyOfRange(42, 42 + sigLen)
        assertTrue(sigLen <= 100)
        assertEquals(BlockBuilder.bip34Push(840_001).toHex(), sig.copyOfRange(0, 4).toHex())
        assertTrue(String(sig, Charsets.US_ASCII).endsWith("test-tag"))
        var off = 42 + sigLen
        assertEquals(-1, c.getInt(off)); off += 4
        assertEquals(1, cb[off].toInt()); off += 1
        assertEquals(BlockBuilder.subsidySats(840_001), c.getLong(off)); off += 8
        val spkLen = cb[off].toInt(); off += 1
        assertEquals("0014e8df018c7e326cc253faac7e46cdc51e68542c42", cb.copyOfRange(off, off + spkLen).toHex()); off += spkLen
        assertEquals(0, c.getInt(off)); off += 4
        assertEquals(cb.size, off)
    }

    @Test
    fun newTipAbandonsOldJobAndExhaustionGetsNewHeader() {
        session.start()
        peers(2)
        tips.tip.value = tip(100, 'a')
        val j1 = engine.jobs.last()
        tips.tip.value = tip(101, 'b')
        val j2 = engine.jobs.last()
        assertEquals(2, engine.jobs.size)
        assertTrue(j2.gen > j1.gen)
        // share del job viejo: se descarta
        engine.shares = longArrayOf(0, j1.gen, 0)
        session.poll()
        assertEquals(0, session.blocksFound)
        // hilo 1 agotado: nuevo header distinto, misma generacion
        engine.exhausted = 1L shl 1
        session.poll()
        val (thread, gen, hdr) = engine.threadHeaders.single()
        assertEquals(1, thread)
        assertEquals(j2.gen, gen)
        assertEquals(JobBuilder.PREFIX_SIZE, hdr.size)
        assertNotEquals(j2.headers.copyOfRange(76, 152).toHex(), hdr.toHex())
        // peers caen: no listo
        peers(1)
        assertFalse(session.ready)
    }

    // ---- L1: reloj ----

    private fun sessionWithClock(now: () -> Long, retryMs: Long = 20, repeatMs: Long = 5_000) = SoloSession(
        scope, tips, engine, address, "test-tag", threads = 4, nowSec = now, submitRetryMs = retryMs, submitRepeatMs = repeatMs,
    )

    @Test
    fun refusesToBuildWhenMtpIsMoreThanTwoHoursAheadOfTheClock() {
        var now = 1_700_000_000L
        val sess = sessionWithClock({ now })
        sess.start()
        peers(2)
        // MTP 2 h + 1 s por delante del reloj: antes se recortaba a ahora + 2 h (<= MTP, bloque invalido)
        val t = ChainTip(840_000, "a".repeat(64), 0x20000000, now - 100, 0x207fffffL, now + 7_201, 0x207fffffL)
        tips.tip.value = t
        assertFalse(sess.ready)
        assertTrue(engine.jobs.isEmpty())
        assertTrue(sess.stateText, sess.stateText.startsWith("Reloj del dispositivo incoherente"))
        now += 10                                                    // el reloj avanza lo justo y ya cabe
        peers(3)
        assertTrue(sess.ready)
        assertEquals(1, engine.jobs.size)
    }

    @Test
    fun refusesToMineWhenTheClockIsFarAheadOfTheNetwork() {
        val now = 1_700_000_000L
        val sess = sessionWithClock({ now })
        sess.start()
        // reloj 3 h adelantado: el ultimo bloque real tiene ~3 h 20 min respecto a nuestro reloj y los pares dicen -3 h
        val t = ChainTip(840_000, "a".repeat(64), 0x20000000, now - 12_000, 0x207fffffL, now - 13_000, 0x207fffffL)
        tips.tip.value = t
        tips.status.value = SoloNetStatus(3, 6, 100, "ok", 10, 2, 2, 1, peerTimeOffsetSec = -10_800)
        assertFalse(sess.ready)
        assertTrue(engine.jobs.isEmpty())
        assertTrue(sess.stateText, sess.stateText.startsWith("Reloj del dispositivo incoherente"))
        // los pares coinciden con el reloj local (el bloque es simplemente viejo): se mina
        tips.status.value = SoloNetStatus(3, 6, 100, "ok", 10, 2, 2, 1, peerTimeOffsetSec = 30)
        assertTrue(sess.ready)
        assertEquals(1, engine.jobs.size)
    }

    // ---- L5: reintento del envio ----

    private fun findBlock(sess: SoloSession): Unit {
        sess.start()
        peers(2)
        tips.tip.value = tip(840_000)
        val job = engine.jobs.single()
        val nonce = mineNonce(job.headers.copyOfRange(0, 76), job.target)
        engine.shares = longArrayOf(0, job.gen, nonce.toLong() and 0xFFFFFFFFL)
        sess.poll()
    }

    private fun waitFor(ms: Long = 5_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!cond() && System.currentTimeMillis() < end) Thread.sleep(10)
        assertTrue(cond())
    }

    @Test
    fun foundBlockIsRetriedUntilSomePeerReceivesIt() {
        val sess = sessionWithClock({ 1_700_000_000L })
        repeat(2) { tips.results.add(SubmitReport(0, 0)) }          // sin pares al encontrarlo
        findBlock(sess)
        waitFor { tips.submitted.size >= 3 }                        // 2 fallos y el tercer intento llega
        val block = tips.submitted[0]
        assertTrue(tips.submitted.all { it.contentEquals(block) })
        Thread.sleep(150)
        assertEquals(3, tips.submitted.size)                        // llego a alguien: no se sigue reintentando
    }

    @Test
    fun foundBlockIsPersistedThroughTheSinkEvenWhenSubmitSucceeds() {
        val saved = java.util.concurrent.CopyOnWriteArrayList<Pair<FoundBlock, ByteArray>>()
        val sess = SoloSession(
            scope, tips, engine, address, "test-tag", threads = 4, nowSec = { 1_700_000_000L },
            submitRetryMs = 20, submitRepeatMs = 5_000, foundBlockSink = { b, raw -> saved.add(b to raw) },
        )
        findBlock(sess)                                             // el envio llega a 3 pares
        waitFor { tips.submitted.isNotEmpty() && saved.isNotEmpty() }
        assertEquals(1, saved.size)
        assertEquals(840_001L, saved[0].first.height)
        assertTrue(saved[0].second.contentEquals(tips.submitted[0]))
    }

    @Test
    fun aFailingSinkDoesNotPreventTheSubmit() {
        val sess = SoloSession(
            scope, tips, engine, address, "test-tag", threads = 4, nowSec = { 1_700_000_000L },
            submitRetryMs = 20, submitRepeatMs = 5_000, foundBlockSink = { _, _ -> throw java.io.IOException("disco lleno") },
        )
        findBlock(sess)
        waitFor { tips.submitted.isNotEmpty() }
    }

    @Test
    fun foundBlockRetriesStopWhenTheTipMoves() {
        val sess = sessionWithClock({ 1_700_000_000L })
        repeat(1000) { tips.results.add(SubmitReport(0, 0)) }       // nunca llega a nadie
        findBlock(sess)
        waitFor { tips.submitted.size >= 4 }
        tips.tip.value = tip(840_001, 'b')
        Thread.sleep(100)
        val n = tips.submitted.size
        Thread.sleep(150)
        assertEquals(n, tips.submitted.size)
    }

    @Test
    fun foundBlockIsResentOnceToAllPeersAfterTheRepeatDelayEvenIfItArrived() {
        val sess = sessionWithClock({ 1_700_000_000L }, retryMs = 20, repeatMs = 200)
        findBlock(sess)
        waitFor { tips.submitted.size >= 1 }
        waitFor { tips.submitted.size >= 2 }                        // reenvio unico tras 200 ms
        Thread.sleep(300)
        assertEquals(2, tips.submitted.size)
    }
}
