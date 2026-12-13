package com.btcminer.pixel.solo.net

import com.btcminer.pixel.util.hexToBytes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.math.BigInteger
import java.util.concurrent.CopyOnWriteArrayList

private val TEST_LIMIT: BigInteger = BigInteger.ONE.shiftLeft(255)
private const val EASY = 0x207fffffL

private fun mine(prevHex: String, time: Long, salt: Int = 0, nbits: Long = EASY): BlockHeader {
    val merkle = ByteArray(32) { salt.toByte() }
    var nonce = 0L
    while (true) {
        val h = BlockHeader.build(0x20000000, prevHex, merkle, time, nbits, nonce)
        if (h.hasValidPow(TEST_LIMIT)) return h
        nonce++
    }
}

/** Chain of [n] mined headers; header i has height base+i. */
private fun buildChain(base: Long, n: Int, salt: Int = 0, startTime: Long = 1_700_000_000L): List<BlockHeader> {
    val out = ArrayList<BlockHeader>()
    var prev = "11".repeat(32)
    for (i in 0 until n) {
        val h = mine(prev, startTime + i * 600L, salt)
        out.add(h); prev = h.hashHex
    }
    return out
}

private class FakeChannel(
    override val remote: String,
    var chain: List<BlockHeader>,
    val extra: Map<String, List<BlockHeader>>,
    val sentBlocks: CopyOnWriteArrayList<ByteArray>,
) : PeerChannel {
    val inbox = Channel<WireMessage>(Channel.UNLIMITED)
    @Volatile var closed = false

    override suspend fun send(msg: WireMessage) {
        if (closed) throw IOException("closed")
        when (msg.command) {
            "version" -> {
                inbox.send(WireMessage("version", Wire.versionPayload(chain.size, 7, 1_700_000_000L)))
                inbox.send(WireMessage("verack", ByteArray(0)))
            }
            "getheaders" -> {
                val r = PayloadReader(msg.payload)
                r.u32()
                val n = r.varInt().toInt()
                val loc = List(n) { r.bytes(32).reversedArray().let { b -> com.btcminer.pixel.util.Hex.encode(b) } }
                val reply = loc.firstNotNullOfOrNull { l ->
                    val idx = chain.indexOfFirst { it.hashHex == l }
                    when {
                        idx >= 0 -> chain.drop(idx + 1)
                        extra.containsKey(l) -> extra[l]
                        else -> null
                    }
                } ?: emptyList()
                inbox.send(WireMessage("headers", Wire.headersPayload(reply)))
            }
            "block" -> sentBlocks.add(msg.payload)
            else -> {}
        }
    }

    override suspend fun receive(timeoutMs: Long): WireMessage? {
        val m = withTimeoutOrNull(timeoutMs) { inbox.receiveCatching() } ?: return null
        return m.getOrNull() ?: throw IOException("closed")
    }

    fun announce(h: BlockHeader) { chain = chain + h; inbox.trySend(WireMessage("headers", Wire.headersPayload(listOf(h)))) }
    override fun close() { closed = true; inbox.close() }
}

private class FakeNet(val chains: List<List<BlockHeader>>, val extra: Map<String, List<BlockHeader>> = emptyMap()) : PeerConnector {
    val channels = CopyOnWriteArrayList<FakeChannel>()
    val sentBlocks = CopyOnWriteArrayList<ByteArray>()
    private var next = 0
    override suspend fun connect(host: String, port: Int): PeerChannel {
        val idx = synchronized(this) { next++ }
        val ch = FakeChannel(host, chains[idx % chains.size], extra, sentBlocks)
        channels.add(ch)
        return ch
    }
}

class SoloNetworkTest {
    private val scope = CoroutineScope(Dispatchers.Default + Job())
    private val logs = CopyOnWriteArrayList<String>()

    @After fun tearDown() { scope.cancel() }

