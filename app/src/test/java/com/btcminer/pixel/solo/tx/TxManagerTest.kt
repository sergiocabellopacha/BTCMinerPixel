package com.btcminer.pixel.solo.tx

import com.btcminer.pixel.solo.net.ChainTip
import com.btcminer.pixel.util.toHex
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Fuente HTTP falsa que sirve respuestas de las dos APIs para un conjunto de txs. */
internal const val COINBASE_ID = "ee00000000000000000000000000000000000000000000000000000000000000"

internal class FakeApis {
    val bodies = ConcurrentHashMap<String, String>()
    val requests = AtomicInteger()

    fun tx(tx: Tx, feeA: Long?, feeB: Long?, confirmed: Boolean = false) {
        fun b(fee: Long) = """{"txid":"${tx.txidHex}","weight":${tx.weight},"fee":$fee,"status":{"confirmed":$confirmed}}"""
        if (feeA != null) {
            bodies[TxVerifier.TX_URLS[0] + tx.txidHex] = b(feeA)
            bodies[TxVerifier.TX_URLS[0] + tx.txidHex + "/hex"] = tx.full.toHex()
        }
        if (feeB != null) {
            bodies[TxVerifier.TX_URLS[1] + tx.txidHex] = b(feeB)
            bodies[TxVerifier.TX_URLS[1] + tx.txidHex + "/hex"] = tx.full.toHex()
        }
    }

    /** Las dos APIs dan [hashHex] como punta de la cadena. */
    fun tipIs(hashHex: String) { for (u in TxVerifier.TIP_URLS) bodies[u] = hashHex }

    /** Las APIs estan en el tip [t] y sirven los txids de su bloque (solo la coinbase si no se definieron). */
    fun synced(t: ChainTip) {
        tipIs(t.hashHex)
        if (!bodies.containsKey(TxVerifier.BLOCK_URLS[0] + t.hashHex + "/txids")) block(t.hashHex)
    }

    fun parent(txidHex: String, confirmed: Boolean, height: Long = 500) {
        for (u in TxVerifier.TX_URLS) bodies["$u$txidHex/status"] =
            if (confirmed) """{"confirmed":true,"block_height":$height,"block_hash":"${"0".repeat(64)}"}""" else """{"confirmed":false}"""
    }

    fun block(hashHex: String, vararg txids: String) {
        // todo bloque lleva al menos la coinbase
        for (u in TxVerifier.BLOCK_URLS) bodies["$u$hashHex/txids"] = (listOf(COINBASE_ID) + txids).joinToString(",", "[", "]") { "\"$it\"" }
    }

    val fetcher = com.btcminer.pixel.solo.net.HttpFetcher { url -> requests.incrementAndGet(); bodies[url] }
}

internal fun tipOf(height: Long, c: Char = 'a', mtp: Long = 1_700_000_000L) =
    ChainTip(height, c.toString().repeat(64), 0x20000000, mtp + 1_000, 0x207fffffL, mtp, 0x207fffffL)

class TxManagerTest {
    private val apis = FakeApis()
    private val pool = TxPool()
    private val mgr = TxManager(pool, TxVerifier(apis.fetcher), politeDelayMs = 0)
    private val tip = tipOf(1_000)

    init { apis.synced(tip) }

    private fun addAnnounced(tx: Tx, peers: Int = 2) {
        for (p in 1..peers) pool.noteAnnounce(tx.txidHex, p)
        pool.add(tx)
    }

    private fun parentOk(tx: Tx) = tx.inputs.forEach { apis.parent(it.prevTxidHex, true) }

    @Test
    fun verifiedTxsAreSelectedWithMinFee() = runBlocking {
        val a = TestTxs.simple(1); val b = TestTxs.simple(2)
        addAnnounced(a); addAnnounced(b)
        listOf(a, b).forEach { parentOk(it) }
        apis.tx(a, 700, 701); apis.tx(b, 2_000, 2_000)
        assertTrue(mgr.select(tip).txs.isEmpty())   // aun sin verificar
        assertEquals(2, mgr.verifyBatch(tip))
        val s = mgr.select(tip)
        assertEquals(listOf(b.txidHex, a.txidHex), s.txs.map { it.txidHex })
        assertEquals(2_700L, s.feesSats)
        assertEquals(2, mgr.verifiedCount)
    }

