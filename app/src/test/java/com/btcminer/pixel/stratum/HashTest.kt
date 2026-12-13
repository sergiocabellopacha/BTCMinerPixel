package com.btcminer.pixel.stratum

import com.btcminer.pixel.util.toHex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class HashTest {
    /** Mainnet genesis header, assembled independently of JobBuilder. */
    private fun genesisPrefix(): ByteArray {
        val merkleDisplay = "4a5e1e4baab89f3a32518a88c31bc87f618f76673e2cc77ab2127b7afdeda33b"
        val merkleInternal = merkleDisplay.chunked(2).map { it.toInt(16).toByte() }.reversed().toByteArray()
        val bb = ByteBuffer.allocate(76).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(1)
        bb.put(ByteArray(32))
        bb.put(merkleInternal)
        bb.putInt(1231006505)
        bb.putInt(0x1d00ffff)
        return bb.array()
    }

    @Test
    fun genesisBlockHash() {
        val header = headerWithNonce(genesisPrefix(), 2083236893)
        assertEquals(80, header.size)
        assertEquals(
            "000000000019d6689c085ae165831e934ff763ae46a2a6c172b3f1b60a8ce26f",
            hashHeader(header).toHex(),
        )
    }

    @Test
    fun genesisNonceHex() {
        assertEquals("7c2bac1d", JobBuilder.nonceToHex(2083236893))
    }

    @Test
    fun genesisSatisfiesItsOwnTarget() {
        // Genesis nbits 0x1d00ffff == difficulty 1.
        val target = shareTarget(1.0)
        assertTrue(verifyShare(genesisPrefix(), 2083236893, target))
        assertFalse(verifyShare(genesisPrefix(), 2083236894, target))
    }

    @Test
    fun genesisDifficultyIsAboutOne() {
        val d = difficultyOfHash(hashHeader(headerWithNonce(genesisPrefix(), 2083236893)))
        // 0xFFFF0000 / 0x0019d668 is about 2536 (hash has 10 leading zero hex digits).
        assertTrue("difficulty $d", d > 2500.0 && d < 2600.0)
    }

    @Test
    fun sha256dOfEmpty() {
        assertEquals(
            "5df6e0e2761359d30a8275058e299fcc0381534545f55cf43e41983f5d4c9456",
            sha256d(ByteArray(0)).toHex(),
        )
    }
}
