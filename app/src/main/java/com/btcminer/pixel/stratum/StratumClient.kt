package com.btcminer.pixel.stratum

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.util.concurrent.atomic.AtomicInteger

/** Reconnect delay for the given failed-attempt counter: 1s, 2s, 4s, ... capped at 60s. */
fun defaultBackoffMs(attempt: Int): Long = minOf(60_000L, 1_000L shl minOf(maxOf(attempt, 0), 6))

/**
 * Stratum v1 client (newline-delimited JSON-RPC over TCP or TLS).
 *
 * Usage: collect [events] first (it has no replay, so events published before you subscribe are lost),
 * then call [start] from a coroutine (it suspends until [stop] or cancellation). Per connection the client
 * sends `mining.subscribe`, then `mining.authorize` once subscribed, and publishes events. On any
 * disconnect it reconnects with exponential backoff (1s..60s; reset after a successful subscribe).
 * Handled: set_difficulty, notify, set_extranonce (published as [StratumEvent.Subscribed]),
 * client.reconnect (honours host/port/wait), client.get_version. Not sent: mining.extranonce.subscribe.
 *
 * @param scope scope in which the connection loop runs (cancelling it ends the client).
 * @param transportFactory creates the socket layer; override in tests with a fake.
 * @param backoffMs reconnect delay by attempt number.
 */