    @Test
    fun txAnnouncedByOnePeerIsNeverVerifiedNorSelected() = runBlocking {
        val a = TestTxs.simple(1)
        addAnnounced(a, peers = 1)
        parentOk(a); apis.tx(a, 700, 700)
        assertEquals(0, mgr.verifyBatch(tip))
        assertTrue(mgr.select(tip).txs.isEmpty())
        assertEquals(0, apis.requests.get())        // ni siquiera se consulta a las APIs
    }

    @Test
    fun singleSourceTxIsNeverIncluded() = runBlocking {
        val a = TestTxs.simple(1)
        addAnnounced(a); parentOk(a); apis.tx(a, 900, null)   // solo mempool.space la conoce
        mgr.verifyBatch(tip)
        assertTrue(mgr.select(tip).txs.isEmpty())
        assertEquals(0, mgr.verifiedCount)
    }

    @Test
    fun rejectedAndConfirmedTxsLeaveThePool() = runBlocking {
        val conf = TestTxs.simple(1); val disagree = TestTxs.simple(2)
        addAnnounced(conf); addAnnounced(disagree)
        listOf(conf, disagree).forEach { parentOk(it) }
        apis.tx(conf, 500, 500, confirmed = true); apis.tx(disagree, 500, 900)
        mgr.verifyBatch(tip)
        assertEquals(0, pool.size)
        assertTrue(mgr.select(tip).txs.isEmpty())
    }

    @Test
    fun unconfirmedParentNotInPoolBlocksTheTx() = runBlocking {
        val a = TestTxs.simple(1); val b = TestTxs.simple(2); val c = TestTxs.simple(3)
        listOf(a, b, c).forEach { addAnnounced(it); apis.tx(it, 500, 500) }
        apis.parent(a.inputs[0].prevTxidHex, true)
        apis.parent(b.inputs[0].prevTxidHex, false)  // el padre esta en el mempool y no lo tenemos
        // c: sin respuesta sobre el padre
        mgr.verifyBatch(tip)
        assertEquals(listOf(a.txidHex), mgr.select(tip).txs.map { it.txidHex })
    }

    @Test
    fun parentInPoolIsNotQueriedAndChildFollowsIt() = runBlocking {
        val parent = TestTxs.simple(1); val child = TestTxs.spending(parent)
        addAnnounced(parent); addAnnounced(child)
        apis.parent(parent.inputs[0].prevTxidHex, true)
        apis.tx(parent, 300, 300); apis.tx(child, 5_000, 5_000)
        mgr.verifyBatch(tip)
        assertEquals(listOf(parent.txidHex, child.txidHex), mgr.select(tip).txs.map { it.txidHex })
    }

    @Test
    fun selectionIsEmptyForANewTipUntilReverified() = runBlocking {
        val a = TestTxs.simple(1)
        addAnnounced(a); parentOk(a); apis.tx(a, 500, 500)
        mgr.verifyBatch(tip)
        assertEquals(1, mgr.select(tip).txs.size)
        val next = tipOf(1_001, 'b')
        apis.synced(next)
        assertTrue(mgr.select(next).txs.isEmpty())
        mgr.setTip(next)
        assertEquals(0, mgr.verifiedCount)
        // ahora la API dice que se confirmo en el bloque nuevo
        apis.tx(a, 500, 500, confirmed = true)
        mgr.verifyBatch(next)
        assertTrue(mgr.select(next).txs.isEmpty())
        assertEquals(0, pool.size)
    }

    @Test
    fun evictConfirmedRemovesTxsOfTheNewBlock() = runBlocking {
        val a = TestTxs.simple(1); val b = TestTxs.simple(2)
        addAnnounced(a); addAnnounced(b)
        val next = tipOf(1_001, 'c')
        apis.block(next.hashHex, a.txidHex, "99".repeat(32))
        assertTrue(mgr.evictConfirmed(next))
        assertFalse(pool.contains(a.txidHex)); assertTrue(pool.contains(b.txidHex))
        assertFalse(pool.noteAnnounce(a.txidHex, 9))  // no se vuelve a pedir
        val before = apis.requests.get()
        mgr.evictConfirmed(next)                      // una sola vez por tip
        assertEquals(before, apis.requests.get())
    }

    @Test
    fun evictFailureEvictsNothingAndSelectionStillNeedsVerification() = runBlocking {
        val a = TestTxs.simple(1)
        addAnnounced(a)
        assertFalse(mgr.evictConfirmed(tipOf(1_001, 'd')))   // sin respuesta de las APIs
        assertTrue(pool.contains(a.txidHex))
        assertTrue(mgr.select(tipOf(1_001, 'd')).txs.isEmpty())
    }

