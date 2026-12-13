package com.btcminer.pixel.solo.tx

import com.btcminer.pixel.util.hexToBytes
import com.btcminer.pixel.util.toHex
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [TxVerifier] con un HttpFetcher falso: sin red. */
class TxVerifierTest {
    private val tx = TestTxs.simple(1)
    private val mempool = TxVerifier.TX_URLS[0] + tx.txidHex
    private val blockstream = TxVerifier.TX_URLS[1] + tx.txidHex

    private fun body(fee: Long, confirmed: Boolean = false, weight: Long = tx.weight, txid: String = tx.txidHex) =
        """{"txid":"$txid","version":2,"vin":[],"vout":[],"size":1,"weight":$weight,"sigops":1,"fee":$fee,"status":{"confirmed":$confirmed}}"""

    private val hexM = TxVerifier.TX_URLS[0] + tx.txidHex + "/hex"
    private val hexB = TxVerifier.TX_URLS[1] + tx.txidHex + "/hex"
    private val fullHex = tx.full.toHex()

    /** Respuestas /hex correctas de las dos APIs, para los casos en que el test solo estudia el JSON. */
    private fun withHex(map: Map<String, String?>, t: Tx = tx): Map<String, String?> =
        map + mapOf(TxVerifier.TX_URLS[0] + t.txidHex + "/hex" to t.full.toHex(), TxVerifier.TX_URLS[1] + t.txidHex + "/hex" to t.full.toHex())

    private fun verifier(map: Map<String, String?>) = TxVerifier({ url -> map[url] })
    private fun check(map: Map<String, String?>, t: Tx = tx) = runBlocking { verifier(withHex(map, t)).check(t) }

    @Test
    fun bothAgreeClaimsTheMinimumOfTheTwoFees() {
        val v = check(mapOf(mempool to body(1_001), blockstream to body(1_000)))
        assertEquals(TxVerifier.Status.OK_BOTH, v.status)
        assertEquals(1_000L, v.feeSats)
        val v2 = check(mapOf(mempool to body(1_000), blockstream to body(1_001)))
        assertEquals(1_000L, v2.feeSats)
    }

    @Test
    fun feesThatDisagreeBeyondToleranceAreRejected() {
        val v = check(mapOf(mempool to body(1_000), blockstream to body(1_500)))
        assertEquals(TxVerifier.Status.REJECT, v.status)
        assertEquals(0L, v.feeSats)
    }

    @Test
    fun singleSourceIsNotEnough() {
        val a = check(mapOf(mempool to body(5_000), blockstream to null))
        assertEquals(TxVerifier.Status.UNKNOWN, a.status); assertEquals(0L, a.feeSats)
        val b = check(mapOf(mempool to null, blockstream to body(5_000)))
        assertEquals(TxVerifier.Status.UNKNOWN, b.status); assertEquals(0L, b.feeSats)
    }

    @Test
    fun malleatedWitnessIsRejected() {
        // regresion H2: mismo txid y mismo tamano, pero el witness que sirvio el par no es el que sirven las APIs
        val json = mapOf(mempool to body(1_000), blockstream to body(1_000))
        val garbled = fullHex.substring(0, fullHex.length - 20) + "00".repeat(8) + fullHex.substring(fullHex.length - 4)
        assertEquals(fullHex.length, garbled.length)
        assertEquals(TxVerifier.Status.REJECT, runBlocking { verifier(json + mapOf(hexM to garbled, hexB to fullHex)).check(tx) }.status)
        assertTrue(runBlocking { verifier(json + mapOf(hexM to garbled, hexB to fullHex)).check(tx) }.malleated)
        assertEquals(TxVerifier.Status.REJECT, runBlocking { verifier(json + mapOf(hexM to fullHex, hexB to garbled)).check(tx) }.status)
        assertEquals(TxVerifier.Status.OK_BOTH, runBlocking { verifier(json + mapOf(hexM to fullHex.uppercase(), hexB to fullHex)).check(tx) }.status)
        // el hex no contesta en una API: reintentar, nunca aceptar
        assertEquals(TxVerifier.Status.UNKNOWN, runBlocking { verifier(json + mapOf(hexM to fullHex)).check(tx) }.status)
        // la tx tal como la sirvieron los pares (con el witness manipulado) tiene el mismo txid pero distinto wtxid
        val other = Tx.parse(Tx.serialize(tx.version, tx.inputs.map { i ->
            TxIn(i.prevTxid, i.vout, i.scriptSig, i.sequence, i.witness.map { w -> ByteArray(w.size) { 9 } })
        }, tx.outputs, tx.lockTime, true))
        assertEquals(tx.txidHex, other.txidHex)
        assertEquals(tx.full.size, other.full.size)
        assertEquals(TxVerifier.Status.REJECT, runBlocking { verifier(json + mapOf(hexM to fullHex, hexB to fullHex)).check(other) }.status)
    }

