package com.btcminer.pixel.solo.net

import com.btcminer.pixel.solo.BlockBuilder
import com.btcminer.pixel.solo.tx.Tx
import com.btcminer.pixel.solo.tx.TxPool
import com.btcminer.pixel.solo.tx.TxSelector
import com.btcminer.pixel.util.hexToBytes
import com.btcminer.pixel.util.toHex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.math.BigInteger
import kotlin.random.Random

/** Verified chain tip. [hashHex] in display order (zeros first). [nextNbits] = expected nbits of height+1, 0 if unknown. */
data class ChainTip(
    val height: Long,
    val hashHex: String,
    val version: Int,
    val timeSec: Long,
    val nbits: Long,
    val medianTimePast: Long,
    val nextNbits: Long,
)

/** [lastTipAgeSec] = seconds since the tip block's own timestamp (null if no tip yet). */
data class SoloNetStatus(
    val peersConnected: Int,
    val peersTarget: Int,
    val tipHeight: Long?,
    val agreement: String,
    val headersValidated: Long,
    val httpSourcesAgree: Int,
    val httpSourcesTotal: Int,
    val lastTipAgeSec: Long?,
    /** Mediana de (hora del par en su `version` - hora local) en segundos; null con menos de 2 pares con dato. */
    val peerTimeOffsetSec: Long? = null,
    /** Pares con hora conocida en el calculo de [peerTimeOffsetSec]. */
    val peerTimeOffsetPeers: Int = 0,
)

data class SubmitReport(val peersSent: Int, val peersTotal: Int)

interface TipSource {
    val tip: StateFlow<ChainTip?>
    val status: StateFlow<SoloNetStatus>
    fun start()
    fun stop()
    suspend fun submitBlock(block: ByteArray): SubmitReport
}

val DNS_SEEDS = listOf(
    "seed.bitcoin.sipa.be",
    "dnsseed.bluematt.me",
    "dnsseed.bitcoin.dashjr-list-of-p2p-nodes.us",
    "seed.bitcoin.jonasschnelli.ch",
    "seed.btc.petertodd.net",
    "seed.bitcoin.sprovoost.nl",
    "dnsseed.emzy.de",
    "seed.bitcoin.wiz.biz",
)

private class HttpSource(val name: String, val tipHash: String, val tipHeight: String)

private val HTTP_SOURCES = listOf(
    HttpSource("mempool.space", "https://mempool.space/api/blocks/tip/hash", "https://mempool.space/api/blocks/tip/height"),
    HttpSource("blockstream.info", "https://blockstream.info/api/blocks/tip/hash", "https://blockstream.info/api/blocks/tip/height"),
    HttpSource("blockchain.info", "https://blockchain.info/q/latesthash", "https://blockchain.info/q/getblockcount"),
)

/** Sources that can map height -> hash. */
private val HEIGHT_URLS = listOf(
    "https://mempool.space/api/block-height/",
    "https://blockstream.info/api/block-height/",
)

private val HASH_RE = Regex("^[0-9a-f]{64}$")
private const val PORT = 8333
private const val ANCHOR_DEPTH = 12L
private const val MAX_GETDATA_PER_INV = 100
/** feefilter (BIP133) enviado en modo con txs: 1 sat/vB, para no recibir anuncios de txs sin interes. */
private const val FEE_FILTER_SAT_PER_KVB = 1_000L

/**
 * Real solo-mining network layer: follows the chain tip over the Bitcoin P2P network (headers only, nothing
 * stored) bootstrapped and cross-checked against several HTTP block explorers.
 *
 * Trust model: a tip hash/height must be agreed by >= 2 HTTP sources; the 11+ headers leading to it are fetched over
 * P2P and must link, satisfy their own PoW and contain that hash. Later blocks are accepted only when their nbits equal
 * the expected value and >= 2 distinct peers (or the only peer when fewer than 2) present them.
 *
 * With a [txPool] (optional "include mempool transactions" mode) peers are connected with relay=true, `inv` of
 * transactions is answered with `getdata` (witness serialization) and the received `tx` messages are parsed into the
 * pool; nothing else changes. Without it the behaviour is exactly the headers-only one.
 *
 * Extra trailing constructor parameters are for tests (timings, [powLimit]).
 */
