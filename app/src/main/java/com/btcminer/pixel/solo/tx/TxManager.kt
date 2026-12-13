package com.btcminer.pixel.solo.tx

import com.btcminer.pixel.solo.net.ChainTip
import kotlinx.coroutines.delay

/**
 * Orquesta el pool de txs: tras cada tip nuevo evicta las confirmadas (txids del bloque segun las APIs), verifica en
 * lotes pequenos y espaciados las txs anunciadas por >= 2 pares (estado no confirmado + comision + padres confirmados)
 * y elabora la seleccion para el bloque.
 *
 * Solo se seleccionan txs verificadas PARA EL TIP ACTUAL: tras un bloque nuevo hay que volver a verificarlas. Antes de
 * verificar un lote hace falta que las dos APIs den por punta nuestro tip y que el evict por txids del bloque haya
 * funcionado con las dos; si no, no se verifica nada y el trabajo sigue sin txs para ese tip.
 *
 * Uso desde el ambito de la sesion; el pool es seguro entre hilos.
 */
class TxManager(
    val pool: TxPool,
    private val verifier: TxVerifier,
    private val log: (String) -> Unit = {},
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val politeDelayMs: Long = POLITE_DELAY_MS,
    /** Hash de bloque conocido en nuestra cadena de cabeceras para una altura (null si no se conoce). */
    private val blockHashAt: (Long) -> String? = { null },
) {
    private var tipHash: String? = null
    private var checkedThisTip = 0
    private var evictedFor: String? = null
    /** Padres confirmados ya comprobados PARA EL TIP ACTUAL (se vacia en cada tip nuevo: un reorg podria desconfirmarlos). */
    private val confirmedParents = LinkedHashSet<String>()

    /** Cuantas txs hay verificadas para el tip actual (para la UI). */
    @Volatile var verifiedCount = 0
        private set

    /** Registra el tip vigente; cada tip nuevo reinicia los contadores. true si cambio. */
    fun setTip(t: ChainTip): Boolean {
        if (t.hashHex == tipHash) return false
        tipHash = t.hashHex
        checkedThisTip = 0
        verifiedCount = 0
        confirmedParents.clear()
        return true
    }

    /**
     * Evicta las txs confirmadas en el bloque del tip actual (una vez por tip). true si ya esta hecho para [t]; false si
     * alguna API no dio los txids (se reintenta en el siguiente ciclo y mientras tanto no se verifica nada).
     */
    suspend fun evictConfirmed(t: ChainTip): Boolean {
        if (evictedFor == t.hashHex) return true
        val ids = verifier.blockTxids(t.hashHex)
        if (ids == null) {
            log("Solo: sin txids del bloque ${t.height} de las dos APIs; se reintentara y no se incluyen txs nuevas")
            return false
        }
        evictedFor = t.hashHex
        val n = pool.remove(ids)
        if (n > 0) log("Solo: $n txs del pool confirmadas en el bloque ${t.height}")
        return true
    }

    /**
     * Verifica un lote de hasta [BATCH] txs (nuevas primero) para el tip [t]. Devuelve cuantas se comprobaron.
     */
    suspend fun verifyBatch(t: ChainTip): Int {
        if (tipHash != null && tipHash != t.hashHex) return 0 // nunca retroceder el tip
        setTip(t)
        val now = clockMs()
        val todo = pool.snapshot().asReversed().filter { e ->
            pool.announcerCount(e.tx.txidHex) >= TxPool.MIN_ANNOUNCERS &&
                e.verified?.tipHash != t.hashHex && e.retryAfterMs <= now && e.tx.isFinal(t.height + 1, t.medianTimePast)
        }
        var done = 0
        if (todo.isNotEmpty() && checkedThisTip < MAX_CHECKS_PER_TIP) {
            if (!evictConfirmed(t)) return 0
            if (!verifier.tipMatches(t.hashHex)) {
                log("Solo: las APIs no estan en el tip ${t.height}; no se verifican txs en este ciclo")
                return 0
            }
            val batchVerified = ArrayList<PoolEntry>()
            val batchParents = ArrayList<String>()
            for (e in todo) {
                if (done >= BATCH || checkedThisTip >= MAX_CHECKS_PER_TIP) break
                if (tipHash != t.hashHex) break // tip nuevo mientras tanto: abandonar el lote
                if (!pool.contains(e.tx.txidHex)) continue // evictada (confirmada) hace un momento
                checkedThisTip++
                done++
                checkOne(e, t, batchParents)
                if (e.verified?.tipHash == t.hashHex) batchVerified.add(e)
                if (politeDelayMs > 0) delay(politeDelayMs)
            }
            // las APIs pueden haber cambiado de tip durante el lote: lo verificado ya no vale
            if (tipHash == t.hashHex && !verifier.tipMatches(t.hashHex)) {
                log("Solo: las APIs ya no estan en el tip ${t.height} tras el lote; se descartan sus verificaciones")
                for (e in batchVerified) if (e.verified?.tipHash == t.hashHex) e.verified = null
                confirmedParents.removeAll(batchParents.toSet())
            }
        }
        verifiedCount = pool.snapshot().count { it.verified?.tipHash == t.hashHex }
        return done
    }

    private suspend fun checkOne(e: PoolEntry, t: ChainTip, batchParents: MutableList<String>) {
        val tx = e.tx
        val v = verifier.check(tx)
        when (v.status) {
            TxVerifier.Status.REJECT -> { pool.remove(listOf(tx.txidHex), blacklist = !v.malleated); return }
            TxVerifier.Status.UNKNOWN -> { backoff(e); return }
            TxVerifier.Status.OK_BOTH -> {}
        }
        if (tipHash != t.hashHex) return // tip nuevo durante la consulta
        // Padres: los que NO estan en el pool deben estar confirmados (si no, el bloque seria invalido) y se anotan en
        // la verificacion; los que si estan en el pool no se dan por confirmados: el selector exige que vayan antes.
        val confirmed = HashSet<String>()
        for (p in tx.inputs.map { it.prevTxidHex }.distinct()) {
            if (pool.contains(p)) continue
            if (p in confirmedParents) { confirmed.add(p); continue }
            val res = verifier.parentConfirmed(p, t.height, blockHashAt)
            if (tipHash != t.hashHex) return // tip nuevo durante la consulta: este resultado ya no vale
            when (res) {
                true -> {
                    if (confirmedParents.add(p)) batchParents.add(p)
                    if (confirmedParents.size > 5_000) confirmedParents.remove(confirmedParents.first())
                    confirmed.add(p)
                }
                false -> { e.verified = null; backoff(e); return } // padre en mempool que no tenemos: de momento no
                null -> { e.verified = null; backoff(e); return }
            }
        }
        e.failures = 0
        e.verified = TxVerified(t.hashHex, v.feeSats, true, confirmed)
    }

    private fun backoff(e: PoolEntry) {
        e.failures++
        if (e.failures >= 4) { pool.remove(listOf(e.tx.txidHex)); return }
        e.retryAfterMs = clockMs() + 60_000L * (1L shl e.failures)
    }

    /** Seleccion para el tip [t] con las txs verificadas para ese tip. */
    fun select(t: ChainTip): TxSelection {
        val snap = pool.snapshot()
        val cands = snap.mapNotNull { e ->
            val v = e.verified ?: return@mapNotNull null
            if (v.tipHash != t.hashHex || !v.parentsConfirmed) null else TxCandidate(e.tx, v.feeClaimSats, v.confirmedParents)
        }
        return TxSelector.select(t.hashHex, cands, t.height + 1, t.medianTimePast)
    }

    companion object {
        const val BATCH = 15
        const val MAX_CHECKS_PER_TIP = 250
        const val POLITE_DELAY_MS = 200L
    }
}
