package com.btcminer.pixel.stratum

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private class FakeTransport : StratumTransport {
    val incoming = Channel<String>(Channel.UNLIMITED) // pool -> client
    val sent = Channel<String>(Channel.UNLIMITED) // client -> pool

    @Volatile var closed = false

    override suspend fun connect() {}
    override suspend fun readLine(): String? = incoming.receiveCatching().getOrNull()
    override suspend fun writeLine(line: String) {
        sent.send(line)
    }

    override fun close() {
        closed = true
        incoming.close()
    }
}

class StratumClientTest {
    private lateinit var scope: CoroutineScope
    private val config = StratumConfig("pool.test", 3333, false, "bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq", "pixel9pro")

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private suspend fun <T> Channel<T>.next(): T = withTimeout(5_000) { receive() }

    private fun obj(line: String): JsonObject = Json.parseToJsonElement(line).jsonObject

    @Test
    fun fullSessionSubscribeAuthorizeNotifySubmit() = runBlocking {
        val fake = FakeTransport()
        val client = StratumClient(config, scope, { fake })
        val events = Channel<StratumEvent>(Channel.UNLIMITED)
        val collector = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            client.events.collect { events.send(it) }
        }
        val runner: Job = scope.launch { client.start() }

        assertEquals(StratumEvent.Connected, events.next())

        // subscribe
        val sub = obj(fake.sent.next())
        assertEquals("mining.subscribe", sub["method"]!!.jsonPrimitive.content)
        assertEquals(1, sub["id"]!!.jsonPrimitive.int)
        fake.incoming.send("""{"id":1,"result":[[["mining.set_difficulty","d"],["mining.notify","n"]],"08000002",4],"error":null}""")
        assertEquals(StratumEvent.Subscribed("08000002", 4), events.next())

        // authorize with address.worker and password
        val auth = obj(fake.sent.next())
        assertEquals("mining.authorize", auth["method"]!!.jsonPrimitive.content)
        val authParams: JsonArray = auth["params"]!!.jsonArray
        assertEquals(config.username, authParams[0].jsonPrimitive.content)
        assertEquals("x", authParams[1].jsonPrimitive.content)
        fake.incoming.send("""{"id":2,"result":true,"error":null}""")
        assertEquals(StratumEvent.Authorized(true), events.next())

        // difficulty + job
        fake.incoming.send("""{"id":null,"method":"mining.set_difficulty","params":[2]}""")
        assertEquals(StratumEvent.Difficulty(2.0), events.next())

        val prev = "0a8ce26f72b3f1b646a2a6c14ff763ae65831e939c085ae10019d66800000000"
        fake.incoming.send(
            """{"id":null,"method":"mining.notify","params":["job42","$prev","01000000","ffffffff",["${"11".repeat(32)}"],"20000000","1d00ffff","504e86b9",true]}""",
        )
        val jobEvent = events.next() as StratumEvent.Job
        assertEquals(
            MiningJob("job42", prev, "01000000", "ffffffff", listOf("11".repeat(32)), "20000000", "1d00ffff", "504e86b9", true),
            jobEvent.job,
        )

        // submit accepted
        val id1 = client.submit("job42", "00000001", "504e86b9", "7c2bac1d")
        val s1 = obj(fake.sent.next())
        assertEquals("mining.submit", s1["method"]!!.jsonPrimitive.content)
        assertEquals(id1, s1["id"]!!.jsonPrimitive.int)
        assertEquals(
            listOf(config.username, "job42", "00000001", "504e86b9", "7c2bac1d"),
            s1["params"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        fake.incoming.send("""{"id":$id1,"result":true,"error":null}""")
        assertEquals(StratumEvent.ShareResult(id1, true, null), events.next())

        // submit rejected
        val id2 = client.submit("job42", "00000002", "504e86b9", "00000001")
        assertTrue(id2 != id1)
        fake.sent.next()
        fake.incoming.send("""{"id":$id2,"result":null,"error":[23,"Low difficulty share",null]}""")
        assertEquals(StratumEvent.ShareResult(id2, false, "Low difficulty share"), events.next())

        // malformed line is ignored, session stays up
        fake.incoming.send("not json")
        fake.incoming.send("""{"id":null,"method":"mining.set_difficulty","params":[4]}""")
        assertEquals(StratumEvent.Difficulty(4.0), events.next())

        client.stop()
        assertEquals(StratumEvent.Disconnected("stopped"), events.next())
        withTimeout(5_000) { runner.join() }
        assertTrue(fake.closed)
        collector.cancel()
    }

    @Test
    fun submitWhenNotConnectedReportsRejection() = runBlocking {
        val client = StratumClient(config, scope, { FakeTransport() })
        val events = Channel<StratumEvent>(Channel.UNLIMITED)
        val collector = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            client.events.collect { events.send(it) }
        }
        val id = client.submit("j", "00", "00000000", "00000000")
        assertEquals(StratumEvent.ShareResult(id, false, "not connected"), events.next())
        collector.cancel()
    }

    @Test
    fun reconnectsWithBackoffAfterServerCloses() = runBlocking {
        val transports = Channel<FakeTransport>(Channel.UNLIMITED)
        val factory = StratumTransportFactory { FakeTransport().also { transports.trySend(it) } }
        val client = StratumClient(config, scope, factory, { 10L })
        val events = Channel<StratumEvent>(Channel.UNLIMITED)
        val collector = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            client.events.collect { events.send(it) }
        }
        val runner = scope.launch { client.start() }

        assertEquals(StratumEvent.Connected, events.next())
        val first = transports.next()
        first.incoming.close() // server hangs up
        val disc = events.next() as StratumEvent.Disconnected
        assertFalse(disc.reason.isEmpty())
        assertEquals(StratumEvent.Connected, events.next()) // second connection
        val second = transports.next()
        assertEquals("mining.subscribe", obj(second.sent.next())["method"]!!.jsonPrimitive.content)

        client.stop()
        withTimeout(5_000) { runner.join() }
        collector.cancel()
    }

    @Test
    fun backoffSchedule() {
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 60_000L, 60_000L), (0..7).map { defaultBackoffMs(it) })
    }
}