class SoloNetwork(
    private val scope: CoroutineScope,
    private val log: (String) -> Unit = {},
    private val peerTarget: Int = 6,
    private val fetcher: HttpFetcher = DefaultHttpFetcher,
    private val connector: PeerConnector = TcpPeerConnector,
    private val dnsResolver: DnsResolver = DefaultDnsResolver,
    private val seeds: List<String> = DNS_SEEDS,
    private val httpPollMs: Long = 30_000,
    private val tickMs: Long = 2_000,
    private val powLimit: BigInteger = Pow.POW_LIMIT,
    private val txPool: TxPool? = null,
) : TipSource {

    private class Entry(val header: BlockHeader, val hash: String, val prev: String, val height: Long)

    private inner class Peer(val id: Int, val addr: String, val ch: PeerChannel) {
        private val sendMutex = Mutex()
        @Volatile var ready = false
        @Volatile var best: String? = null
        @Volatile var lastReqMs = 0L
        @Volatile var lastOrphanReqMs = 0L
        @Volatile var versionTimeSec = 0L
        @Volatile var handshakeNanos = 0L
        /** (hora del par segun su version + tiempo monotono desde el handshake) - hora local actual: detecta cambios posteriores del reloj. */
        val timeOffsetSec: Long?
            get() = if (versionTimeSec <= 0) null
            else versionTimeSec + (System.nanoTime() - handshakeNanos) / 1_000_000_000L - now() / 1000
        suspend fun send(cmd: String, payload: ByteArray = ByteArray(0)) =
            sendMutex.withLock { ch.send(WireMessage(cmd, payload)) }
    }

    private val _tip = MutableStateFlow<ChainTip?>(null)
    override val tip: StateFlow<ChainTip?> = _tip
    private val _status = MutableStateFlow(
        SoloNetStatus(0, peerTarget, null, "sin datos", 0, 0, HTTP_SOURCES.size, null)
    )
    override val status: StateFlow<SoloNetStatus> = _status

    // ---- state guarded by [lock] ----
    private val lock = Any()
    private val known = HashMap<String, Entry>()
    private val nextNbitsCache = HashMap<String, Long>()
    private val peers = LinkedHashMap<Int, Peer>()
    private val inUse = HashSet<String>()
    private var anchor: Pair<String, Long>? = null
    private var httpTip: Pair<String, Long>? = null
    private var httpAgree = 0
    private var curTipHash: String? = null
    private var headersValidated = 0L
    private var periodWait: Pair<String, CompletableDeferred<BlockHeader>>? = null
    private var lastSubmitMs = 0L
    private var nextPeerId = 0
    private var connecting = 0

    private var runScope: CoroutineScope? = null
    private val kick = Channel<Unit>(Channel.CONFLATED)
    private val pool = ArrayDeque<String>()
    private var lastResolveMs = 0L
    private var failStreak = 0

    private fun now() = System.currentTimeMillis()

    @Synchronized
    override fun start() {
        if (runScope != null) return
        val rs = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
        runScope = rs
        log("Solo: red iniciada")
        rs.launch { peerManagerLoop() }
        rs.launch { httpLoop() }
        rs.launch { evaluateLoop() }
        rs.launch { statusLoop() }
    }

    @Synchronized
    override fun stop() {
        val rs = runScope ?: return
        runScope = null
        rs.coroutineContext[Job]?.cancel()
        val ps = synchronized(lock) { peers.values.toList() }
        ps.forEach { it.ch.close() }
        synchronized(lock) { peers.clear(); inUse.clear(); connecting = 0 }
        publishStatus()
        log("Solo: red detenida")
    }

    // ------------------------------------------------------------------ peers

    private suspend fun peerManagerLoop() {
        while (true) {
            val need = synchronized(lock) { peerTarget - peers.size - connecting }
            var launched = 0
            while (launched < need) {
                val addr = nextAddress() ?: break
                synchronized(lock) { connecting++; inUse.add(addr) }
                runScope?.launch { runPeer(addr) }
                launched++
            }
            val wait = tickMs * (1 + failStreak.coerceAtMost(14))
            delay(wait.coerceAtMost(30_000).coerceAtLeast(tickMs))
        }
    }

    private suspend fun nextAddress(): String? {
        synchronized(lock) { pickFromPool()?.let { return it } }
        if (now() - lastResolveMs < 20_000 && lastResolveMs != 0L) return null
        lastResolveMs = now()
        val order = seeds.shuffled()
        for (seed in order.take(3)) {
            val addrs = try { dnsResolver.resolve(seed) } catch (e: CancellationException) { throw e } catch (e: Exception) { emptyList() }
            synchronized(lock) { pool.addAll(addrs.shuffled().take(30)) }
            if (addrs.isNotEmpty()) log("Solo: DNS $seed -> ${addrs.size} direcciones")
            if (synchronized(lock) { pool.size } >= 20) break
        }
        return synchronized(lock) { pickFromPool() }
    }

    private fun pickFromPool(): String? {
        while (pool.isNotEmpty()) {
            val a = pool.removeFirst()
            if (a !in inUse) return a
        }
        return null
    }

    private suspend fun runPeer(addr: String) {
        var peer: Peer? = null
        var wasConnecting = true
        var registered = false
        try {
            val ch = try {
                withTimeout(12_000) { connector.connect(addr, PORT) }
            } catch (e: CancellationException) {
                if (!currentActive()) throw e
                throw IOException("timeout de conexion")
            }
            val p = Peer(synchronized(lock) { nextPeerId++ }, addr, ch)
            peer = p
            try {
                handshake(p)
                synchronized(lock) { connecting--; wasConnecting = false; peers[p.id] = p; registered = true }
                failStreak = 0
                p.ready = true
                log("Solo: par conectado $addr (${synchronized(lock) { peers.size }}/$peerTarget)")
                publishStatus()
                peerLoop(p)
            } finally {
                p.ready = false
                ch.close()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failStreak++
            if (registered) {
                log("Solo: par caido $addr (${e.message ?: e.javaClass.simpleName})")
            }
        } finally {
            synchronized(lock) {
                if (wasConnecting) connecting--
                peer?.let { peers.remove(it.id) }
                inUse.remove(addr)
                if (peer != null && now() - lastSubmitMs < 30_000 && lastSubmitMs != 0L) {
                    log("Solo: par $addr desconectado tras enviar bloque")
                }
            }
            publishStatus()
            kick.trySend(Unit)
        }
    }

    private fun currentActive() = runScope?.coroutineContext?.get(Job)?.isActive == true

    private suspend fun handshake(p: Peer) {
        val startHeight = synchronized(lock) { (known.values.maxOfOrNull { it.height } ?: httpTip?.second ?: 0L) }
        p.send("version", Wire.versionPayload(startHeight.toInt(), Random.nextLong(), now() / 1000, relay = txPool != null))
        var gotVersion = false
        var gotVerack = false
        val deadline = now() + 15_000
        while (!(gotVersion && gotVerack)) {
            if (now() > deadline) throw IOException("timeout de handshake")
            val m = p.ch.receive(3_000) ?: continue
            when (m.command) {
                "version" -> {
                    val v = Wire.parseVersion(m.payload)
                    if (v.protocol < 70012) throw IOException("protocolo antiguo ${v.protocol}")
                    gotVersion = true
                    if (v.timeSec > 0) { p.handshakeNanos = System.nanoTime(); p.versionTimeSec = v.timeSec }
                    p.send("verack")
                }
                "verack" -> gotVerack = true
                "ping" -> if (m.payload.size == 8) p.send("pong", m.payload)
                else -> {}
            }
        }
        p.send("sendheaders")
        if (txPool != null) p.send("feefilter", Wire.feeFilterPayload(FEE_FILTER_SAT_PER_KVB))
    }

    private suspend fun peerLoop(p: Peer) {
        var lastRecv = now()
        var lastPing = now()
        requestHeaders(p, false)
        while (true) {
            val m = p.ch.receive(15_000)
            val t = now()
            if (m == null) {
                if (t - lastRecv > 180_000) throw IOException("sin actividad")
            } else {
                lastRecv = t
                when (m.command) {
                    "ping" -> if (m.payload.size == 8) p.send("pong", m.payload)
                    "headers" -> onHeaders(p, Wire.parseHeaders(m.payload))
                    "inv" -> onInv(p, Wire.parseInv(m.payload))
                    "tx" -> onTx(m.payload)
                    "reject" -> log("Solo: par ${p.addr} envio reject")
                    else -> {}
                }
            }
            if (t - lastPing > 60_000) { p.send("ping", Random.nextBytes(8)); lastPing = t }
            if (t - p.lastReqMs > 120_000) requestHeaders(p, false)
        }
    }

    // ------------------------------------------------------------------ headers

    private fun locator(forceAnchor: Boolean): List<ByteArray> {
        synchronized(lock) {
            val out = ArrayList<String>()
            val a = anchor
            if (forceAnchor && a != null) {
                out.add(a.first)
            } else {
                val top = curTipHash?.let { known[it] } ?: known.values.maxByOrNull { it.height }
                if (top != null) {
                    var h: String? = top.prev
                    while (h != null && out.size < 12) {
                        out.add(h)
                        h = known[h]?.prev
                    }
                } else if (a != null) {
                    out.add(a.first)
                }
            }
            return out.map { it.hexToBytes().reversedArray() }
        }
    }

    private suspend fun requestHeaders(p: Peer, forceAnchor: Boolean) {
        val loc = locator(forceAnchor)
        if (loc.isEmpty()) return
        p.lastReqMs = now()
        p.send("getheaders", Wire.getHeadersPayload(loc))
    }

    private suspend fun onInv(p: Peer, items: List<InvItem>) {
        val pool = txPool
        if (pool != null) {
            val want = ArrayList<InvItem>()
            for (i in items) {
                if ((i.type and 0x3FFFFFFFL) != Wire.MSG_TX) continue
                if (want.size < MAX_GETDATA_PER_INV && pool.noteAnnounce(i.hashRaw.reversedArray().toHex(), p.id)) {
                    want.add(InvItem(Wire.MSG_WITNESS_TX, i.hashRaw))
                }
            }
            if (want.isNotEmpty()) p.send("getdata", Wire.invPayload(want))
        }
        var unknown = false
        synchronized(lock) {
            for (i in items) {
                if ((i.type and 0x3FFFFFFFL) != 2L) continue
                if (!known.containsKey(i.hashRaw.reversedArray().toHex())) unknown = true
            }
        }
        if (unknown && now() - p.lastReqMs > 2_000) requestHeaders(p, false)
    }

    private fun onTx(payload: ByteArray) {
        val pool = txPool ?: return
        if (payload.isEmpty()) return
        val tx = Tx.parseOrNull(payload) ?: return
        if (tx.weight > TxSelector.MAX_TX_WEIGHT || !pool.wasRequested(tx.txidHex)) return
        pool.add(tx)
    }

    private suspend fun onHeaders(p: Peer, hs: List<BlockHeader>) {
        if (hs.isEmpty()) return
        var orphan = false
        synchronized(lock) {
            val w = periodWait
            if (w != null && hs[0].hashHex == w.first && hs[0].hasValidPow(powLimit)) {
                w.second.complete(hs[0])
                return
            }
            val firstPrev = hs[0].prevHashHex
            val parent = known[firstPrev]
            val a = anchor
            val bootstrap = parent == null && a != null && a.first == firstPrev
            if (parent == null && !bootstrap) {
                orphan = true
                return@synchronized
            }
            var prevHash = firstPrev
            var prevEntry: Entry? = parent
            var prevHeight = parent?.height ?: a!!.second
            val staged = ArrayList<Entry>()
            for (h in hs) {
                if (h.prevHashHex != prevHash) { log("Solo: ${p.addr} cabeceras no enlazan"); return }
                if (!h.hasValidPow(powLimit)) { log("Solo: ${p.addr} cabecera con PoW invalido"); return }
                if (!bootstrap && prevEntry != null) {
                    val expected = expectedNbits(prevEntry)
                    if (expected == null) break // retarget boundary not yet known: stall until HTTP re-sync
                    if (expected != h.nbits) { log("Solo: ${p.addr} nbits inesperado en ${prevHeight + 1}"); return }
                }
                val e = Entry(h, h.hashHex, prevHash, prevHeight + 1)
                staged.add(e)
                prevHash = e.hash; prevEntry = e; prevHeight = e.height
            }
            if (staged.isEmpty()) return
            if (bootstrap) {
                val ht = httpTip
                val ok = ht != null && staged.any { it.hash == ht.first && it.height == ht.second }
                if (!ok) { log("Solo: ${p.addr} no alcanza el tip HTTP acordado"); return }
            }
            var added = 0
            for (e in staged) if (known.putIfAbsent(e.hash, e) == null) added++
            headersValidated += added
            p.best = staged.last().hash
            if (added > 0) log("Solo: $added cabeceras validadas (hasta ${staged.last().height})")
            trimKnown()
        }
        if (orphan && now() - p.lastOrphanReqMs > 5_000) {
            p.lastOrphanReqMs = now()
            requestHeaders(p, false)
        }
        kick.trySend(Unit)
    }

    /** Expected nbits of the block after [e]; null if it is a retarget boundary whose value we don't have. */
    private fun expectedNbits(e: Entry): Long? =
        if ((e.height + 1) % Pow.RETARGET_INTERVAL != 0L) e.header.nbits else nextNbitsCache[e.hash]

    private fun trimKnown() {
        if (known.size <= 300) return
        val maxH = known.values.maxOf { it.height }
        known.values.removeAll { it.height < maxH - 150 }
    }

    // ------------------------------------------------------------------ HTTP

    private fun isHash(s: String?) = s != null && HASH_RE.matches(s)

    private suspend fun fetchHttpTip(): Triple<String, Long, Int>? {
        val results = coroutineScope {
            HTTP_SOURCES.map { src ->
                async {
                    val h = fetcher.get(src.tipHash)?.trim()?.lowercase()
                    val n = fetcher.get(src.tipHeight)?.trim()?.toLongOrNull()
                    if (isHash(h) && n != null) Triple(src.name, h!!, n) else null
                }
            }.awaitAll()
        }
        val ok = results.filterNotNull()
        val failed = HTTP_SOURCES.map { it.name } - ok.map { it.first }.toSet()
        if (failed.isNotEmpty()) log("Solo: APIs sin respuesta: ${failed.joinToString()}")
        val groups = ok.groupBy { it.second to it.third }
        val best = groups.maxByOrNull { it.value.size }
        val agree = best?.value?.size ?: 0
        synchronized(lock) { httpAgree = agree }
        if (groups.size > 1) log("Solo: APIs discrepan: " + groups.entries.joinToString(" | ") { "${it.key.second}:${it.key.first.take(12)} x${it.value.size}" })
        if (best == null || agree < 2) return null
        return Triple(best.key.first, best.key.second, agree)
    }

    /** Hash at [height] from the height-capable sources. With [requireTwo], two sources must agree. */
    private suspend fun httpHashAt(height: Long, requireTwo: Boolean): String? {
        val res = coroutineScope {
            HEIGHT_URLS.map { u -> async { fetcher.get(u + height)?.trim()?.lowercase()?.takeIf { isHash(it) } } }.awaitAll()
        }.filterNotNull()
        if (res.isEmpty()) return null
        if (!requireTwo) return res.first()
        val top = res.groupBy { it }.maxByOrNull { it.value.size }!!
        if (top.value.size < 2) { log("Solo: APIs discrepan en altura $height"); return null }
        return top.key
    }

    private suspend fun httpLoop() {
        var stall = 0
        var retryFast = true
        while (true) {
            val agreed = fetchHttpTip()
            if (agreed != null) {
                retryFast = false
                val (hash, height, _) = agreed
                val prevTip = synchronized(lock) { httpTip }
                synchronized(lock) { httpTip = hash to height }
                if (prevTip?.first != hash) log("Solo: tip HTTP acordado $height ${hash.take(16)}...")
                val inKnown = synchronized(lock) { known.containsKey(hash) }
                if (!inKnown) {
                    stall++
                    val empty = synchronized(lock) { known.isEmpty() }
                    if (empty || stall >= 2) bootstrapFromAnchor(height) else requestAll(false)
                    if (stall >= 2) stall = 0
                } else {
                    stall = 0
                }
                kick.trySend(Unit)
            }
            publishStatus()
            delay(if (retryFast) minOf(5_000, httpPollMs) else httpPollMs)
        }
    }

    private suspend fun bootstrapFromAnchor(tipHeight: Long) {
        val ah = tipHeight - ANCHOR_DEPTH
        val hash = httpHashAt(ah, false) ?: return
        synchronized(lock) { anchor = hash to ah }
        requestAll(true)
    }

    private suspend fun requestAll(forceAnchor: Boolean) {
        val ps = synchronized(lock) { peers.values.filter { it.ready } }
        for (p in ps) {
            try { requestHeaders(p, forceAnchor) } catch (e: IOException) { /* peer loop will drop it */ }
        }
    }

    // ------------------------------------------------------------------ consensus

    private suspend fun evaluateLoop() {
        while (true) {
            // wake on kick, or periodically
            withTimeoutOrNull(5_000) { kick.receive() }
            try {
                evaluate()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("Solo: error evaluando tip: ${e.message}")
            }
        }
    }

    private class Candidate(val entry: Entry, val support: Int)

    private fun chooseCandidate(): Candidate? {
        val ready = peers.values.filter { it.ready }
        if (ready.isEmpty()) return null
        val quorum = if (ready.size >= 2) 2 else 1
        val support = HashMap<String, Int>()
        for (p in ready) {
            var h = p.best
            var steps = 0
            while (h != null && steps < 64) {
                val e = known[h] ?: break
                support[h] = (support[h] ?: 0) + 1
                h = e.prev
                steps++
            }
        }
        val cand = support.entries.filter { it.value >= quorum }
            .mapNotNull { (h, s) -> known[h]?.let { Candidate(it, s) } }
            .maxWithOrNull(compareBy<Candidate> { it.entry.height }.thenBy { it.support }) ?: return null
        val ht = httpTip
        if (ht != null && cand.entry.height < ht.second) return null // peers lag behind HTTP: wait
        val cur = curTipHash?.let { known[it] }
        if (cur != null) {
            if (cand.entry.hash == cur.hash) return null
            if (cand.entry.height < cur.height) return null
            if (cand.entry.height == cur.height && cand.support <= (support[cur.hash] ?: 0)) return null
        }
        return cand
    }

    private suspend fun evaluate() {
        val cand = synchronized(lock) { chooseCandidate() } ?: run { publishStatus(); return }
        val e = cand.entry
        // 11 headers ending at the candidate for median time past
        val times = ArrayList<Long>(11)
        synchronized(lock) {
            var cur: Entry? = e
            while (cur != null && times.size < 11) {
                times.add(cur.header.timeSec)
                cur = known[cur.prev]
            }
        }
        if (times.size < 11) { log("Solo: faltan cabeceras para MTP en ${e.height}"); return }
        times.sort()
        val mtp = times[5]
        val next = if ((e.height + 1) % Pow.RETARGET_INTERVAL != 0L) e.header.nbits else computeRetarget(e)
        val tip = ChainTip(e.height, e.hash, e.header.version, e.header.timeSec, e.header.nbits, mtp, next)
        val stillValid = synchronized(lock) {
            if (next != 0L) nextNbitsCache[e.hash] = next
            val ok = chooseCandidate()?.entry?.hash == e.hash || curTipHash == null
            if (ok) curTipHash = e.hash
            ok
        }
        if (!stillValid) return
        _tip.value = tip
        log("Solo: tip acordado altura ${tip.height} (${cand.support} pares)")
        publishStatus()
        // peers that missed the boundary block while nextNbits was unknown
        requestAll(false)
    }

    private suspend fun computeRetarget(tip: Entry): Long {
        val firstH = tip.height - (Pow.RETARGET_INTERVAL - 1)
        val firstHash = httpHashAt(firstH, true) ?: return 0
        val locHash = httpHashAt(firstH - 1, false) ?: return 0
        val d = CompletableDeferred<BlockHeader>()
        synchronized(lock) { periodWait = firstHash to d }
        try {
            val ps = synchronized(lock) { peers.values.filter { it.ready }.shuffled().take(2) }
            for (p in ps) {
                try { p.send("getheaders", Wire.getHeadersPayload(listOf(locHash.hexToBytes().reversedArray()))) } catch (e: IOException) { }
            }
            val first = withTimeoutOrNull(15_000) { d.await() } ?: run { log("Solo: sin cabecera de inicio de periodo"); return 0 }
            if (first.prevHashHex != locHash) { log("Solo: cabecera de periodo no enlaza"); return 0 }
            val bits = Pow.retarget(tip.header.nbits, first.timeSec, tip.header.timeSec, powLimit)
            log("Solo: retarget calculado %08x".format(bits))
            return bits
        } finally {
            synchronized(lock) { periodWait = null }
        }
    }

    // ------------------------------------------------------------------ status / submit

    private suspend fun statusLoop() {
        while (true) {
            publishStatus()
            delay(1_000)
        }
    }

    private fun publishStatus() {
        val t = _tip.value
        val s = synchronized(lock) {
            val ready = peers.values.filter { it.ready }
            val agreeing = if (t == null) 0 else ready.count { p ->
                var h = p.best; var n = 0; var ok = false
                while (h != null && n < 64) { if (h == t.hashHex) { ok = true; break }; h = known[h]?.prev; n++ }
                // only peers whose best IS the tip or a descendant of it count
                ok
            }
            val agreement = if (t == null) "${ready.size} pares · ${httpAgree}/${HTTP_SOURCES.size} APIs · sin tip"
            else "$agreeing/${ready.size} pares coinciden · $httpAgree/${HTTP_SOURCES.size} APIs"
            SoloNetStatus(
                peersConnected = ready.size,
                peersTarget = peerTarget,
                tipHeight = t?.height,
                agreement = agreement,
                headersValidated = headersValidated,
                httpSourcesAgree = httpAgree,
                httpSourcesTotal = HTTP_SOURCES.size,
                lastTipAgeSec = t?.let { ((now() / 1000) - it.timeSec).coerceAtLeast(0) },
                peerTimeOffsetSec = BlockBuilder.medianOffset(ready.mapNotNull { it.timeOffsetSec }, minCount = 2),
                peerTimeOffsetPeers = ready.count { it.timeOffsetSec != null },
            )
        }
        _status.value = s
    }

    override suspend fun submitBlock(block: ByteArray): SubmitReport {
        require(block.size in 81..Wire.MAX_PAYLOAD) { "bloque con tamano invalido" }
        val ps = synchronized(lock) { lastSubmitMs = now(); peers.values.filter { it.ready } }
        val sent = coroutineScope {
            ps.map { p ->
                async {
                    try {
                        withTimeoutOrNull(30_000) { p.send("block", block); true } ?: false
                    } catch (e: IOException) {
                        false
                    }
                }
            }.awaitAll()
        }.count { it }
        log("Solo: bloque enviado a $sent/${ps.size} pares")
        return SubmitReport(sent, ps.size)
    }
}