    private fun http(
        chain: List<BlockHeader>, base: Long,
        tipOf: (Int) -> Pair<String, Long?> = { chain.last().hashHex to base + chain.size - 1 },
        extraHeights: Map<Long, String> = emptyMap(),
    ) = HttpFetcher { url ->
        val tipHashIdx = listOf("mempool.space/api/blocks/tip/hash", "blockstream.info/api/blocks/tip/hash", "blockchain.info/q/latesthash").indexOfFirst { url.contains(it) }
        val tipHeightIdx = listOf("mempool.space/api/blocks/tip/height", "blockstream.info/api/blocks/tip/height", "blockchain.info/q/getblockcount").indexOfFirst { url.contains(it) }
        when {
            tipHashIdx >= 0 -> tipOf(tipHashIdx).first
            tipHeightIdx >= 0 -> tipOf(tipHeightIdx).second?.toString()
            url.contains("/api/block-height/") -> {
                val h = url.substringAfterLast('/').toLong()
                extraHeights[h] ?: chain.getOrNull((h - base).toInt())?.hashHex
            }
            else -> null
        }
    }

    private fun network(f: HttpFetcher, c: PeerConnector, peers: Int = 3) = SoloNetwork(
        scope, { logs.add(it) }, peers, f, c,
        { (1..peers).map { "10.0.0.$it" } },
        listOf("seed.test"), httpPollMs = 150, tickMs = 20, powLimit = TEST_LIMIT,
    )

    @Test
    fun agreeingSourcesYieldTip() = runBlocking {
        val base = 100_000L
        val chain = buildChain(base, 31)
        val net = network(http(chain, base), FakeNet(listOf(chain)))
        net.start()
        val tip = withTimeout(15_000) { net.tip.filterNotNull().first() }
        net.stop()
        assertEquals(base + 30, tip.height)
        assertEquals(chain.last().hashHex, tip.hashHex)
        assertEquals(EASY, tip.nbits)
        assertEquals(EASY, tip.nextNbits)
        assertEquals(0x20000000, tip.version)
        assertEquals(chain.last().timeSec, tip.timeSec)
        assertEquals(chain[25].timeSec, tip.medianTimePast) // median of the last 11 (indices 20..30)
        assertTrue(net.status.value.headersValidated >= 11)
        assertEquals(3, net.status.value.httpSourcesAgree)
    }

    @Test
    fun disagreeingHttpSourcesYieldNoTip() = runBlocking {
        val base = 100_000L
        val chain = buildChain(base, 31)
        val other = buildChain(base, 31, salt = 9)
        val h = http(chain, base, tipOf = { i ->
            when (i) { 0 -> chain.last().hashHex; 1 -> other.last().hashHex; else -> chain[29].hashHex } to (base + 30)
        })
        val net = network(h, FakeNet(listOf(chain)))
        net.start()
        delay(1_500)
        net.stop()
        assertNull(net.tip.value)
    }

    @Test
    fun peersOnAnotherChainYieldNoTip() = runBlocking {
        val base = 100_000L
        val chain = buildChain(base, 31)
        fun fork(salt: Int): List<BlockHeader> {
            val out = ArrayList(chain.take(19))
            repeat(12) { out.add(mine(out.last().hashHex, out.last().timeSec + 600, salt)) }
            return out
        }
        // HTTP agrees on `chain`, but the two peers serve forks (sharing the anchor) that never reach the agreed hash
        val n2 = network(http(chain, base), FakeNet(listOf(fork(1), fork(2))), peers = 2)
        n2.start()
        delay(1_500)
        n2.stop()
        assertNull(n2.tip.value)
        assertTrue(logs.any { it.contains("no alcanza el tip HTTP") })
    }

