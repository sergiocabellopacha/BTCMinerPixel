package com.btcminer.pixel.solo.tx

import com.btcminer.pixel.solo.net.HttpFetcher
import kotlinx.coroutines.async
import com.btcminer.pixel.util.toHex
import kotlinx.coroutines.coroutineScope

/**
 * Verificacion de transacciones y comisiones contra dos APIs HTTP independientes (mempool.space y blockstream.info).
 *
 * Las comisiones no se pueden calcular sin los valores de las entradas (no hay UTXO), asi que se piden a las APIs y solo se
 * reclama el MINIMO de las dos si coinciden. Hacen falta las DOS APIs de acuerdo (txid, peso, comision, no confirmada) y
 * que la serializacion completa (con witness) que sirven sea byte a byte la recibida por P2P: el txid no cubre el witness,
 * asi que un par podria haber manipulado el witness manteniendo el txid.
 */
class TxVerifier(private val fetcher: HttpFetcher, private val log: (String) -> Unit = {}) {
    enum class Status {
        /** Ambas APIs conocen la tx, no esta confirmada y coinciden en peso, comision y serializacion completa. */
        OK_BOTH,
        /** Confirmada, datos incoherentes o comisiones discrepantes: descartar. */
        REJECT,
        /** Alguna API no contesto: reintentar mas tarde. */
        UNKNOWN,
    }

    /** [malleated] = REJECT porque la serializacion (witness) difiere de la de las APIs: el txid puede ser honesto, no se lista negra. */
    class Verdict(val status: Status, val feeSats: Long, val reason: String, val malleated: Boolean = false)

    /** wtxid de las txs cuya serializacion completa ya coincidio en las dos APIs. */
    private val hexOk = LinkedHashSet<String>()

    private class SrcInfo(val fee: Long, val confirmed: Boolean)

    /** null = la API no contesto; SrcInfo = datos validos; BAD = contesto pero no cuadra con la tx. */
    private object Bad

    private fun parseTx(body: String?, tx: Tx): Any? {
        if (body == null) return null
        if (!body.contains("\"txid\":\"${tx.txidHex}\"")) return Bad
        val fee = FEE_RE.find(body)?.groupValues?.get(1)?.toLongOrNull() ?: return Bad
        val w = WEIGHT_RE.find(body)?.groupValues?.get(1)?.toLongOrNull() ?: return Bad
        if (w != tx.weight) return Bad
        val confirmed = CONFIRMED_RE.find(body)?.groupValues?.get(1) ?: return Bad
        return SrcInfo(fee, confirmed == "true")
    }

    /** Comprueba [tx] contra las dos APIs. */
    suspend fun check(tx: Tx): Verdict {
        val bodies = coroutineScope {
            TX_URLS.map { u -> async { fetcher.get(u + tx.txidHex) } }.map { it.await() }
        }
        val parsed = bodies.map { parseTx(it, tx) }
        if (parsed.any { it === Bad }) return Verdict(Status.REJECT, 0, "datos de API incoherentes")
        val infos = parsed.filterIsInstance<SrcInfo>()
        if (infos.any { it.confirmed }) return Verdict(Status.REJECT, 0, "ya confirmada")
        if (infos.size < 2) return Verdict(Status.UNKNOWN, 0, if (infos.isEmpty()) "sin respuesta de las APIs" else "solo una API la conoce")
        val lo = minOf(infos[0].fee, infos[1].fee)
        val hi = maxOf(infos[0].fee, infos[1].fee)
        when {
            lo < 0 || lo > MAX_FEE_SATS -> return Verdict(Status.REJECT, 0, "comision fuera de rango")
            hi - lo > maxOf(FEE_TOLERANCE_MIN, lo / 100) -> return Verdict(Status.REJECT, 0, "comisiones discrepan ($lo vs $hi)")
        }
        // serializacion completa (con witness) servida por ambas APIs == la recibida por P2P
        val key = tx.wtxid.toHex()
        if (!synchronized(hexOk) { key in hexOk }) {
            val expected = tx.full.toHex()
            val hexes = coroutineScope {
                HEX_URLS.map { u -> async { fetcher.get(u + tx.txidHex + "/hex") } }.map { it.await() }
            }
            if (hexes.any { it == null }) return Verdict(Status.UNKNOWN, 0, "sin respuesta de las APIs (hex)")
            if (hexes.any { it!!.trim().lowercase() != expected }) {
                log("Solo: tx ${tx.txidHex.take(16)}... con serializacion distinta a la de las APIs (witness manipulado?)")
                return Verdict(Status.REJECT, 0, "serializacion distinta a la de las APIs", malleated = true)
            }
            synchronized(hexOk) { hexOk.add(key); if (hexOk.size > 5_000) hexOk.remove(hexOk.first()) }
        }
        return Verdict(Status.OK_BOTH, lo, "")
    }

