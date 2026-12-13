package com.btcminer.pixel.stratum

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Line-oriented transport used by [StratumClient]. One instance is used for one connection attempt.
 * Implementations must make [close] idempotent, thread-safe, and cause a blocked [readLine] to fail or return null.
 */
interface StratumTransport {
    /** Opens the connection. Throws [java.io.IOException] on failure. */
    suspend fun connect()

    /** Next newline-delimited message without the terminator, or null at end of stream. Throws on I/O error/timeout. */
    suspend fun readLine(): String?

    /** Sends [line] followed by a newline. */
    suspend fun writeLine(line: String)

    fun close()
}

/** Creates a transport for a given connection target. */
fun interface StratumTransportFactory {
    fun create(config: StratumConfig): StratumTransport
}

/** Default factory: real TCP/TLS sockets. */
val SocketTransportFactory = StratumTransportFactory { c -> SocketTransport(c.host, c.port, c.tls) }

/**
 * TCP or TLS socket transport. TLS uses the platform default [SSLSocketFactory] (certificate chain validation)
 * and also enables HTTPS-style hostname verification. A read that stays silent for [readTimeoutMs] fails with
 * a timeout (pools notify far more often), and TCP keep-alive is enabled.
 */
class SocketTransport(
    private val host: String,
    private val port: Int,
    private val tls: Boolean,
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 180_000,
) : StratumTransport {
    @Volatile private var socket: Socket? = null
    private var reader: BufferedReader? = null
    private var out: OutputStream? = null
    private val writeLock = Any()

    override suspend fun connect(): Unit = withContext(Dispatchers.IO) {
        val plain = Socket()
        socket = plain
        plain.connect(InetSocketAddress(host, port), connectTimeoutMs)
        plain.soTimeout = readTimeoutMs
        plain.keepAlive = true
        plain.tcpNoDelay = true
        val s: Socket = if (tls) {
            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(plain, host, port, true) as SSLSocket
            val params = ssl.sslParameters
            params.endpointIdentificationAlgorithm = "HTTPS"
            ssl.sslParameters = params
            socket = ssl
            ssl.startHandshake()
            ssl
        } else {
            plain
        }
        reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
        out = s.getOutputStream()
    }

    override suspend fun readLine(): String? {
        val r = reader ?: throw java.io.IOException("Not connected")
        return withContext(Dispatchers.IO) { r.readLine() }
    }

    override suspend fun writeLine(line: String) {
        val o = out ?: throw java.io.IOException("Not connected")
        withContext(Dispatchers.IO) {
            synchronized(writeLock) {
                o.write((line + "\n").toByteArray(Charsets.UTF_8))
                o.flush()
            }
        }
    }

    override fun close() {
        try {
            socket?.close()
        } catch (_: Exception) {
        }
    }
}
