package com.btcminer.pixel.solo.net

import com.btcminer.pixel.solo.tx.TestTxs
import com.btcminer.pixel.solo.tx.Tx
import com.btcminer.pixel.solo.tx.TxPool
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

private class TxPeer(override val remote: String, val known: Map<String, ByteArray>, val timeSec: Long = 1_700_000_000L) : PeerChannel {
    val inbox = Channel<WireMessage>(Channel.UNLIMITED)
    val sent = CopyOnWriteArrayList<WireMessage>()
    @Volatile var closed = false

    override suspend fun send(msg: WireMessage) {
        if (closed) throw IOException("closed")
        sent.add(msg)
        when (msg.command) {
            "version" -> {
                inbox.send(WireMessage("version", Wire.versionPayload(0, 7, timeSec)))
                inbox.send(WireMessage("verack", ByteArray(0)))
            }
            "getdata" -> for (i in Wire.parseInv(msg.payload)) {
                known[com.btcminer.pixel.util.Hex.encode(i.hashRaw.reversedArray())]?.let { inbox.send(WireMessage("tx", it)) }
            }
            else -> {}
        }
    }

    override suspend fun receive(timeoutMs: Long): WireMessage? {
        val m = withTimeoutOrNull(timeoutMs) { inbox.receiveCatching() } ?: return null
        return m.getOrNull() ?: throw IOException("closed")
    }

    override fun close() { closed = true; inbox.close() }
}

private class TxNet(val known: Map<String, ByteArray>, val timeSec: Long = 1_700_000_000L) : PeerConnector {
    val peers = CopyOnWriteArrayList<TxPeer>()
    override suspend fun connect(host: String, port: Int): PeerChannel = TxPeer(host, known, timeSec).also { peers.add(it) }
}

class SoloNetworkTxTest {
    private val scope = CoroutineScope(Dispatchers.Default + Job())
    private val tx = TestTxs.simple(1)
    private val raw = tx.full

    @After fun tearDown() { scope.cancel() }

    private fun network(net: TxNet, pool: TxPool?) = SoloNetwork(
        scope, {}, 2, { null }, net, { listOf("10.0.0.1", "10.0.0.2") }, listOf("seed.test"),
        httpPollMs = 150, tickMs = 20, txPool = pool,
    )

    private fun inv(t: Tx) = WireMessage("inv", Wire.invPayload(listOf(InvItem(Wire.MSG_TX, t.txid))))

    private suspend fun connected(n: SoloNetwork, net: TxNet) {
        n.start()
        withTimeout(10_000) { while (n.status.value.peersConnected < 2) delay(20) }
        assertEquals(2, net.peers.size)
    }

    @Test
    fun withPoolPeersAreAskedForRelayAndFeefilter() = runBlocking {
        val net = TxNet(emptyMap())
        val n = network(net, TxPool())
        connected(n, net)
        n.stop()
        for (p in net.peers) {
            val v = p.sent.first { it.command == "version" }.payload
            assertEquals(1, v.last().toInt())                                  // relay = true
            val ff = p.sent.first { it.command == "feefilter" }.payload
            assertEquals(1_000L, PayloadReader(ff).u64())
        }
    }

    @Test
    fun withoutPoolBehaviourIsUnchanged() = runBlocking {
        val net = TxNet(mapOf(tx.txidHex to raw))
        val pool = TxPool()
        val n = network(net, null)
        connected(n, net)
        net.peers.forEach { it.inbox.send(inv(tx)) }
        delay(500)
        n.stop()
        for (p in net.peers) {
            assertEquals(0, p.sent.first { it.command == "version" }.payload.last().toInt()) // relay = false
            assertTrue(p.sent.none { it.command == "feefilter" || it.command == "getdata" })
        }
        assertEquals(0, pool.size)
    }

