package com.btcminer.pixel.stratum

import com.btcminer.pixel.util.hexToBytes
import com.btcminer.pixel.util.toHex
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JobBuilderTest {
    // Block-1 prevhash (= genesis hash). Display order words, then the Stratum form (words in reverse order, as
    // sent by pools), then the header form (the display hash reversed byte-wise).
    private val displayWords = listOf(
        "00000000", "0019d668", "9c085ae1", "65831e93", "4ff763ae", "46a2a6c1", "72b3f1b6", "0a8ce26f",
    )
    private val stratumPrev = displayWords.reversed().joinToString("")
    private val headerPrev = "6fe28c0ab6f1b372c1a6a246ae63f74f931e8365e15a089c68d6190000000000"

    private fun job(branch: List<String> = emptyList()) = MiningJob(
        jobId = "j1",
        prevHashHex = stratumPrev,
        coinb1 = "01000000010000",
        coinb2 = "ffffffff0100f2052a01000000",
        merkleBranch = branch,
        versionHex = "20000000",
        nbitsHex = "1a2b3c4d",
        ntimeHex = "504e86b9",
        cleanJobs = true,
    )

    @Test
    fun prevHashWordSwap() {
        assertEquals("0a8ce26f72b3f1b646a2a6c14ff763ae65831e939c085ae10019d66800000000", stratumPrev)
        assertEquals(headerPrev, JobBuilder.normalizePrevHash(stratumPrev).toHex())
        // Applying it twice returns the original (per-word reversal is an involution).
        assertEquals(stratumPrev, JobBuilder.normalizePrevHash(headerPrev).toHex())
    }

    @Test
    fun coinbaseIsConcatenation() {
        val cb = JobBuilder.buildCoinbase(job(), "abcd1234", "00000001".hexToBytes())
        assertEquals("01000000010000" + "abcd1234" + "00000001" + "ffffffff0100f2052a01000000", cb.toHex())
    }

    @Test
    fun emptyBranchMerkleRootIsCoinbaseHash() {
        val en2 = "00000001".hexToBytes()
        val cb = JobBuilder.buildCoinbase(job(), "abcd1234", en2)
        val prefix = JobBuilder.buildHeaderPrefix(job(), "abcd1234", en2)
        assertEquals(76, prefix.size)
        val expected = "00000020" + headerPrev + sha256d(cb).toHex() + "b9864e50" + "4d3c2b1a"
        assertEquals(expected, prefix.toHex())
    }

    @Test
    fun branchIsFoldedInOrder() {
        val b1 = "11".repeat(32)
        val b2 = "22".repeat(32)
        val en2 = "00000002".hexToBytes()
        val cb = JobBuilder.buildCoinbase(job(), "abcd1234", en2)
        val h1 = sha256d(sha256d(cb) + b1.hexToBytes())
        val h2 = sha256d(h1 + b2.hexToBytes())
        assertArrayEquals(h2, JobBuilder.merkleRoot(sha256d(cb), listOf(b1, b2)))
        val prefix = JobBuilder.buildHeaderPrefix(job(listOf(b1, b2)), "abcd1234", en2)
        assertEquals(h2.toHex(), prefix.copyOfRange(36, 68).toHex())
    }

    @Test
    fun differentExtranonce2ChangesMerkleRoot() {
        val a = JobBuilder.buildHeaderPrefix(job(), "abcd1234", "00000001".hexToBytes())
        val b = JobBuilder.buildHeaderPrefix(job(), "abcd1234", "00000002".hexToBytes())
        assertFalse(a.copyOfRange(36, 68).contentEquals(b.copyOfRange(36, 68)))
        assertArrayEquals(a.copyOfRange(0, 36), b.copyOfRange(0, 36))
    }

    @Test
    fun headerWithNonceAppendsLittleEndian() {
        val prefix = JobBuilder.buildHeaderPrefix(job(), "abcd1234", "00000001".hexToBytes())
        val h = headerWithNonce(prefix, 0x01020304)
        assertEquals(80, h.size)
        assertArrayEquals(prefix, h.copyOfRange(0, 76))
        assertEquals("04030201", h.copyOfRange(76, 80).toHex())
        assertEquals(80, headerWithNonce(prefix, -1).size)
        assertEquals("ffffffff", headerWithNonce(prefix, -1).copyOfRange(76, 80).toHex())
    }

    @Test
    fun verifyShareEndToEnd() {
        val prefix = JobBuilder.buildHeaderPrefix(job(), "abcd1234", "00000001".hexToBytes())
        val allOnes = ByteArray(32) { 0xFF.toByte() }
        assertTrue(verifyShare(prefix, 12345, allOnes))
        assertFalse(verifyShare(prefix, 12345, ByteArray(32)))
        // Target derived from the actual hash accepts it, and a target one below rejects it.
        val hash = hashHeader(headerWithNonce(prefix, 7))
        assertTrue(verifyShare(prefix, 7, hash))
        val below = java.math.BigInteger(1, hash).subtract(java.math.BigInteger.ONE)
        assertFalse(verifyShare(prefix, 7, bigToBytes32(below)))
    }
}