    @Test
    fun followsNewBlocksOnlyWithPeerQuorum() = runBlocking {
        val base = 100_000L
        val full = buildChain(base, 32)
        val chain = full.take(31)
        val fake = FakeNet(listOf(chain))
        val net = network(http(chain, base), fake, peers = 2)
        net.start()
        withTimeout(15_000) { net.tip.filterNotNull().first() }
        withTimeout(10_000) { while (fake.channels.count { !it.closed } < 2) delay(20) }
        withTimeout(10_000) { while (net.status.value.peersConnected < 2) delay(20) }
        fake.channels[0].announce(full[31])
        delay(600)
        assertEquals(base + 30, net.tip.value!!.height) // only one peer claims it
        fake.channels[1].announce(full[31])
        val t = withTimeout(10_000) { net.tip.first { it != null && it.height == base + 31 }!! }
        net.stop()
        assertEquals(full[31].hashHex, t.hashHex)
        assertEquals(full[31].timeSec, t.timeSec)
        assertEquals(full[26].timeSec, t.medianTimePast)
    }

    @Test
    fun badNbitsExtensionIsRejected() = runBlocking {
        val base = 100_000L
        val chain = buildChain(base, 31)
        val fake = FakeNet(listOf(chain))
        val net = network(http(chain, base), fake, peers = 2)
        net.start()
        withTimeout(15_000) { net.tip.filterNotNull().first() }
        withTimeout(10_000) { while (net.status.value.peersConnected < 2) delay(20) }
        val bad = mine(chain.last().hashHex, chain.last().timeSec + 600, nbits = 0x2000ffffL) // valid PoW, wrong nbits
        fake.channels.forEach { it.announce(bad) }
        delay(800)
        net.stop()
        assertEquals(base + 30, net.tip.value!!.height)
        assertTrue(logs.any { it.contains("nbits inesperado") })
    }

    @Test
    fun retargetBoundaryComputesNextNbits() = runBlocking {
        val tipHeight = 2016L * 50 - 1
        val base = tipHeight - 30
        val chain = buildChain(base, 31)
        val firstH = tipHeight - 2015
        val loc = mine("22".repeat(32), 1_600_000_000L, salt = 5)
        val first = mine(loc.hashHex, chain.last().timeSec - Pow.TARGET_TIMESPAN * 2, salt = 6) // faster: 2x period
        val fake = FakeNet(listOf(chain), extra = mapOf(loc.hashHex to listOf(first)))
        val f = http(chain, base, extraHeights = mapOf(firstH to first.hashHex, firstH - 1 to loc.hashHex))
        val net = network(f, fake, peers = 2)
        net.start()
        val tip = withTimeout(30_000) { net.tip.filterNotNull().first() }
        net.stop()
        assertEquals(tipHeight, tip.height)
        // timespan = 2 weeks exactly would keep nbits; here chain.last - first = 2 weeks*2 clamped by rule
        assertEquals(Pow.retarget(EASY, first.timeSec, chain.last().timeSec, TEST_LIMIT), tip.nextNbits)
        assertTrue(tip.nextNbits != 0L)
    }

    @Test
    fun retargetWithoutVerifiableStartGivesZero() = runBlocking {
        val tipHeight = 2016L * 50 - 1
        val base = tipHeight - 30
        val chain = buildChain(base, 31)
        val net = network(http(chain, base), FakeNet(listOf(chain)), peers = 2)
        net.start()
        val tip = withTimeout(40_000) { net.tip.filterNotNull().first() }
        net.stop()
        assertEquals(tipHeight, tip.height)
        assertEquals(0L, tip.nextNbits)
    }

    @Test
    fun submitBlockSendsToAllPeers() = runBlocking {
        val base = 100_000L
        val chain = buildChain(base, 31)
        val fake = FakeNet(listOf(chain))
        val net = network(http(chain, base), fake, peers = 3)
        net.start()
        withTimeout(15_000) { net.tip.filterNotNull().first() }
        withTimeout(10_000) { while (net.status.value.peersConnected < 3) delay(20) }
        val rep = net.submitBlock(ByteArray(200) { 1 })
        net.stop()
        assertEquals(SubmitReport(3, 3), rep)
        assertEquals(3, fake.sentBlocks.size)
    }
}