    @Test
    fun invIsAnsweredWithWitnessGetdataOnceAndTxLandsInPool() = runBlocking {
        val net = TxNet(mapOf(tx.txidHex to raw))
        val pool = TxPool()
        val n = network(net, pool)
        connected(n, net)
        net.peers.forEach { it.inbox.send(inv(tx)) }
        withTimeout(10_000) { while (pool.size < 1 || pool.announcerCount(tx.txidHex) < 2) delay(20) }
        n.stop()
        val gets = net.peers.flatMap { p -> p.sent.filter { it.command == "getdata" } }
        assertEquals(1, gets.size)                                              // el segundo anuncio no se vuelve a pedir
        val item = Wire.parseInv(gets[0].payload).single()
        assertEquals(Wire.MSG_WITNESS_TX, item.type)
        assertEquals(2, pool.announcerCount(tx.txidHex))
        val stored = pool.get(tx.txidHex)!!.tx
        assertEquals(tx.txidHex, stored.txidHex)
        assertTrue(stored.hasWitness)
    }

    @Test
    fun unrequestedOrMalformedTxMessagesAreIgnored() = runBlocking {
        val net = TxNet(emptyMap())
        val pool = TxPool()
        val n = network(net, pool)
        connected(n, net)
        net.peers[0].inbox.send(WireMessage("tx", raw))                         // nadie la pidio
        net.peers[0].inbox.send(WireMessage("tx", raw.copyOf(10)))             // basura
        net.peers[0].inbox.send(WireMessage("tx", ByteArray(0)))               // payload omitido por tamano
        delay(500)
        n.stop()
        assertEquals(0, pool.size)
        assertFalse(pool.wasRequested(tx.txidHex))
    }

    @Test
    fun wireTxPayloadAndRelayFlagEncoding() {
        assertEquals(0, Wire.versionPayload(1, 2, 3).last().toInt())
        assertEquals(1, Wire.versionPayload(1, 2, 3, relay = true).last().toInt())
        assertEquals(Wire.versionPayload(1, 2, 3).size, Wire.versionPayload(1, 2, 3, relay = true).size)
        val msg = Wire.encode("tx", raw)
        val m = Wire.read(java.io.ByteArrayInputStream(msg))
        assertEquals("tx", m.command)
        assertEquals(raw.size, m.payload.size)
        val big = Wire.encode("tx", ByteArray(Wire.MAX_TX_PAYLOAD + 1))
        assertEquals(0, Wire.read(java.io.ByteArrayInputStream(big)).payload.size) // demasiado grande: se omite
        assertEquals(8, Wire.feeFilterPayload(1000).size)
    }

    @Test
    fun invFloodFromOnePeerIsCappedAtItsRequestSlots() = runBlocking {
        val net = TxNet(emptyMap())
        val pool = TxPool()
        val n = network(net, pool)
        connected(n, net)
        val flooder = net.peers[0]
        repeat(5) { r ->
            val items = List(400) { i -> InvItem(Wire.MSG_TX, ByteArray(32).also { it[0] = r.toByte(); it[1] = (i shr 8).toByte(); it[2] = i.toByte(); it[3] = 1 }) }
            flooder.inbox.send(WireMessage("inv", Wire.invPayload(items)))
        }
        delay(700)
        n.stop()
        val asked = flooder.sent.filter { it.command == "getdata" }.sumOf { Wire.parseInv(it.payload).size }
        assertTrue("pidio $asked txs a un solo par", asked in 1..TxPool.MAX_REQUESTS_PER_PEER)
    }

    @Test
    fun peerClockOffsetIsPublishedInTheStatus() = runBlocking {
        val net = TxNet(emptyMap(), timeSec = System.currentTimeMillis() / 1000 - 5_000)
        val n = network(net, TxPool())
        connected(n, net)
        val off = withTimeout(10_000) { var o = n.status.value.peerTimeOffsetSec; while (o == null) { delay(20); o = n.status.value.peerTimeOffsetSec }; o }
        n.stop()
        assertTrue("offset $off", off in -5_100L..-4_900L)
    }
}
