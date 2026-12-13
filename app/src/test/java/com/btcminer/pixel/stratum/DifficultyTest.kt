package com.btcminer.pixel.stratum

import com.btcminer.pixel.util.toHex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

class DifficultyTest {
    @Test
    fun diff1Target() {
        assertEquals(
            "00000000ffff0000000000000000000000000000000000000000000000000000",
            shareTarget(1.0).toHex(),
        )
    }

    @Test
    fun diff2HalvesTarget() {
        val t1 = BigInteger(1, shareTarget(1.0))
        val t2 = BigInteger(1, shareTarget(2.0))
        assertEquals(t1.shiftRight(1), t2)
        assertEquals(
            "000000007fff8000000000000000000000000000000000000000000000000000",
            shareTarget(2.0).toHex(),
        )
    }

    @Test
    fun fractionalDifficultyRaisesTarget() {
        val t = BigInteger(1, shareTarget(0.5))
        assertEquals(BigInteger(1, shareTarget(1.0)).shiftLeft(1), t)
        assertEquals(32, shareTarget(0.0001).size)
    }

    @Test
    fun hugeTargetIsClamped() {
        assertEquals("ff".repeat(32), shareTarget(1e-300).toHex())
    }

    @Test(expected = IllegalArgumentException::class)
    fun zeroDifficultyRejected() {
        shareTarget(0.0)
    }

    @Test
    fun difficultyOfHashRoundTrip() {
        val h = shareTarget(1.0)
        assertEquals(1.0, difficultyOfHash(h), 1e-9)
        assertEquals(4.0, difficultyOfHash(shareTarget(4.0)), 1e-6)
        assertTrue(difficultyOfHash(ByteArray(32)).isInfinite())
    }
}
