package com.btcminer.pixel.solo.tx

/**
 * Candidata a entrar en el bloque: tx ya verificada, con la comision [feeSats] que se puede reclamar (0 = no verificada).
 * [confirmedParents] = padres (txid de visualizacion) comprobados como confirmados; cualquier otro padre debe ir antes en el bloque.
 */
class TxCandidate(val tx: Tx, val feeSats: Long, val confirmedParents: Set<String> = emptySet())

/** Txs elegidas (padres antes que hijos), comisiones reclamadas y totales. */
class TxSelection(val tipHash: String, val txs: List<Tx>, val feesSats: Long, val weight: Long, val sigopsCost: Int) {
    val ids: Set<String> by lazy { txs.mapTo(HashSet()) { it.txidHex } }

    companion object {
        fun empty(tipHash: String = "") = TxSelection(tipHash, emptyList(), 0L, 0L, 0)
    }
}

/**
 * Seleccion pura de transacciones (sin red): por feerate descendente, con topes conservadores de numero, peso y sigops,
 * excluyendo locktimes no finales, dobles gastos entre las elegidas y txs con algun padre que no este ya elegido en este
 * bloque ni figure en [TxCandidate.confirmedParents]. Nunca se infiere "confirmado" por la ausencia en el pool.
 */
object TxSelector {
    const val MAX_TXS = 300
    /** Peso maximo de UNA tx admitida (muy por debajo del limite estandar de 400000). */
    const val MAX_TX_WEIGHT = 100_000L
    const val MAX_TX_WEIGHT_TOTAL = 400_000L
    /** Tope de sigops (cota superior propia, ver [Tx.sigopsCostUpperBound]); el limite del bloque es 80000. */
    const val MAX_SIGOPS_COST = 60_000

    /**
     */
    fun select(
        tipHash: String,
        candidates: List<TxCandidate>,
        nextHeight: Long,
        medianTimePast: Long,
    ): TxSelection {
        val sorted = candidates
            .filter { it.tx.weight <= MAX_TX_WEIGHT && it.tx.isFinal(nextHeight, medianTimePast) }
            .sortedWith(
                // feerate descendente (comparacion cruzada exacta); empate: txid estable
                Comparator<TxCandidate> { a, b ->
                    val l = a.feeSats * b.tx.vsize
                    val r = b.feeSats * a.tx.vsize
                    r.compareTo(l)
                }.thenBy { it.tx.txidHex },
            )
        val chosen = ArrayList<Tx>()
        val chosenIds = HashSet<String>()
        val spent = HashSet<String>()
        var fees = 0L
        var weight = 0L
        var sigops = 0
        val remaining = ArrayList(sorted)
        var progress = true
        while (progress && remaining.isNotEmpty() && chosen.size < MAX_TXS) {
            progress = false
            val iter = remaining.iterator()
            while (iter.hasNext() && chosen.size < MAX_TXS) {
                val c = iter.next()
                val tx = c.tx
                // cada padre debe estar ya elegido o comprobado como confirmado; si no, se reintenta en la siguiente pasada
                if (tx.inputs.any { i -> i.prevTxidHex !in chosenIds && i.prevTxidHex !in c.confirmedParents }) continue
                iter.remove() // a partir de aqui se decide definitivamente
                if (tx.inputs.any { it.outpointKey in spent }) continue // doble gasto con una elegida
                val ops = tx.sigopsCostUpperBound()
                if (weight + tx.weight > MAX_TX_WEIGHT_TOTAL || sigops + ops > MAX_SIGOPS_COST) continue
                chosen.add(tx)
                chosenIds.add(tx.txidHex)
                tx.inputs.forEach { spent.add(it.outpointKey) }
                fees += c.feeSats
                weight += tx.weight
                sigops += ops
                progress = true
            }
        }
        return TxSelection(tipHash, chosen, fees, weight, sigops)
    }
}
