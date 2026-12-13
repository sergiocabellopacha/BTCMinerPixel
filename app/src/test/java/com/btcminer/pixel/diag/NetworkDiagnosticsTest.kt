package com.btcminer.pixel.diag

import com.btcminer.pixel.solo.net.DnsResolver
import com.btcminer.pixel.solo.net.HttpFetcher
import com.btcminer.pixel.solo.net.PeerChannel
import com.btcminer.pixel.solo.net.PeerConnector
import com.btcminer.pixel.solo.net.Wire
import com.btcminer.pixel.solo.net.WireMessage
import com.btcminer.pixel.stratum.StratumTransport
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException

class NetworkDiagnosticsTest {
    private val hash = "0".repeat(20) + "a".repeat(44)
    private val pool = DiagPool("Test", "pool.example", 3333, false)

    private enum class Mode { OK, TIMEOUT, REFUSED }

    private fun dns(mode: Mode) = DnsResolver {
        when (mode) {
            Mode.OK -> listOf("1.1.1.1", "2.2.2.2", "3.3.3.3", "4.4.4.4")
            Mode.TIMEOUT -> { delay(10_000); emptyList() }
            Mode.REFUSED -> emptyList()
        }
    }

    private fun stratum(mode: Mode, reply: String? = """{"id":1,"result":[[["mining.notify","x"]],"08000002",4],"error":null}""") =
        StratumConnector { _, _, _, _ ->
            object : StratumTransport {
                var sent: String? = null
                var queue = ArrayDeque<String>().also {
                    it.add("""{"id":null,"method":"mining.set_difficulty","params":[1]}""")
                    if (reply != null) it.add(reply)
                }
                override suspend fun connect() {
                    when (mode) {
                        Mode.REFUSED -> throw ConnectException("refused")
                        Mode.TIMEOUT -> delay(10_000)
                        Mode.OK -> {}
                    }
                }
                override suspend fun readLine(): String? = queue.removeFirstOrNull()
                override suspend fun writeLine(line: String) { sent = line }
                override fun close() {}
            }
        }

    private fun peers(mode: Mode) = PeerConnector { _, _ ->
        when (mode) {
            Mode.REFUSED -> throw ConnectException("refused")
            Mode.TIMEOUT -> { delay(10_000); throw IOException("x") }
            Mode.OK -> object : PeerChannel {
                private val q = ArrayDeque<WireMessage>()
                override val remote = "fake"
                override suspend fun send(msg: WireMessage) {
                    if (msg.command == "version") {
                        q.add(WireMessage("version", Wire.versionPayload(100, 1, 1)))
                        q.add(WireMessage("verack", ByteArray(0)))
                    }
                }
                override suspend fun receive(timeoutMs: Long): WireMessage? = q.removeFirstOrNull()
                override fun close() {}
            }
        }
    }

    private fun http(mode: Mode) = HttpFetcher {
        when (mode) {
            Mode.OK -> hash
            Mode.TIMEOUT -> { delay(10_000); null }
            Mode.REFUSED -> null
        }
    }

    private fun diag(d: Mode, s: Mode, p: Mode, h: Mode, log: MutableList<String> = mutableListOf()) =
        NetworkDiagnostics(dns(d), stratum(s), peers(p), http(h), stepTimeoutMs = 200, log = { _, t -> log.add(t) })

    @Test fun allOk() = runBlocking {
        val streamed = mutableListOf<DiagResult>()
        val logs = mutableListOf<String>()
        val rep = diag(Mode.OK, Mode.OK, Mode.OK, Mode.OK, logs).run(pool) { streamed.add(it) }
        assertEquals(6, rep.results.size)
        assertEquals(6, streamed.size)
        assertTrue(rep.allOk)
        assertTrue(rep.poolModeOk && rep.soloModeOk)
        assertTrue(rep.results.first { it.id == DiagIds.STRATUM }.detail.contains("08000002"))
        assertTrue(rep.results.first { it.id == DiagIds.P2P }.detail.startsWith("3 de 3"))
        assertTrue(rep.verdict().contains("Modo pool: FUNCIONARÁ"))
        assertEquals(7, logs.size) // 6 results + verdict
    }

    @Test fun refusedPaths() = runBlocking {
        val rep = diag(Mode.OK, Mode.REFUSED, Mode.REFUSED, Mode.REFUSED).run(pool)
        assertFalse(rep.poolModeOk)
        assertFalse(rep.soloModeOk)
        val st = rep.results.first { it.id == DiagIds.STRATUM }
        assertFalse(st.ok)
        assertTrue(st.detail.contains("rechazada"))
        assertTrue(rep.results.first { it.id == DiagIds.P2P }.detail.startsWith("0 de 3"))
        val v = rep.verdict()
        assertTrue(v.contains("21496") && v.contains("8333") && v.contains("datos móviles"))
    }

    @Test fun timeoutPaths() = runBlocking {
        val rep = diag(Mode.TIMEOUT, Mode.TIMEOUT, Mode.TIMEOUT, Mode.TIMEOUT).run(pool)
        assertTrue(rep.results.none { it.ok })
        assertTrue(rep.results.first { it.id == DiagIds.STRATUM }.detail.contains("tiempo de espera"))
        assertTrue(rep.verdict().contains("No hay conexión a Internet"))
    }

    @Test fun poolFailsButSoloWorks() = runBlocking {
        val rep = diag(Mode.OK, Mode.REFUSED, Mode.OK, Mode.OK).run(pool)
        assertFalse(rep.poolModeOk)
        assertTrue(rep.soloModeOk)
    }

    @Test fun stratumErrorReplyStillProvesRoundTrip() = runBlocking {
        val d = NetworkDiagnostics(dns(Mode.OK), stratum(Mode.OK, """{"id":1,"result":null,"error":[20,"x",null]}"""),
            peers(Mode.OK), http(Mode.OK), stepTimeoutMs = 200, log = { _, _ -> })
        assertTrue(d.run(pool).results.first { it.id == DiagIds.STRATUM }.ok)
    }

    @Test fun stratumGarbageFails() = runBlocking {
        val d = NetworkDiagnostics(dns(Mode.OK), stratum(Mode.OK, "<html>hi</html>"),
            peers(Mode.OK), http(Mode.OK), stepTimeoutMs = 200, log = { _, _ -> })
        assertFalse(d.run(pool).results.first { it.id == DiagIds.STRATUM }.ok)
    }

    @Test fun parseReply() {
        assertNull(parseStratumReply("not json"))
        assertNull(parseStratumReply("""{"id":null,"method":"x"}"""))
        assertNotNull(parseStratumReply("""{"id":1,"result":[],"error":null}"""))
    }
}
