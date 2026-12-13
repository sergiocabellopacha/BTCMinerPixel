package com.btcminer.pixel.solo.tx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TxSelectorTest {
    private val height = 1_000L
    private val mtp = 1_700_000_000L

    private fun select(c: List<TxCandidate>) = TxSelector.select("tip", c, height, mtp)

    /** Candidata cuyos padres (los que no vayan antes en el bloque) estan todos comprobados como confirmados. */
    private fun cand(tx: Tx, fee: Long, confirmed: Set<String> = tx.inputs.mapTo(HashSet()) { it.prevTxidHex }) = TxCandidate(tx, fee, confirmed)

    @Test
    fun ordersByFeerateDescendingAndSumsFees() {
        val a = TestTxs.simple(1); val b = TestTxs.simple(2); val c = TestTxs.simple(3)
        assertEquals(a.vsize, b.vsize)
        val s = select(listOf(cand(a, 100), cand(b, 5_000), cand(c, 1_000)))
        assertEquals(listOf(b.txidHex, c.txidHex, a.txidHex), s.txs.map { it.txidHex })
        assertEquals(6_100L, s.feesSats)
        assertEquals(a.weight * 3, s.weight)
    }

    @Test
    fun feerateNotAbsoluteFeeDecidesOrder() {
        val small = TestTxs.simple(1)
        val big = TestTxs.tx(listOf(TestTxs.confirmedPrev(2) to 0L), witnessBytes = 3_000)
        // big pays more in total but less per vbyte
        val s = select(listOf(cand(big, 1_200), cand(small, 1_000)))
        assertEquals(small.txidHex, s.txs[0].txidHex)
    }

    @Test
    fun parentComesBeforeChildEvenIfChildPaysMore() {
        val parent = TestTxs.simple(1)
        val child = TestTxs.spending(parent)
        // el padre del hijo es el hijo de la tx confirmada: no esta entre los padres confirmados del hijo, va antes en el bloque
        val s = select(listOf(cand(child, 9_000, emptySet()), cand(parent, 100)))
        assertEquals(listOf(parent.txidHex, child.txidHex), s.txs.map { it.txidHex })
    }

    @Test
    fun childOmittedWhenPoolParentIsNotSelected() {
        val parent = TestTxs.simple(1, lockTime = height + 5) // no final -> excluido
        val child = TestTxs.spending(parent)
        val s = select(listOf(cand(child, 9_000, emptySet())))
        assertTrue(s.txs.isEmpty())
        val s2 = select(listOf(cand(parent, 100), cand(child, 9_000, emptySet())))
        assertTrue(s2.txs.isEmpty()) // el padre no es final, asi que ni el padre ni el hijo
    }

    @Test
    fun parentAbsentFromTheCandidatesIsNeverAssumedConfirmed() {
        // regresion H1: antes "no esta en el pool" valia como "confirmado"
        val unknownParent = TestTxs.simple(7)
        assertTrue(select(listOf(cand(unknownParent, 100, emptySet()))).txs.isEmpty())
        // solo valen los padres anotados como confirmados, TODOS los de la tx
        val two = TestTxs.tx(listOf(TestTxs.confirmedPrev(1) to 0L, TestTxs.confirmedPrev(2) to 0L))
        val onlyFirst = setOf(two.inputs[0].prevTxidHex)
        assertTrue(select(listOf(cand(two, 100, onlyFirst))).txs.isEmpty())
        assertEquals(1, select(listOf(cand(two, 100))).txs.size)
    }

    @Test
    fun parentOfAnotherCandidateGoesFirstOrChildIsSkipped() {
        val parent = TestTxs.simple(1); val child = TestTxs.spending(parent)
        // el padre no esta entre las candidatas (p. ej. salio del pool): el hijo no puede ir
        assertTrue(select(listOf(cand(child, 9_000, emptySet()))).txs.isEmpty())
        assertEquals(listOf(parent.txidHex, child.txidHex), select(listOf(cand(child, 9_000, emptySet()), cand(parent, 1))).txs.map { it.txidHex })
    }

    @Test
    fun doubleSpendKeepsOnlyBestFeerate() {
        val prev = TestTxs.confirmedPrev(9)
        val low = TestTxs.tx(listOf(prev to 1L), value = 1_000)
        val high = TestTxs.tx(listOf(prev to 1L), value = 2_000)
        val other = TestTxs.tx(listOf(prev to 2L)) // otro outpoint del mismo padre: no conflicto
        val s = select(listOf(cand(low, 100), cand(high, 900), cand(other, 50)))
        assertEquals(2, s.txs.size)
        assertTrue(s.txs.any { it.txidHex == high.txidHex })
        assertTrue(s.txs.any { it.txidHex == other.txidHex })
        assertFalse(s.txs.any { it.txidHex == low.txidHex })
        assertEquals(950L, s.feesSats)
    }

    @Test
    fun nonFinalLocktimeIsExcluded() {
        val finalH = TestTxs.simple(1, lockTime = height - 1)
        val notFinalH = TestTxs.simple(2, lockTime = height) // exige lockTime < altura del bloque
        val finalT = TestTxs.simple(3, lockTime = mtp - 1)
        val notFinalT = TestTxs.simple(4, lockTime = mtp)
        val seqFinal = TestTxs.simple(5, lockTime = height + 100, sequence = 0xFFFFFFFFL) // todas las secuencias finales
        val s = select(listOf(finalH, notFinalH, finalT, notFinalT, seqFinal).map { cand(it, 500) })
        val ids = s.txs.map { it.txidHex }.toSet()
        assertEquals(setOf(finalH.txidHex, finalT.txidHex, seqFinal.txidHex), ids)
    }

    @Test
    fun weightBudgetIsRespected() {
        val big = (1..12).map { TestTxs.tx(listOf(TestTxs.confirmedPrev(it) to 0L), witnessBytes = 50_000) }
        val s = select(big.map { cand(it, 10_000) })
        assertTrue(s.weight <= TxSelector.MAX_TX_WEIGHT_TOTAL)
        assertTrue(s.txs.size in 6..7)
        assertEquals(s.txs.sumOf { it.weight }, s.weight)
    }

    @Test
    fun oversizedSingleTxIsExcluded() {
        val huge = TestTxs.tx(listOf(TestTxs.confirmedPrev(1) to 0L), witnessBytes = 110_000)
        assertTrue(huge.weight > TxSelector.MAX_TX_WEIGHT)
        assertTrue(select(listOf(cand(huge, 1_000_000))).txs.isEmpty())
    }

    @Test
    fun countIsCappedAtMaxTxs() {
        val many = (1..TxSelector.MAX_TXS + 40).map { TestTxs.tx(listOf(TestTxs.confirmedPrev(it) to it.toLong())) }
        val s = select(many.map { cand(it, 500) })
        assertEquals(TxSelector.MAX_TXS, s.txs.size)
    }

    @Test
    fun sigopsBudgetIsRespected() {
        val script = ByteArray(100) { 0xae.toByte() } // 100 x OP_CHECKMULTISIG -> 2000 sigops legacy -> coste 8000
        val txs = (1..12).map { TestTxs.tx(listOf(TestTxs.confirmedPrev(it) to 0L), outScript = script) }
        assertTrue(txs[0].sigopsCostUpperBound() >= 8_000)
        val s = select(txs.map { cand(it, 500) })
        assertTrue(s.sigopsCost <= TxSelector.MAX_SIGOPS_COST)
        assertTrue(s.txs.size < 12)
    }

    @Test
    fun emptyInputGivesEmptySelection() {
        val s = select(emptyList())
        assertTrue(s.txs.isEmpty()); assertEquals(0L, s.feesSats); assertEquals(0L, s.weight)
    }
}