    @Test
    fun hexComparisonIsCachedPerTx() {
        val reqs = java.util.concurrent.atomic.AtomicInteger()
        val map = withHex(mapOf(mempool to body(1_000), blockstream to body(1_000)))
        val v = TxVerifier({ url -> if (url.endsWith("/hex")) reqs.incrementAndGet(); map[url] })
        assertEquals(TxVerifier.Status.OK_BOTH, runBlocking { v.check(tx) }.status)
        assertEquals(2, reqs.get())
        assertEquals(TxVerifier.Status.OK_BOTH, runBlocking { v.check(tx) }.status)
        assertEquals(2, reqs.get())
    }

    @Test
    fun tipMustBeTheSameInBothApis() {
        val h = "ab".repeat(32)
        val t0 = TxVerifier.TIP_URLS[0]; val t1 = TxVerifier.TIP_URLS[1]
        assertTrue(runBlocking { verifier(mapOf(t0 to h, t1 to "$h\n")).tipMatches(h) })
        assertFalse(runBlocking { verifier(mapOf(t0 to h, t1 to "cd".repeat(32))).tipMatches(h) })
        assertFalse(runBlocking { verifier(mapOf(t0 to h)).tipMatches(h) })
        assertFalse(runBlocking { verifier(emptyMap()).tipMatches(h) })
    }

    @Test
    fun noAnswerIsUnknown() {
        assertEquals(TxVerifier.Status.UNKNOWN, check(emptyMap()).status)
    }

    @Test
    fun confirmedOrInconsistentDataIsRejected() {
        assertEquals(TxVerifier.Status.REJECT, check(mapOf(mempool to body(1_000, confirmed = true), blockstream to body(1_000))).status)
        assertEquals(TxVerifier.Status.REJECT, check(mapOf(mempool to body(1_000), blockstream to body(1_000, confirmed = true))).status)
        assertEquals(TxVerifier.Status.REJECT, check(mapOf(mempool to body(1_000, weight = tx.weight + 4), blockstream to body(1_000))).status)
        assertEquals(TxVerifier.Status.REJECT, check(mapOf(mempool to body(1_000, txid = "ab".repeat(32)), blockstream to body(1_000))).status)
        assertEquals(TxVerifier.Status.REJECT, check(mapOf(mempool to "{}", blockstream to body(1_000))).status)
        assertEquals(TxVerifier.Status.REJECT, check(mapOf(mempool to body(Long.MAX_VALUE / 4), blockstream to body(Long.MAX_VALUE / 4))).status)
    }

    @Test
    fun parsesRealApiBodiesOfAMainnetTransaction() {
        val real = Tx.parse(RealMainnetData.SEGWIT_HEX.hexToBytes())
        val m = TxVerifier.TX_URLS[0] + real.txidHex
        val b = TxVerifier.TX_URLS[1] + real.txidHex
        // tal cual: confirmada -> descartada
        assertEquals(TxVerifier.Status.REJECT, check(mapOf(m to RealMainnetData.SEGWIT_JSON_MEMPOOL, b to RealMainnetData.SEGWIT_JSON_BLOCKSTREAM), real).status)
        // simulando que aun estuviera en el mempool: se lee comision y peso reales
        fun unconfirmed(s: String) = s.replace("\"confirmed\":true", "\"confirmed\":false")
        val v = check(mapOf(m to unconfirmed(RealMainnetData.SEGWIT_JSON_MEMPOOL), b to unconfirmed(RealMainnetData.SEGWIT_JSON_BLOCKSTREAM)), real)
        assertEquals(TxVerifier.Status.OK_BOTH, v.status)
        assertEquals(RealMainnetData.SEGWIT_FEE, v.feeSats)
    }

