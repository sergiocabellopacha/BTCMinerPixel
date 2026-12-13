package com.btcminer.pixel.diag

import com.btcminer.pixel.data.EventLog
import com.btcminer.pixel.solo.net.DefaultHttpFetcher
import com.btcminer.pixel.solo.net.DnsResolver
import com.btcminer.pixel.solo.net.HttpFetcher
import com.btcminer.pixel.solo.net.PeerConnector
import com.btcminer.pixel.solo.net.TcpPeerConnector
import com.btcminer.pixel.solo.net.Wire
import com.btcminer.pixel.stratum.SocketTransport
import com.btcminer.pixel.stratum.StratumTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.net.InetAddress
import kotlin.random.Random
import kotlin.concurrent.thread

/** Identificadores de cada comprobacion (usados para el veredicto). */
object DiagIds {
    const val DNS_POOL = "dns_pool"
    const val DNS_SEED = "dns_seed"
    const val STRATUM = "stratum"
    const val P2P = "p2p"
    const val HTTPS_MEMPOOL = "https_mempool"
    const val HTTPS_BLOCKSTREAM = "https_blockstream"
}

/** Resultado de una comprobacion. [latencyMs] es null si no aplica. */
data class DiagResult(
    val id: String,
    val title: String,
    val ok: Boolean,
    val latencyMs: Long?,
    val detail: String,
) {
    fun line(): String =
        (if (ok) "✔ " else "✘ ") + title + ": " + (if (ok) "OK" else "FALLO") +
            (latencyMs?.let { " ($it ms)" } ?: "") + (if (detail.isNotBlank()) " - $detail" else "")
}

/** Destino del sondeo del pool: solo host/puerto/TLS, nada mas sale del telefono. */
data class DiagPool(val name: String, val host: String, val port: Int, val tls: Boolean)

fun interface StratumConnector {
    /** Crea (sin conectar) un transporte Stratum con los timeouts indicados. */
    fun create(host: String, port: Int, tls: Boolean, timeoutMs: Int): StratumTransport
}

object DefaultStratumConnector : StratumConnector {
    override fun create(host: String, port: Int, tls: Boolean, timeoutMs: Int): StratumTransport =
        SocketTransport(host, port, tls, connectTimeoutMs = timeoutMs, readTimeoutMs = timeoutMs)
}

/** DNS con limite de tiempo real: el hilo bloqueado se abandona si vence el timeout. */
object DiagDnsResolver : DnsResolver {
    override suspend fun resolve(host: String): List<String> {
        val d = CompletableDeferred<List<String>>()
        thread(isDaemon = true, name = "diag-dns") {
            try {
                d.complete(InetAddress.getAllByName(host).mapNotNull { it.hostAddress })
            } catch (e: Exception) {
                d.complete(emptyList())
            }
        }
        return d.await()
    }
}