    @Test
    fun evictNeedsBothApisAndIsRetriedUntilItSucceeds() = runBlocking {
        val a = TestTxs.simple(1); val b = TestTxs.simple(2)
        addAnnounced(a); addAnnounced(b); parentOk(a); parentOk(b)
        apis.tx(a, 500, 500); apis.tx(b, 500, 500)
        val next = tipOf(1_001, 'c')
        apis.tipIs(next.hashHex)
        // solo blockstream.info sirve los txids del bloque nuevo: no vale, y no se verifica nada
        apis.bodies[TxVerifier.BLOCK_URLS[1] + next.hashHex + "/txids"] = "[\"${a.txidHex}\"]"
        mgr.setTip(next)
        assertFalse(mgr.evictConfirmed(next))
        assertEquals(0, mgr.verifyBatch(next))
        assertTrue(mgr.select(next).txs.isEmpty())
        assertTrue(pool.contains(a.txidHex))
        // ahora las dos contestan: se evicta y se verifica el resto
        apis.block(next.hashHex, a.txidHex)
        assertEquals(1, mgr.verifyBatch(next))
        assertFalse(pool.contains(a.txidHex))
        assertEquals(listOf(b.txidHex), mgr.select(next).txs.map { it.txidHex })
    }

    @Test
    fun nothingIsVerifiedWhileAnApiIsNotAtOurTip() = runBlocking {
        val a = TestTxs.simple(1)
        addAnnounced(a); parentOk(a); apis.tx(a, 500, 500)
        apis.bodies[TxVerifier.TIP_URLS[0]] = "9".repeat(64)          // mempool.space por detras/delante
        assertEquals(0, mgr.verifyBatch(tip))
        assertTrue(mgr.select(tip).txs.isEmpty())
        apis.bodies.remove(TxVerifier.TIP_URLS[0])                    // y sin respuesta tampoco vale
        assertEquals(0, mgr.verifyBatch(tip))
        apis.tipIs(tip.hashHex)
        assertEquals(1, mgr.verifyBatch(tip))
        assertEquals(1, mgr.select(tip).txs.size)
    }

    @Test
    fun childWhoseParentLeftThePoolDuringTheTipIsNotSelected() = runBlocking {
        // regresion H1: el padre estaba en el pool al verificar al hijo y luego se evicta (FIFO); antes el selector
        // tomaba "no esta en el pool" por "confirmado" y metia al hijo sin padre
        val small = TxPool(maxTxs = 2)
        val m = TxManager(small, TxVerifier(apis.fetcher), politeDelayMs = 0)
        val parent = TestTxs.simple(1); val child = TestTxs.spending(parent); val newer = TestTxs.simple(9)
        for (t in listOf(parent, child)) { small.noteAnnounce(t.txidHex, 1); small.noteAnnounce(t.txidHex, 2); small.add(t) }
        apis.parent(parent.inputs[0].prevTxidHex, true)
        apis.tx(parent, 300, 300); apis.tx(child, 5_000, 5_000)
        assertEquals(2, m.verifyBatch(tip))
        assertEquals(listOf(parent.txidHex, child.txidHex), m.select(tip).txs.map { it.txidHex })
        small.add(newer)                                  // FIFO: sale el padre
        assertFalse(small.contains(parent.txidHex))
        assertTrue(m.select(tip).txs.none { it.txidHex == child.txidHex })
    }

    @Test
    fun childWhoseParentWasRemovedFromThePoolIsNotSelected() = runBlocking {
        val parent = TestTxs.simple(1); val child = TestTxs.spending(parent)
        addAnnounced(parent); addAnnounced(child)
        apis.parent(parent.inputs[0].prevTxidHex, true)
        apis.tx(parent, 300, 300); apis.tx(child, 5_000, 5_000)
        mgr.verifyBatch(tip)
        assertEquals(2, mgr.select(tip).txs.size)
        pool.remove(listOf(parent.txidHex))               // p. ej. el padre se rechaza o se confirma en otro lado
        assertTrue(mgr.select(tip).txs.isEmpty())
    }

    @Test
    fun confirmedParentsCacheIsClearedOnTipChange() = runBlocking {
        // regresion M1: un reorg puede desconfirmar al padre; la respuesta anterior no vale para el tip nuevo
        val a = TestTxs.simple(1)
        addAnnounced(a); parentOk(a); apis.tx(a, 500, 500)
        mgr.verifyBatch(tip)
        assertEquals(1, mgr.select(tip).txs.size)
        val next = tipOf(1_001, 'b')
        apis.synced(next)
        apis.parent(a.inputs[0].prevTxidHex, false)       // reorg: el padre vuelve al mempool
        mgr.setTip(next)
        assertEquals(1, mgr.verifyBatch(next))
        assertTrue(mgr.select(next).txs.isEmpty())
    }

