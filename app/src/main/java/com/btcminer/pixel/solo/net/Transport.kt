package com.btcminer.pixel.solo.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL

/** Minimal HTTP GET abstraction (injectable for tests). Returns the body, or null on any failure. */
fun interface HttpFetcher {
    suspend fun get(url: String): String?
}

object DefaultHttpFetcher : HttpFetcher {
    private const val MAX_BODY = 1024 * 1024 // /block/{hash}/txids ronda los 270 KB; el resto es pequeno

    override suspend fun get(url: String): String? = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 8_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", "btcminer/0.1")
            }
            if (conn.responseCode != 200) return@withContext null
            conn.inputStream.use { ins ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (out.size() <= MAX_BODY) {
                    val r = ins.read(buf)
                    if (r < 0) break
                    out.write(buf, 0, r)
                }
                if (out.size() > MAX_BODY) null else String(out.toByteArray(), Charsets.UTF_8)
            }
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}

/** A message-level connection to one peer. */
interface PeerChannel {
    val remote: String
    /** Sends one message; throws [IOException] on failure. */
    suspend fun send(msg: WireMessage)
    /** Next message, or null if nothing arrived within [timeoutMs]; throws [IOException] when closed/broken. */
    suspend fun receive(timeoutMs: Long): WireMessage?
    fun close()
}

fun interface PeerConnector {
    suspend fun connect(host: String, port: Int): PeerChannel
}

fun interface DnsResolver {
    suspend fun resolve(host: String): List<String>
}

object DefaultDnsResolver : DnsResolver {
    override suspend fun resolve(host: String): List<String> = withContext(Dispatchers.IO) {
        try {
            InetAddress.getAllByName(host).mapNotNull { it.hostAddress }
        } catch (e: Exception) {
            emptyList()
        }
    }
}

object TcpPeerConnector : PeerConnector {
    override suspend fun connect(host: String, port: Int): PeerChannel = withContext(Dispatchers.IO) {
        val s = Socket()
        try {
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(host, port), 8_000)
        } catch (e: Exception) {
            runCatching { s.close() }
            throw if (e is IOException) e else IOException(e)
        }
        TcpPeerChannel(s, host)
    }
}

private class TcpPeerChannel(private val socket: Socket, override val remote: String) : PeerChannel {
    private val input = BufferedInputStream(socket.getInputStream(), 16 * 1024)
    private val output = BufferedOutputStream(socket.getOutputStream(), 16 * 1024)

    override suspend fun send(msg: WireMessage) = withContext(Dispatchers.IO) {
        output.write(Wire.encode(msg.command, msg.payload))
        output.flush()
    }

    override suspend fun receive(timeoutMs: Long): WireMessage? = withContext(Dispatchers.IO) {
        socket.soTimeout = timeoutMs.coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
        val first = try {
            input.read()
        } catch (e: SocketTimeoutException) {
            return@withContext null
        }
        if (first < 0) throw java.io.EOFException("conexion cerrada")
        socket.soTimeout = 60_000 // rest of the message must arrive promptly
        Wire.read(input, first)
    }

    override fun close() {
        runCatching { socket.close() }
    }
}