class NetworkDiagnostics(
    private val dns: DnsResolver = DiagDnsResolver,
    private val stratum: StratumConnector = DefaultStratumConnector,
    private val peers: PeerConnector = TcpPeerConnector,
    private val http: HttpFetcher = DefaultHttpFetcher,
    private val stepTimeoutMs: Long = 7_000,
    private val seedHost: String = "seed.bitcoin.sipa.be",
    private val maxPeers: Int = 3,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (ok: Boolean, text: String) -> Unit = { ok, t -> if (ok) EventLog.info(t) else EventLog.warn(t) },
) {
    /** Ejecuta todas las comprobaciones en orden; cada resultado se emite por [onResult] al terminar. */
    suspend fun run(pool: DiagPool, onResult: (DiagResult) -> Unit = {}): DiagReport {
        val results = ArrayList<DiagResult>()
        fun emit(r: DiagResult) {
            results.add(r)
            log(r.ok, "Diagnostico de red: " + r.line())
            onResult(r)
        }
        emit(checkDns(DiagIds.DNS_POOL, "DNS del pool (${pool.host})", pool.host))
        emit(checkDns(DiagIds.DNS_SEED, "DNS semilla Bitcoin ($seedHost)", seedHost))
        emit(checkStratum(pool))
        emit(checkP2p())
        emit(checkHttps(DiagIds.HTTPS_MEMPOOL, "HTTPS mempool.space", "https://mempool.space/api/blocks/tip/hash"))
        emit(checkHttps(DiagIds.HTTPS_BLOCKSTREAM, "HTTPS blockstream.info", "https://blockstream.info/api/blocks/tip/hash"))
        val report = DiagReport(results, pool)
        log(report.allOk, "Diagnostico de red: " + report.verdict())
        return report
    }

    private suspend fun <T> timed(block: suspend () -> T): Pair<Result<T>, Long> {
        val t0 = clock()
        val r = try {
            Result.success(withTimeout(stepTimeoutMs) { block() })
        } catch (e: TimeoutCancellationException) {
            Result.failure(DiagTimeout())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        return r to (clock() - t0)
    }

    private class DiagTimeout : IOException("tiempo de espera agotado")

    private fun describe(e: Throwable): String = when (e) {
        is DiagTimeout, is java.net.SocketTimeoutException -> "tiempo de espera agotado"
        is java.net.ConnectException -> "conexión rechazada o bloqueada"
        is java.net.UnknownHostException -> "host desconocido"
        else -> e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
    }

    private suspend fun checkDns(id: String, title: String, host: String): DiagResult {
        val (r, ms) = timed { dns.resolve(host) }
        val addrs = r.getOrNull()
        return when {
            r.isFailure -> DiagResult(id, title, false, ms, describe(r.exceptionOrNull()!!))
            addrs.isNullOrEmpty() -> DiagResult(id, title, false, ms, "sin respuesta DNS")
            else -> DiagResult(id, title, true, ms, "${addrs.size} dirección(es), p. ej. ${addrs.first()}")
        }
    }

    private suspend fun checkStratum(pool: DiagPool): DiagResult {
        val title = "Pool Stratum ${pool.host}:${pool.port}" + if (pool.tls) " (TLS)" else ""
        val tr = stratum.create(pool.host, pool.port, pool.tls, stepTimeoutMs.toInt())
        val (r, ms) = try {
            timed {
                tr.connect()
                tr.writeLine(SUBSCRIBE_REQUEST)
                var reply: StratumReply? = null
                var lines = 0
                while (reply == null && lines < MAX_LINES) {
                    val line = tr.readLine() ?: throw IOException("conexión cerrada por el pool")
                    lines++
                    reply = parseStratumReply(line)
                }
                reply ?: throw IOException("respuesta no válida (no es JSON-RPC)")
            }
        } finally {
            tr.close()
        }
        val reply = r.getOrNull()
        return when {
            r.isFailure -> DiagResult(DiagIds.STRATUM, title, false, ms, describe(r.exceptionOrNull()!!))
            reply!!.error != null -> DiagResult(DiagIds.STRATUM, title, true, ms, "respuesta recibida (error del pool: ${reply.error})")
            else -> DiagResult(DiagIds.STRATUM, title, true, ms, reply.info)
        }
    }

    private suspend fun checkP2p(): DiagResult {
        val title = "Bitcoin P2P puerto 8333"
        val t0 = clock()
        val (rs, _) = timed { dns.resolve(seedHost) }
        val all = rs.getOrNull().orEmpty()
        val addrs = (all.filter { !it.contains(':') } + all.filter { it.contains(':') }).distinct().take(maxPeers)
        if (addrs.isEmpty()) return DiagResult(DiagIds.P2P, title, false, clock() - t0, "no hay nodos que probar (DNS falló)")
        var answered = 0
        var bestMs: Long? = null
        val errors = ArrayList<String>()
        for (a in addrs) {
            val (r, ms) = timed { handshake(a) }
            if (r.isSuccess) {
                answered++
                if (bestMs == null || ms < bestMs) bestMs = ms
            } else {
                errors.add(describe(r.exceptionOrNull()!!))
            }
        }
        val detail = "$answered de ${addrs.size} nodos respondieron al handshake" +
            if (errors.isNotEmpty() && answered < addrs.size) " (${errors.distinct().joinToString("; ")})" else ""
        return DiagResult(DiagIds.P2P, title, answered > 0, bestMs ?: (clock() - t0), detail)
    }

    private suspend fun handshake(addr: String) {
        val ch = peers.connect(addr, 8333)
        try {
            ch.send(com.btcminer.pixel.solo.net.WireMessage("version", Wire.versionPayload(0, Random.nextLong(), clock() / 1000)))
            var gotVersion = false
            var gotVerack = false
            while (!(gotVersion && gotVerack)) {
                val m = ch.receive(stepTimeoutMs) ?: throw IOException("tiempo de espera agotado")
                when (m.command) {
                    "version" -> {
                        Wire.parseVersion(m.payload)
                        gotVersion = true
                        ch.send(com.btcminer.pixel.solo.net.WireMessage("verack", ByteArray(0)))
                    }
                    "verack" -> gotVerack = true
                    "ping" -> if (m.payload.size == 8) ch.send(com.btcminer.pixel.solo.net.WireMessage("pong", m.payload))
                    else -> {}
                }
            }
        } finally {
            ch.close()
        }
    }

    private suspend fun checkHttps(id: String, title: String, url: String): DiagResult {
        val (r, ms) = timed { http.get(url) }
        val body = r.getOrNull()?.trim()
        return when {
            r.isFailure -> DiagResult(id, title, false, ms, describe(r.exceptionOrNull()!!))
            body == null -> DiagResult(id, title, false, ms, "sin respuesta HTTP 200 (¿bloqueado o portal cautivo?)")
            !HASH_RE.matches(body) -> DiagResult(id, title, false, ms, "respuesta inesperada (¿portal cautivo?)")
            else -> DiagResult(id, title, true, ms, "tip ${body.take(12)}…")
        }
    }

    companion object {
        const val SUBSCRIBE_REQUEST = """{"id":1,"method":"mining.subscribe","params":["btcminer-diag"]}"""
        private const val MAX_LINES = 5
        private val HASH_RE = Regex("^[0-9a-fA-F]{64}$")
    }
}

data class StratumReply(val error: String?, val info: String)

private val diagJson = Json { isLenient = true }

/** Devuelve la respuesta a `id`=1 o null si la linea no es esa respuesta (p. ej. una notificacion). */
fun parseStratumReply(line: String): StratumReply? {
    val obj = try {
        diagJson.parseToJsonElement(line.trim()) as? JsonObject
    } catch (e: Exception) {
        null
    } ?: return null
    val id = (obj["id"] as? JsonPrimitive)?.content
    if (id != "1") return null
    val err = obj["error"]
    if (err != null && err !is JsonNull) return StratumReply(err.toString(), "")
    val result = obj["result"] as? JsonArray ?: return StratumReply(null, "respuesta recibida")
    val en1 = (result.getOrNull(1) as? JsonPrimitive)?.content
    val en2 = (result.getOrNull(2) as? JsonPrimitive)?.content
    val info = if (en1 != null) "suscripción aceptada, extranonce1=$en1" + (en2?.let { ", extranonce2_size=$it" } ?: "")
    else "suscripción aceptada"
    return StratumReply(null, info)
}

class DiagReport(val results: List<DiagResult>, val pool: DiagPool) {
    private fun ok(id: String) = results.firstOrNull { it.id == id }?.ok == true
    val allOk: Boolean get() = results.isNotEmpty() && results.all { it.ok }
    val poolModeOk: Boolean get() = ok(DiagIds.DNS_POOL) && ok(DiagIds.STRATUM)
    val soloModeOk: Boolean get() = ok(DiagIds.P2P) && ok(DiagIds.HTTPS_MEMPOOL) && ok(DiagIds.HTTPS_BLOCKSTREAM)

    /** Veredicto en español con pistas concretas cuando algo falla. */
    fun verdict(): String {
        val sb = StringBuilder()
        sb.append("Modo pool: ").append(if (poolModeOk) "FUNCIONARÁ" else "NO funcionará").append(". ")
        sb.append("Modo solo: ").append(if (soloModeOk) "FUNCIONARÁ" else "NO funcionará").append(".")
        val hints = ArrayList<String>()
        val internetDown = !ok(DiagIds.DNS_POOL) && !ok(DiagIds.DNS_SEED) && !ok(DiagIds.HTTPS_MEMPOOL) && !ok(DiagIds.HTTPS_BLOCKSTREAM)
        if (internetDown) {
            hints.add("No hay conexión a Internet utilizable: comprueba la red o si hay un portal cautivo (abre el navegador e inicia sesión en la WiFi).")
        } else {
            if (!ok(DiagIds.DNS_POOL) && !pool.host.isBlank()) hints.add("No se resuelve ${pool.host}: revisa el host del pool o prueba con otro DNS/VPN.")
            if (ok(DiagIds.DNS_POOL) && !ok(DiagIds.STRATUM)) {
                hints.add("La red puede estar bloqueando el puerto ${pool.port}: prueba con datos móviles en lugar de WiFi, activa la opción TLS o usa otro puerto del pool (p. ej. Public Pool 21496), o una VPN.")
            }
            if (!ok(DiagIds.P2P)) hints.add("La red puede estar bloqueando el puerto 8333 (Bitcoin P2P): prueba con datos móviles o una VPN; sin P2P el modo solo no puede seguir la cadena.")
            if (!ok(DiagIds.HTTPS_MEMPOOL) || !ok(DiagIds.HTTPS_BLOCKSTREAM)) {
                hints.add("Falla HTTPS (puerto 443) hacia los exploradores de bloques: puede haber un portal cautivo, filtrado de contenido o la hora del teléfono es incorrecta.")
            }
        }
        if (hints.isNotEmpty()) sb.append(" ").append(hints.joinToString(" "))
        return sb.toString()
    }

    fun asText(connection: String): String =
        buildString {
            appendLine("Diagnóstico de red - conexión: $connection")
            results.forEach { appendLine(it.line()) }
            append(verdict())
        }
}
