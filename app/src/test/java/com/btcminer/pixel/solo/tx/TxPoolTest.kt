package com.btcminer.pixel.solo.tx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TxPoolTest {
    private var now = 1_000_000L
    private fun pool(maxTxs: Int = 2000, maxBytes: Long = 4_000_000) = TxPool(maxTxs, maxBytes) { now }

    @Test
    fun announceThenRequestOnlyOnceAndDedupe() {
        val p = pool()
        val tx = TestTxs.simple(1)
        assertTrue(p.noteAnnounce(tx.txidHex, 1))      // hay que pedirla
        assertFalse(p.noteAnnounce(tx.txidHex, 2))     // ya pedida: no se repite
        assertTrue(p.wasRequested(tx.txidHex))
        assertTrue(p.add(tx))
        assertFalse(p.wasRequested(tx.txidHex))
        assertFalse(p.add(tx))                         // duplicada
        assertEquals(1, p.size)
        assertFalse(p.noteAnnounce(tx.txidHex, 3))     // ya la tenemos
        assertEquals(3, p.announcerCount(tx.txidHex))
        assertFalse(p.noteAnnounce(tx.txidHex, 3))
        assertEquals(3, p.announcerCount(tx.txidHex))  // pares distintos
    }

    @Test
    fun announcersAreDistinctPeers() {
        val p = pool()
        val id = "aa".repeat(32)
        p.noteAnnounce(id, 1); p.noteAnnounce(id, 1)
        assertEquals(1, p.announcerCount(id))
        p.noteAnnounce(id, 2)
        assertEquals(TxPool.MIN_ANNOUNCERS, p.announcerCount(id))
    }

    @Test
    fun requestIsRetriedAfterTtlButNotRemovedTxs() {
        val p = pool()
        val id = "bb".repeat(32)
        assertTrue(p.noteAnnounce(id, 1))
        assertFalse(p.noteAnnounce(id, 2))
        now += 61_000
        assertTrue(p.noteAnnounce(id, 3))              // la peticion caduco
        val tx = TestTxs.simple(2)
        p.add(tx)
        assertEquals(1, p.remove(listOf(tx.txidHex)))
        assertFalse(p.noteAnnounce(tx.txidHex, 1))     // descartada/confirmada: no se vuelve a pedir
    }

    @Test
    fun countBoundDropsOldest() {
        val p = pool(maxTxs = 3)
        val txs = (1..5).map { TestTxs.simple(it) }
        txs.forEach { p.add(it) }
        assertEquals(3, p.size)
        assertEquals(txs.takeLast(3).map { it.txidHex }.toSet(), p.ids())
        assertFalse(p.noteAnnounce(txs[0].txidHex, 1)) // la evictada no se vuelve a pedir
    }

    @Test
    fun byteBoundDropsOldest() {
        val big = (1..4).map { TestTxs.tx(listOf(TestTxs.confirmedPrev(it) to 0L), witnessBytes = 10_000) }
        val p = pool(maxBytes = big[0].full.size * 2L + 100)
        big.forEach { p.add(it) }
        assertEquals(2, p.size)
        assertTrue(p.totalBytes <= big[0].full.size * 2L + 100)
        assertTrue(p.contains(big[3].txidHex)); assertFalse(p.contains(big[0].txidHex))
    }

    @Test
    fun pendingRequestsAreBounded() {
        val p = pool()
        var accepted = 0
        for (i in 0 until 1000) if (p.noteAnnounce("%064x".format(i), 1)) accepted++
        assertTrue(accepted in 1..500)
    }

    private fun fakeId(i: Int) = "%064x".format(i + 1_000_000)

    @Test
    fun onePeerCannotHoldMoreThanItsAnnounceQuota() {
        val p = pool()
        val real = TestTxs.simple(1)
        p.noteAnnounce(real.txidHex, 1)
        for (i in 1 until TxPool.MAX_ANNOUNCES_PER_PEER) p.noteAnnounce(fakeId(i), 1)
        val over = fakeId(999_999)
        assertFalse(p.noteAnnounce(over, 1))
        assertEquals(0, p.announcerCount(over))                     // el exceso se ignora, ni se rastrea
        assertTrue(p.noteAnnounce(over, 2))                         // otro par no se ve afectado
        assertEquals(1, p.announcerCount(over))
        assertEquals(1, p.announcerCount(real.txidHex))
        // al llegar la tx se libera cupo del par
        p.add(real)
        p.noteAnnounce(over, 1)
        assertEquals(2, p.announcerCount(over))
        // un par solo no alcanza MIN_ANNOUNCERS, por mucho que repita
        repeat(10) { p.noteAnnounce(fakeId(5), 1) }
        assertEquals(1, p.announcerCount(fakeId(5)))
    }

    @Test
    fun onePeerCannotHoldMoreThanItsRequestSlots() {
        val p = pool()
        var asked = 0
        for (i in 0 until 300) if (p.noteAnnounce(fakeId(i), 1)) asked++
        assertEquals(TxPool.MAX_REQUESTS_PER_PEER, asked)
        assertTrue(p.noteAnnounce(fakeId(10_000), 2))               // los demas pares siguen pudiendo pedir
        now += 61_000                                               // las peticiones caducan y se libera cupo
        assertTrue(p.noteAnnounce(fakeId(20_000), 1))
    }
}