    /**
     * true = el padre [txidHex] esta confirmado segun las DOS APIs, a la misma altura <= [maxHeight] (la del tip) y, si
     * [hashAt] conoce el hash de bloque de esa altura, con ese hash; false = alguna API dice que NO esta confirmado o la
     * respuesta no es coherente (altura ausente/futura/distinta, hash distinto); null = alguna API no contesto.
     */
    suspend fun parentConfirmed(txidHex: String, maxHeight: Long, hashAt: (Long) -> String? = { null }): Boolean? {
        val bodies = coroutineScope {
            TX_URLS.map { u -> async { fetcher.get("$u$txidHex/status") } }.map { it.await() }
        }
        if (bodies.any { it == null }) return null
        val vals = bodies.map { CONFIRMED_RE.find(it!!)?.groupValues?.get(1) }
        if (vals.any { it == null }) return null
        if (vals.any { it == "false" }) return false
        val heights = bodies.map { HEIGHT_RE.find(it!!)?.groupValues?.get(1)?.toLongOrNull() }
        val h = heights[0] ?: return false
        if (heights.any { it != h } || h > maxHeight) return false
        val known = hashAt(h)?.lowercase()
        if (known != null) {
            for (b in bodies) {
                val bh = BLOCK_HASH_RE.find(b!!)?.groupValues?.get(1)?.lowercase() ?: return false
                if (bh != known) return false
            }
        }
        return true
    }

    /**
     * Union de los txids del bloque [hashHex] segun las APIs; null si ALGUNA de las dos no contesta o su respuesta no es
     * una lista de txids (el evict solo es fiable con las dos).
     */
    suspend fun blockTxids(hashHex: String): Set<String>? {
        val bodies = coroutineScope {
            BLOCK_URLS.map { u -> async { fetcher.get("$u$hashHex/txids") } }.map { it.await() }
        }
        val out = HashSet<String>()
        for (b in bodies) {
            if (b == null) return null
            val t = b.trim()
            if (!t.startsWith("[") || !t.endsWith("]")) return null
            val ids = HEX64_RE.findAll(t).map { it.value }.toList()
            if (ids.isEmpty()) return null // todo bloque tiene al menos la coinbase
            out.addAll(ids)
        }
        return out
    }

    /** true si las DOS APIs dan [hashHex] como punta de la cadena (si no, estan por detras/delante o no contestan). */
    suspend fun tipMatches(hashHex: String): Boolean {
        val bodies = coroutineScope {
            TIP_URLS.map { u -> async { fetcher.get(u) } }.map { it.await() }
        }
        return bodies.all { it?.trim()?.lowercase() == hashHex }
    }

    companion object {
        val TX_URLS = listOf("https://mempool.space/api/tx/", "https://blockstream.info/api/tx/")
        val HEX_URLS = TX_URLS
        val TIP_URLS = listOf("https://mempool.space/api/blocks/tip/hash", "https://blockstream.info/api/blocks/tip/hash")
        val BLOCK_URLS = listOf("https://mempool.space/api/block/", "https://blockstream.info/api/block/")
        const val MAX_FEE_SATS = 100_000_000L
        const val FEE_TOLERANCE_MIN = 1L
        private val FEE_RE = Regex("\"fee\":(\\d+)")
        private val WEIGHT_RE = Regex("\"weight\":(\\d+)")
        private val CONFIRMED_RE = Regex("\"confirmed\":(true|false)")
        private val HEIGHT_RE = Regex("\"block_height\":(\\d+)")
        private val BLOCK_HASH_RE = Regex("\"block_hash\":\"([0-9a-fA-F]{64})\"")
        private val HEX64_RE = Regex("[0-9a-f]{64}")
    }
}