    @Test
    fun parentConfirmedAboveOurTipIsNotAccepted() = runBlocking {
        val a = TestTxs.simple(1)
        addAnnounced(a); apis.tx(a, 500, 500)
        apis.parent(a.inputs[0].prevTxidHex, true, height = tip.height + 1)   // "confirmado" en un bloque que no es nuestro
        mgr.verifyBatch(tip)
        assertTrue(mgr.select(tip).txs.isEmpty())
    }

    @Test
    fun parentOnlyConfirmedByOneApiIsNotAccepted() = runBlocking {
        val a = TestTxs.simple(1)
        addAnnounced(a); apis.tx(a, 500, 500)
        apis.parent(a.inputs[0].prevTxidHex, true)
        apis.bodies.remove(TxVerifier.TX_URLS[1] + a.inputs[0].prevTxidHex + "/status")
        mgr.verifyBatch(tip)
        assertTrue(mgr.select(tip).txs.isEmpty())
    }

    @Test
    fun verificationsAreDiscardedWhenTheApisLeaveTheTipDuringTheBatch() = runBlocking {
        val a = TestTxs.simple(1)
        addAnnounced(a); parentOk(a); apis.tx(a, 500, 500)
        val tipCalls = AtomicInteger()
        val f = com.btcminer.pixel.solo.net.HttpFetcher { url ->
            if (url == TxVerifier.TIP_URLS[0] && tipCalls.incrementAndGet() > 1) "f".repeat(64) else apis.bodies[url]
        }
        val m = TxManager(pool, TxVerifier(f), politeDelayMs = 0)
        assertEquals(1, m.verifyBatch(tip))            // el segundo tipMatches (tras el lote) falla
        assertTrue(m.select(tip).txs.isEmpty())
        assertEquals(0, m.verifiedCount)
        assertTrue(pool.get(a.txidHex)!!.verified == null)
    }

    @Test
    fun verifyBatchNeverMovesTheTipBackwards() = runBlocking {
        val a = TestTxs.simple(1)
        addAnnounced(a); parentOk(a); apis.tx(a, 500, 500)
        val next = tipOf(1_001, 'b')
        apis.synced(next)
        mgr.setTip(next)
        assertEquals(0, mgr.verifyBatch(tip))          // tip viejo: no se retrocede ni se verifica
        assertTrue(mgr.select(next).txs.isEmpty())
        assertEquals(1, mgr.verifyBatch(next))         // el tip vigente sigue siendo 'next'
        assertEquals(1, mgr.select(next).txs.size)
    }

    @Test
    fun malleatedWitnessTxIsNotBlacklisted() = runBlocking {
        val a = TestTxs.simple(1)
        addAnnounced(a); parentOk(a); apis.tx(a, 500, 500)
        for (u in TxVerifier.HEX_URLS) apis.bodies[u + a.txidHex + "/hex"] = "00".repeat(a.full.size)   // las APIs sirven otra serializacion
        mgr.verifyBatch(tip)
        assertFalse(pool.contains(a.txidHex))
        assertTrue(pool.noteAnnounce(a.txidHex, 9))    // se puede volver a pedir la version honesta
    }

    @Test
    fun batchAndPerTipCapsAreRespected() = runBlocking {
        val txs = (1..40).map { TestTxs.simple(it) }
        txs.forEach { addAnnounced(it); parentOk(it); apis.tx(it, 500, 500) }
        assertEquals(TxManager.BATCH, mgr.verifyBatch(tip))
        assertEquals(TxManager.BATCH, mgr.verifyBatch(tip))
        assertEquals(30, mgr.select(tip).txs.size)
    }

    @Test
    fun unreachableApisBackOffAndEventuallyDropTheTx() = runBlocking {
        var now = 1_000_000L
        val m = TxManager(pool, TxVerifier(apis.fetcher), clockMs = { now }, politeDelayMs = 0)
        val a = TestTxs.simple(1)
        addAnnounced(a)
        assertEquals(1, m.verifyBatch(tip))          // sin respuesta -> UNKNOWN, retry en 2 min
        assertEquals(0, m.verifyBatch(tip))
        repeat(4) { now += 10 * 60_000; m.verifyBatch(tip) }
        assertEquals(0, pool.size)
    }
}
