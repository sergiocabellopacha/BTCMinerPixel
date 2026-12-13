package com.btcminer.pixel.solo

import com.btcminer.pixel.stratum.sha256d
import com.btcminer.pixel.util.hexToBytes
import com.btcminer.pixel.util.toHex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BlockBuilderTest {
    @Test
    fun genesisCoinbaseTxid() {
        val text = "The Times 03/Jan/2009 Chancellor on brink of second bailout for banks"
        val scriptSig = "04ffff001d0104".hexToBytes() + byteArrayOf(text.length.toByte()) + text.toByteArray(Charsets.US_ASCII)
        val pubkey = "04678afdb0fe5548271967f1a67130b7105cd6a828e03909a67962e0ea1f61deb649f6bc3f4cef38c4f35504e51ec112de5c384df7ba0b8d578a4c702b6bf11d5f"
        val script = byteArrayOf(0x41) + pubkey.hexToBytes() + byteArrayOf(0xac.toByte())
        val tx = BlockBuilder.serializeCoinbase(scriptSig, listOf(TxOut(5_000_000_000L, script)), version = 1)
        assertEquals(204, tx.size)
        assertEquals(
            "4a5e1e4baab89f3a32518a88c31bc87f618f76673e2cc77ab2127b7afdeda33b",
            sha256d(tx).reversedArray().toHex(),
        )
    }

    @Test
    fun bip34HeightPush() {
        assertEquals("51", BlockBuilder.bip34Push(1).toHex()) // OP_1, como CScript() << 1
        assertEquals("60", BlockBuilder.bip34Push(16).toHex())
        assertEquals("0111", BlockBuilder.bip34Push(17).toHex())
        assertEquals("017f", BlockBuilder.bip34Push(127).toHex())
        assertEquals("028000", BlockBuilder.bip34Push(128).toHex())
        assertEquals("02ff00", BlockBuilder.bip34Push(255).toHex())
        assertEquals("020001", BlockBuilder.bip34Push(256).toHex())
        assertEquals("0340d10c", BlockBuilder.bip34Push(840000).toHex())
    }

    @Test
    fun subsidy() {
        assertEquals(5_000_000_000L, BlockBuilder.subsidySats(0))
        assertEquals(5_000_000_000L, BlockBuilder.subsidySats(209_999))
        assertEquals(2_500_000_000L, BlockBuilder.subsidySats(210_000))
        assertEquals(312_500_000L, BlockBuilder.subsidySats(840_000))
        assertEquals(156_250_000L, BlockBuilder.subsidySats(1_050_000))
        assertEquals(1L, BlockBuilder.subsidySats(6_929_999))
        assertEquals(0L, BlockBuilder.subsidySats(6_930_000))
        assertEquals(0L, BlockBuilder.subsidySats(13_440_000))
    }

    @Test
    fun scriptPubKeys() {
        assertEquals("76a91462e907b15cbf27d5425399ebf6f0fb50ebb88f1888ac", BlockBuilder.scriptPubKeyFor("1A1zP1eP5QGefi2DMPTfTL5SLmv7DivfNa").toHex())
        assertEquals("a914b472a266d0bd89c13706a4132ccfb16f7c3b9fcb87", BlockBuilder.scriptPubKeyFor("3J98t1WpEZ73CNmQviecrnyiWrnqRhWNLy").toHex())
        assertEquals("0014e8df018c7e326cc253faac7e46cdc51e68542c42", BlockBuilder.scriptPubKeyFor("bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq").toHex())
        assertEquals(
            "00201863143c14c5166804bd19203356da136c985678cd4d27a1b8c6329604903262",
            BlockBuilder.scriptPubKeyFor("bc1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3qccfmv3").toHex(),
        )
        assertEquals(
            "512079be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798",
            BlockBuilder.scriptPubKeyFor("bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqzk5jj0").toHex(),
        )
    }

    @Test
    fun testnetAndInvalidRejected() {
        for (a in listOf("tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx", "mipcBbFg9gMiCh81Kj8tqqdgoZub1ZJRfn", "garbage", "")) {
            try {
                BlockBuilder.scriptPubKeyFor(a)
                fail("should reject $a")
            } catch (e: IllegalArgumentException) {
            }
            assertNotNull(BlockBuilder.addressError(a))
        }
        assertNull(BlockBuilder.addressError("bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq"))
    }

    @Test
    fun tagSanitizeAndScriptSigLimits() {
        assertEquals("abc", BlockBuilder.sanitizeTag("aéb\nc"))
        assertEquals(32, BlockBuilder.sanitizeTag("x".repeat(100)).length)
        val en = BlockBuilder.extranonceBytes(0x0102)
        assertEquals("0201000000000000", en.toHex())
        val sig = BlockBuilder.coinbaseScriptSig(840_000, en, "hola")
        assertEquals("0340d10c" + "08" + en.toHex() + "04" + "686f6c61", sig.toHex())
        assertTrue(BlockBuilder.coinbaseScriptSig(840_000, en, "").size < sig.size)
        assertTrue(BlockBuilder.coinbaseScriptSig(840_000, en, "y".repeat(500)).size <= BlockBuilder.MAX_SCRIPTSIG)
    }

    @Test
    fun compactTargets() {
        assertEquals(
            "00000000ffff0000000000000000000000000000000000000000000000000000",
            BlockBuilder.targetBytes(0x1d00ffff).toHex(),
        )
        assertEquals(
            "7fffff0000000000000000000000000000000000000000000000000000000000",
            BlockBuilder.targetBytes(0x207fffff).toHex(),
        )
        try { BlockBuilder.compactToTarget(0x1d800000); fail() } catch (e: IllegalArgumentException) {}
        try { BlockBuilder.compactToTarget(0); fail() } catch (e: IllegalArgumentException) {}
    }

    @Test
    fun blockTimeRules() {
        assertEquals(1000L, BlockBuilder.blockTime(1000, 500))
        assertEquals(1501L, BlockBuilder.blockTime(1000, 1500))
        assertEquals(8200L, BlockBuilder.blockTime(1000, 8199))   // MTP+1 == ahora + 2 h: aun valido
        assertNull(BlockBuilder.blockTime(1000, 8200))            // regresion L1: antes se recortaba y quedaba time <= MTP
        assertNull(BlockBuilder.blockTime(1000, 99_999))
    }

    @Test
    fun clockSanityCheck() {
        val tipTime = 1_700_000_000L
        val late = tipTime + 7200 + 3600 + 1
        assertNull(BlockBuilder.clockProblem(tipTime + 600, tipTime, -20_000, offsetPeers = 2))  // reloj coherente con el ultimo bloque
        assertNull(BlockBuilder.clockProblem(late, tipTime, null))                      // sin datos de pares: no se decide
        assertNull(BlockBuilder.clockProblem(late, tipTime, 4_200))                     // los pares coinciden (<= 70 min)
        assertNull(BlockBuilder.clockProblem(late, tipTime, -4_200))
        assertNotNull(BlockBuilder.clockProblem(late, tipTime, -10_800))                // reloj 3 h adelantado
        assertNotNull(BlockBuilder.clockProblem(late, tipTime, 4_201))
        assertTrue(BlockBuilder.clockProblem(late, tipTime, -10_800)!!.startsWith("Reloj del dispositivo incoherente"))
        assertNull(BlockBuilder.clockProblem(tipTime + 10_800, tipTime, -10_800, offsetPeers = 2)) // aun dentro de 2 h + holgura
    }

    @Test
    fun clockFastByTwoToThreeHoursIsDetectedRegardlessOfTipAge() {
        val tipTime = 1_700_000_000L
        val now = tipTime + 600                                                          // ultimo bloque reciente
        assertNotNull(BlockBuilder.clockProblem(now, tipTime, -6_301, offsetPeers = 3))   // ~1 h 45 min adelantado
        assertNotNull(BlockBuilder.clockProblem(now, tipTime, -9_000, offsetPeers = 5))
        assertNull(BlockBuilder.clockProblem(now, tipTime, -6_300, offsetPeers = 3))
        assertNull(BlockBuilder.clockProblem(now, tipTime, -9_000, offsetPeers = 2))      // hacen falta >= 3 pares
        assertNull(BlockBuilder.clockProblem(now, tipTime, 9_000, offsetPeers = 3))       // reloj atrasado: no es este caso
    }

    @Test
    fun medianOffsetIsATrueMedianWithAtLeastThreePeers() {
        assertNull(BlockBuilder.medianOffset(listOf(-100L, -200L)))
        assertEquals(-200L, BlockBuilder.medianOffset(listOf(-300L, -100L, -200L)))
        assertEquals(-150L, BlockBuilder.medianOffset(listOf(-100L, -300L, -200L, 0L)))   // (-200 + -100) / 2
        assertEquals(-150L, BlockBuilder.medianOffset(listOf(-100L, -200L), minCount = 2))
    }

    @Test
    fun headerTimeIsCappedToPeerTimeWhenClockIsAhead() {
        assertEquals(10_000L, BlockBuilder.blockTime(10_000, 5_000, null))
        assertEquals(10_000L, BlockBuilder.blockTime(10_000, 5_000, -600))                // <= 10 min: sin recorte
        assertEquals(10_000L, BlockBuilder.blockTime(10_000, 5_000, 500))
        assertEquals(8_000L, BlockBuilder.blockTime(10_000, 5_000, -2_000))               // min(now, now + offset)
        assertEquals(8_501L, BlockBuilder.blockTime(10_000, 8_500, -2_000))               // nunca por debajo de MTP+1
    }
}