class StratumClient(
    private val config: StratumConfig,
    private val scope: CoroutineScope,
    private val transportFactory: StratumTransportFactory = SocketTransportFactory,
    private val backoffMs: (Int) -> Long = ::defaultBackoffMs,
) {
    private val _events = MutableSharedFlow<StratumEvent>(
        replay = 0,
        extraBufferCapacity = 1024,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Events in order of occurrence. Never suspends the client; a collector more than 1024 events behind loses the oldest. */
    val events: SharedFlow<StratumEvent> = _events.asSharedFlow()

    private val json = Json
    private val nextId = AtomicInteger(FIRST_SUBMIT_ID)
    private val lock = Any()

    @Volatile private var stopped = false
    @Volatile private var loopJob: Job? = null
    @Volatile private var transport: StratumTransport? = null
    @Volatile private var outgoing: Channel<String>? = null
    @Volatile private var redirect: StratumConfig? = null
    @Volatile private var reconnectWaitMs: Long? = null
    @Volatile private var attempt = 0

    /**
     * Runs the connection loop (in [scope]) and suspends until [stop] is called or the caller/scope is
     * cancelled. Cancelling the caller also stops the client.
     * @throws IllegalStateException if already running.
     */
    suspend fun start() {
        val job = synchronized(lock) {
            check(loopJob?.isActive != true) { "StratumClient already started" }
            stopped = false
            scope.launch(Dispatchers.IO) { runLoop() }.also { loopJob = it }
        }
        try {
            job.join()
        } catch (e: CancellationException) {
            stop()
            throw e
        }
    }

    /** Stops the client: closes the connection and ends [start]. A [StratumEvent.Disconnected] ("stopped") is published. */
    fun stop() {
        stopped = true
        loopJob?.cancel()
        transport?.close()
    }

    /**
     * Queues `mining.submit` for the configured username and returns the JSON-RPC request id.
     * The pool's answer arrives as [StratumEvent.ShareResult] with the same id; if not connected a rejected
     * ShareResult("not connected") is published immediately. [nonceHex] is 8 hex chars, see [JobBuilder.nonceToHex].
     */
    fun submit(jobId: String, extranonce2Hex: String, ntimeHex: String, nonceHex: String): Int {
        val id = nextId.getAndIncrement()
        val q = outgoing
        val line = requestLine(id, "mining.submit", config.username, jobId, extranonce2Hex, ntimeHex, nonceHex)
        if (q == null || q.trySend(line).isFailure) {
            publish(StratumEvent.ShareResult(id, false, "not connected"))
        }
        return id
    }

    private fun publish(e: StratumEvent) {
        _events.tryEmit(e)
    }

    private suspend fun runLoop() {
        attempt = 0
        while (!stopped) {
            currentCoroutineContext().ensureActive()
            val target = redirect ?: config
            redirect = null
            runSession(target)
            if (stopped) break
            val wait = reconnectWaitMs ?: backoffMs(attempt++)
            reconnectWaitMs = null
            delay(wait)
        }
    }

    /** One connection from connect to disconnect. Always publishes exactly one Disconnected. */
    private suspend fun runSession(target: StratumConfig) {
        var reason = "connection closed by server"
        val t = transportFactory.create(target)
        transport = t
        try {
            try {
                t.connect()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reason = "connect failed: ${describe(e)}"
                return
            }
            val queue = Channel<String>(Channel.UNLIMITED)
            outgoing = queue
            publish(StratumEvent.Connected)
            try {
                coroutineScope {
                    val writer = launch {
                        try {
                            for (line in queue) t.writeLine(line)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            t.close() // makes the reader fail, ending the session
                        }
                    }
                    // Closes the socket when this scope is cancelled, unblocking a blocking read.
                    val closer = launch {
                        try {
                            awaitCancellation()
                        } finally {
                            t.close()
                        }
                    }
                    try {
                        queue.trySend(requestLine(ID_SUBSCRIBE, "mining.subscribe", USER_AGENT))
                        while (true) {
                            val line = t.readLine() ?: break
                            if (line.isBlank()) continue
                            val end = try {
                                handleLine(line, queue)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                null // malformed message: ignore
                            }
                            if (end != null) {
                                reason = end
                                break
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        reason = describe(e)
                    } finally {
                        writer.cancel()
                        closer.cancel()
                    }
                }
            } finally {
                outgoing = null
                queue.close()
            }
        } catch (e: CancellationException) {
            reason = "stopped"
            throw e
        } finally {
            t.close()
            if (stopped) reason = "stopped"
            publish(StratumEvent.Disconnected(reason))
        }
    }

    private fun handleLine(line: String, queue: Channel<String>): String? {
        val obj = json.parseToJsonElement(line) as? JsonObject ?: return null
        val method = (obj["method"] as? JsonPrimitive)?.contentOrNull
        if (method != null) return handleNotification(method, obj["params"] as? JsonArray, obj["id"], queue)
        val id = (obj["id"] as? JsonPrimitive)?.intOrNull ?: return null
        return handleResponse(id, obj["result"], obj["error"], queue)
    }

    /** Returns a disconnect reason if the session must end, else null. */
    private fun handleNotification(method: String, params: JsonArray?, id: JsonElement?, queue: Channel<String>): String? {
        when (method) {
            "mining.set_difficulty" -> {
                val d = (params?.getOrNull(0) as? JsonPrimitive)?.doubleOrNull
                if (d != null && d > 0.0 && d.isFinite()) publish(StratumEvent.Difficulty(d))
            }
            "mining.notify" -> {
                val job = parseJob(params)
                if (job != null) publish(StratumEvent.Job(job))
            }
            "mining.set_extranonce" -> {
                val en1 = (params?.getOrNull(0) as? JsonPrimitive)?.contentOrNull
                val size = (params?.getOrNull(1) as? JsonPrimitive)?.intOrNull
                if (en1 != null && size != null && HEX_EVEN.matches(en1)) publish(StratumEvent.Subscribed(en1, size))
            }
            "client.reconnect" -> {
                val host = (params?.getOrNull(0) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                val port = (params?.getOrNull(1) as? JsonPrimitive)?.intOrNull
                val waitSec = (params?.getOrNull(2) as? JsonPrimitive)?.longOrNull
                if (host != null && port != null && port in 1..65535) redirect = config.copy(host = host, port = port)
                reconnectWaitMs = (waitSec ?: 1L).coerceIn(1L, 60L) * 1000L
                return "client.reconnect requested by pool"
            }
            "client.get_version" -> {
                if (id != null && id !is JsonNull) {
                    val reply = buildJsonObject {
                        put("id", id)
                        put("result", USER_AGENT)
                        put("error", JsonNull)
                    }
                    queue.trySend(reply.toString())
                }
            }
        }
        return null
    }

    private fun parseJob(p: JsonArray?): MiningJob? {
        if (p == null || p.size < 9) return null
        fun s(i: Int): String? = (p[i] as? JsonPrimitive)?.contentOrNull
        val branchArr = p[4] as? JsonArray ?: return null
        val branch = branchArr.map { (it as? JsonPrimitive)?.contentOrNull ?: return null }
        val job = MiningJob(
            jobId = s(0) ?: return null,
            prevHashHex = s(1) ?: return null,
            coinb1 = s(2) ?: return null,
            coinb2 = s(3) ?: return null,
            merkleBranch = branch,
            versionHex = s(5) ?: return null,
            nbitsHex = s(6) ?: return null,
            ntimeHex = s(7) ?: return null,
            cleanJobs = (p[8] as? JsonPrimitive)?.booleanOrNull ?: false,
        )
        val fieldsOk = job.prevHashHex.length == 64 &&
            job.versionHex.length == 8 && job.nbitsHex.length == 8 && job.ntimeHex.length == 8 &&
            (listOf(job.prevHashHex, job.coinb1, job.coinb2, job.versionHex, job.nbitsHex, job.ntimeHex) + job.merkleBranch)
                .all { HEX_EVEN.matches(it) }
        return if (fieldsOk) job else null
    }

    private fun handleResponse(id: Int, result: JsonElement?, error: JsonElement?, queue: Channel<String>): String? {
        val err = describeError(error)
        val resultTrue = (result as? JsonPrimitive)?.booleanOrNull == true
        when (id) {
            ID_SUBSCRIBE -> {
                if (err != null) return "subscribe failed: $err"
                val arr = result as? JsonArray
                val en1 = (arr?.getOrNull(1) as? JsonPrimitive)?.contentOrNull
                val size = (arr?.getOrNull(2) as? JsonPrimitive)?.intOrNull
                if (en1 == null || size == null || !HEX_EVEN.matches(en1)) return "malformed subscribe response"
                attempt = 0
                publish(StratumEvent.Subscribed(en1, size))
                queue.trySend(requestLine(ID_AUTHORIZE, "mining.authorize", config.username, config.password))
            }
            ID_AUTHORIZE -> publish(StratumEvent.Authorized(err == null && resultTrue))
            else -> {
                val accepted = err == null && resultTrue
                publish(StratumEvent.ShareResult(id, accepted, if (accepted) null else (err ?: "rejected")))
            }
        }
        return null
    }

    private fun describeError(error: JsonElement?): String? = when (error) {
        null, is JsonNull -> null
        is JsonArray -> (error.getOrNull(1) as? JsonPrimitive)?.contentOrNull ?: error.toString()
        is JsonObject -> (error["message"] as? JsonPrimitive)?.contentOrNull ?: error.toString()
        else -> error.toString()
    }

    private fun describe(e: Exception): String = e.message ?: e.javaClass.simpleName

    private fun requestLine(id: Int, method: String, vararg params: String): String =
        buildJsonObject {
            put("id", id)
            put("method", method)
            putJsonArray("params") { for (p in params) add(p) }
        }.toString()

    private companion object {
        const val ID_SUBSCRIBE = 1
        const val ID_AUTHORIZE = 2
        const val FIRST_SUBMIT_ID = 3
        const val USER_AGENT = "btcminer-pixel/1.0"
        val HEX_EVEN = Regex("^([0-9a-fA-F]{2})*$")
    }
}
