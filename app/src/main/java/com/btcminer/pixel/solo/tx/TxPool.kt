package com.btcminer.pixel.solo.tx

/** Resultado de la verificacion de una tx contra las APIs HTTP, valido para el tip [tipHash]. */
class TxVerified(
    val tipHash: String,
    val feeClaimSats: Long,
    val parentsConfirmed: Boolean,
    /** Padres (txid de visualizacion) comprobados como CONFIRMADOS para [tipHash]; el resto de padres debe ir antes en el bloque. */
    val confirmedParents: Set<String> = emptySet(),
)

/** Entrada del pool. Los campos de verificacion los toca solo [TxManager]. */
class PoolEntry(val tx: Tx, val firstSeenMs: Long) {
    @Volatile var verified: TxVerified? = null
    @Volatile var failures = 0
    @Volatile var retryAfterMs = 0L
}

/**
 * Pool en memoria de transacciones recibidas por P2P, acotado en numero y bytes (FIFO: se descarta lo mas antiguo).
 * Deduplica por txid, recuerda que pares anunciaron cada tx (solo cuentan las anunciadas por >= [MIN_ANNOUNCERS] pares
 * distintos) y que txids ya se pidieron o descartaron para no volver a pedirlos. Seguro entre hilos.
 */
class TxPool(
    private val maxTxs: Int = MAX_POOL_TXS,
    private val maxBytes: Long = MAX_POOL_BYTES,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private val entries = LinkedHashMap<String, PoolEntry>() // orden de insercion = antiguedad
    /** Pares que anunciaron una tx; [settled] = ya no esta pendiente (la tenemos, se descarto o se evicto). */
    private class Ann(var settled: Boolean) { val peers = HashSet<Int>() }
    private val announcers = object : LinkedHashMap<String, Ann>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Ann>?): Boolean {
            if (size <= MAX_TRACKED) return false
            eldest?.value?.let { settle(it) }
            return true
        }
    }
    private val peerOutstanding = HashMap<Int, Int>() // anuncios aun pendientes (sin tx recibida) por par
    private val dropped = object : LinkedHashMap<String, Boolean>() { // txids descartados/evictados: no volver a pedirlos
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > MAX_TRACKED
    }
    private class Req(val at: Long, val peer: Int)
    private val requested = HashMap<String, Req>() // txid -> peticion getdata (momento y par que la provoco)
    private val peerRequests = HashMap<Int, Int>() // peticiones en curso por par
    private var lastSweepMs = 0L
    private var bytes = 0L

    /** Marca el anuncio como resuelto y libera el cupo de anuncios pendientes de sus pares. */
    private fun settle(a: Ann) {
        if (a.settled) return
        a.settled = true
        for (p in a.peers) dec(peerOutstanding, p)
    }

    private fun dec(m: HashMap<Int, Int>, k: Int) {
        val v = (m[k] ?: return) - 1
        if (v <= 0) m.remove(k) else m[k] = v
    }

    private fun dropRequest(txidHex: String) {
        requested.remove(txidHex)?.let { dec(peerRequests, it.peer) }
    }

    private fun sweepExpired(now: Long) {
        val it = requested.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (now - e.value.at >= REQUEST_TTL_MS) { dec(peerRequests, e.value.peer); it.remove() }
        }
        lastSweepMs = now
    }

    val size: Int get() = synchronized(lock) { entries.size }
    val totalBytes: Long get() = synchronized(lock) { bytes }

    /**
     * Registra que el par [peerId] anuncia [txidHex] (orden de visualizacion). Devuelve true si hay que pedir la tx
     * (no la tenemos, no se pidio hace poco, no se descarto antes y no hay demasiadas peticiones pendientes).
     */
    fun noteAnnounce(txidHex: String, peerId: Int): Boolean = synchronized(lock) {
        var ann = announcers[txidHex]
        if (ann == null) ann = Ann(entries.containsKey(txidHex) || dropped.containsKey(txidHex))
        if (peerId !in ann.peers) {
            if (!ann.settled) {
                // un par no puede ocupar mas de MAX_ANNOUNCES_PER_PEER anuncios sin resolver: el exceso se ignora
                if ((peerOutstanding[peerId] ?: 0) >= MAX_ANNOUNCES_PER_PEER) return false
                peerOutstanding[peerId] = (peerOutstanding[peerId] ?: 0) + 1
            }
            ann.peers.add(peerId)
        }
        if (announcers[txidHex] == null) announcers[txidHex] = ann
        if (entries.containsKey(txidHex) || dropped.containsKey(txidHex)) return false
        val now = clockMs()
        val at = requested[txidHex]
        if (at != null && now - at.at < REQUEST_TTL_MS) return false
        if (at != null) dropRequest(txidHex) // caducada: se vuelve a pedir
        if (requested.size >= MAX_PENDING || (peerRequests[peerId] ?: 0) >= MAX_REQUESTS_PER_PEER) {
            if (now - lastSweepMs >= SWEEP_INTERVAL_MS) sweepExpired(now)
            if (requested.size >= MAX_PENDING || (peerRequests[peerId] ?: 0) >= MAX_REQUESTS_PER_PEER) return false
        }
        requested[txidHex] = Req(now, peerId)
        peerRequests[peerId] = (peerRequests[peerId] ?: 0) + 1
        true
    }

    /** true si [txidHex] fue pedida y aun no recibida: solo se aceptan txs pedidas. */
    fun wasRequested(txidHex: String): Boolean = synchronized(lock) { requested.containsKey(txidHex) }

    /** Anade [tx]; false si ya estaba. Descarta las mas antiguas si se supera el limite. */
    fun add(tx: Tx): Boolean = synchronized(lock) {
        dropRequest(tx.txidHex)
        announcers[tx.txidHex]?.let { settle(it) }
        if (entries.containsKey(tx.txidHex)) return false
        entries[tx.txidHex] = PoolEntry(tx, clockMs())
        bytes += tx.full.size
        val it = entries.entries.iterator()
        while ((entries.size > maxTxs || bytes > maxBytes) && it.hasNext()) {
            val e = it.next()
            bytes -= e.value.tx.full.size
            dropped[e.key] = true
            it.remove()
        }
        true
    }

    /**
     * Elimina [txidHexes] (confirmadas, rechazadas...) y recuerda no volver a pedirlas salvo con [blacklist] = false
     * (witness manipulado: el txid puede ser honesto y hay que poder pedir la version buena). Devuelve cuantas estaban.
     */
    fun remove(txidHexes: Collection<String>, blacklist: Boolean = true): Int = synchronized(lock) {
        var n = 0
        for (id in txidHexes) {
            if (blacklist) dropped[id] = true
            announcers[id]?.let { settle(it) }
            val e = entries.remove(id) ?: continue
            bytes -= e.tx.full.size
            n++
        }
        n
    }

    fun get(txidHex: String): PoolEntry? = synchronized(lock) { entries[txidHex] }
    fun contains(txidHex: String): Boolean = synchronized(lock) { entries.containsKey(txidHex) }
    fun announcerCount(txidHex: String): Int = synchronized(lock) { announcers[txidHex]?.peers?.size ?: 0 }
    fun snapshot(): List<PoolEntry> = synchronized(lock) { entries.values.toList() }

    /** Identificadores de todas las txs del pool. */
    fun ids(): Set<String> = synchronized(lock) { HashSet(entries.keys) }

    companion object {
        const val MAX_POOL_TXS = 2000
        const val MAX_POOL_BYTES = 4_000_000L
        const val MIN_ANNOUNCERS = 2
        private const val MAX_TRACKED = 12_000
        private const val MAX_PENDING = 400
        private const val REQUEST_TTL_MS = 60_000L
        private const val SWEEP_INTERVAL_MS = 1_000L
        /** Anuncios sin resolver que se toleran por par (el exceso se ignora). */
        const val MAX_ANNOUNCES_PER_PEER = 2000
        /** Peticiones getdata simultaneas que puede provocar un mismo par. */
        const val MAX_REQUESTS_PER_PEER = 50
    }
}