    @Test
    fun parentConfirmationRules() {
        val p = "cd".repeat(32)
        val m = TxVerifier.TX_URLS[0] + p + "/status"
        val b = TxVerifier.TX_URLS[1] + p + "/status"
        fun pc(map: Map<String, String?>) = runBlocking { verifier(map).parentConfirmed(p, 100) }
        val yes = """{"confirmed":true,"block_height":1}"""; val no = """{"confirmed":false}"""
        assertEquals(true, pc(mapOf(m to yes, b to yes)))
        assertNull(pc(mapOf(m to yes)))                       // una sola API no basta
        assertEquals(false, pc(mapOf(m to yes, b to no)))
        assertNull(pc(mapOf(b to no)))
        assertNull(pc(emptyMap()))
    }

    @Test
    fun parentConfirmationChecksHeightAndBlockHash() {
        val p = "cd".repeat(32)
        val m = TxVerifier.TX_URLS[0] + p + "/status"
        val b = TxVerifier.TX_URLS[1] + p + "/status"
        val h1 = "11".repeat(32); val h2 = "22".repeat(32)
        fun st(h: Long?, hash: String?) = """{"confirmed":true""" + (h?.let { ""","block_height":$it""" } ?: "") +
            (hash?.let { ""","block_hash":"$it"""" } ?: "") + "}"
        fun pc(a: String, c: String, max: Long, at: (Long) -> String? = { null }) =
            runBlocking { verifier(mapOf(m to a, b to c)).parentConfirmed(p, max, at) }
        assertEquals(true, pc(st(100, h1), st(100, h1), 100))
        assertEquals(false, pc(st(101, h1), st(101, h1), 100))            // por encima de nuestro tip
        assertEquals(false, pc(st(100, h1), st(99, h1), 100))             // las APIs discrepan en la altura
        assertEquals(false, pc(st(null, null), st(null, null), 100))      // confirmada sin altura: no vale
        assertEquals(true, pc(st(100, h1), st(100, h1), 100) { if (it == 100L) h1 else null })
        assertEquals(false, pc(st(100, h2), st(100, h2), 100) { if (it == 100L) h1 else null })   // otra cadena
        assertEquals(false, pc(st(100, h1), st(100, null), 100) { h1 })
        assertEquals(true, pc(st(100, h2), st(100, h2), 100) { null })    // hash desconocido: basta altura + dos APIs
    }

    @Test
    fun blockTxidsAreTheUnionOfBothSourcesAndNeedBoth() {
        val h = "ef".repeat(32)
        val a = "11".repeat(32); val b = "22".repeat(32); val c = "33".repeat(32)
        val m = TxVerifier.BLOCK_URLS[0] + h + "/txids"; val s = TxVerifier.BLOCK_URLS[1] + h + "/txids"
        val ids = runBlocking { verifier(mapOf(m to """["$a","$b"]""", s to """["$b","$c"]""")).blockTxids(h) }
        assertEquals(setOf(a, b, c), ids)
        assertNull(runBlocking { verifier(mapOf(m to """["$a"]""")).blockTxids(h) })              // una sola API: no vale
        assertNull(runBlocking { verifier(mapOf(m to """["$a"]""", s to "<html>error</html>")).blockTxids(h) })
        assertNull(runBlocking { verifier(mapOf(m to """["$a"]""", s to "[]")).blockTxids(h) })
        assertNull(runBlocking { verifier(emptyMap()).blockTxids(h) })
        assertTrue(TxVerifier.TX_URLS.all { it.startsWith("https://") })
    }
}
