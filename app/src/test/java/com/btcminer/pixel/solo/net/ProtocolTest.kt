package com.btcminer.pixel.solo.net

import com.btcminer.pixel.util.hexToBytes
import com.btcminer.pixel.util.toHex
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.math.BigInteger


class ProtocolTest {
    private val genesisHex =
        "0100000000000000000000000000000000000000000000000000000000000000000000003ba3edfd7a7b12b27ac72c3e67768f617fc81bc3888a51323a9fb8aa4b1e5e4a29ab5f49ffff001d1dac2b7c"
    private val genesisHash = "000000000019d6689c085ae165831e934ff763ae46a2a6c172b3f1b60a8ce26f"

    @Test
    fun genesisHeader() {
        val h = BlockHeader(genesisHex.hexToBytes())
        assertEquals(genesisHash, h.hashHex)
        assertEquals("0".repeat(64), h.prevHashHex)
        assertEquals(0x1d00ffffL, h.nbits)
        assertEquals(1231006505L, h.timeSec)
        assertEquals(1, h.version)
        assertEquals(2083236893L, h.nonce)
        assertTrue(h.hasValidPow())
        // tamper nonce -> PoW fails
        val bad = h.raw.copyOf().also { it[76] = (it[76] + 1).toByte() }
        assertFalse(BlockHeader(bad).hasValidPow())
    }

    @Test
    fun powRejectsTargetEasierThanLimit() {
        val easy = BlockHeader.build(1, "0".repeat(64), ByteArray(32), 1, 0x207fffffL, 0)
        assertFalse(easy.hasValidPow())
    }

    @Test
    fun compactConversions() {
        assertEquals(BigInteger.valueOf(0xFFFF).shiftLeft(208), Pow.compactToTarget(0x1d00ffffL))
        assertEquals(0x1d00ffffL, Pow.targetToCompact(Pow.POW_LIMIT))
        val t = BigInteger.valueOf(0x0404cb).shiftLeft(8 * (0x1b - 3))
        assertEquals(t, Pow.compactToTarget(0x1b0404cbL))
        assertEquals(0x1b0404cbL, Pow.targetToCompact(t))
        assertNull(Pow.compactToTarget(0x04923456L)) // negative
        assertNull(Pow.compactToTarget(0x00000000L)) // zero
        assertNull(Pow.compactToTarget(0xff123456L)) // overflow
        assertEquals(BigInteger.valueOf(0x12), Pow.compactToTarget(0x01123456L))
        // mantissa top bit must not be set after encoding
        assertEquals(0x02008000L, Pow.targetToCompact(BigInteger.valueOf(0x80)))
    }

    @Test
    fun retargetVectors() {
        // Real mainnet: block 32256 (nbits 0x1d00d86a); period start 30240 time 1261130161, end 32255 time 1262152739
        assertEquals(0x1d00d86aL, Pow.retarget(0x1d00ffffL, 1261130161L, 1262152739L))
        // exact two weeks -> unchanged
        assertEquals(0x1b0404cbL, Pow.retarget(0x1b0404cbL, 1000, 1000 + Pow.TARGET_TIMESPAN))
        // slower than 4x -> clamped, capped at the pow limit for genesis difficulty
        assertEquals(0x1d00ffffL, Pow.retarget(0x1d00ffffL, 0, Pow.TARGET_TIMESPAN * 10))
        // faster than 1/4 -> clamped to a quarter of the target
        assertEquals(0x1c3fffc0L, Pow.retarget(0x1d00ffffL, 0, 1))
        // slower 4x on a harder target is exactly x4
        assertEquals(0x1b10132cL, Pow.retarget(0x1b0404cbL, 0, Pow.TARGET_TIMESPAN * 4))
        assertEquals(0L, Pow.retarget(0L, 0, 1))
    }

    @Test
    fun verackFraming() {
        val enc = Wire.encode("verack", ByteArray(0))
        assertEquals("f9beb4d976657261636b000000000000000000005df6e0e2", enc.toHex())
        val m = Wire.read(ByteArrayInputStream(enc))
        assertEquals("verack", m.command)
        assertEquals(0, m.payload.size)
    }

    @Test
    fun framingRoundTripAndErrors() {
        val payload = ByteArray(8) { it.toByte() }
        val m = Wire.read(ByteArrayInputStream(Wire.encode("ping", payload)))
        assertEquals("ping", m.command)
        assertArrayEquals(payload, m.payload)

        val corrupt = Wire.encode("ping", payload).also { it[25] = 99 }
        try { Wire.read(ByteArrayInputStream(corrupt)); fail() } catch (e: ProtocolException) { }
        val badMagic = Wire.encode("ping", payload).also { it[0] = 0 }
        try { Wire.read(ByteArrayInputStream(badMagic)); fail() } catch (e: ProtocolException) { }
        // oversized length field
        val big = Wire.encode("ping", payload)
        big[16] = 0xff.toByte(); big[17] = 0xff.toByte(); big[18] = 0xff.toByte(); big[19] = 0x7f
        try { Wire.read(ByteArrayInputStream(big)); fail() } catch (e: ProtocolException) { }
        // uninteresting commands are skipped without verifying/buffering, stream stays aligned
        val two = Wire.encode("addr", ByteArray(1000)) + Wire.encode("pong", payload)
        val ins = ByteArrayInputStream(two)
        val a = Wire.read(ins)
        assertEquals("addr", a.command); assertEquals(0, a.payload.size)
        assertEquals("pong", Wire.read(ins).command)
    }

    @Test
    fun versionRoundTrip() {
        val p = Wire.versionPayload(startHeight = 123456, nonce = 42L, timeSec = 1700000000L)
        val v = Wire.parseVersion(p)
        assertEquals(70016, v.protocol)
        assertEquals(0L, v.services)
        assertEquals("/btcminer:0.1/", v.userAgent)
        assertEquals(123456, v.startHeight)
        assertEquals(0, p.last().toInt()) // relay=false
    }

    @Test
    fun getheadersAndHeadersAndInv() {
        val loc = listOf(ByteArray(32) { 1 }, ByteArray(32) { 2 })
        val gh = Wire.getHeadersPayload(loc)
        assertEquals(4 + 1 + 64 + 32, gh.size)
        assertEquals(2, gh[4].toInt())

        val g = BlockHeader(genesisHex.hexToBytes())
        val hs = Wire.parseHeaders(Wire.headersPayload(listOf(g, g)))
        assertEquals(2, hs.size)
        assertEquals(genesisHash, hs[1].hashHex)
        try { Wire.parseHeaders(Wire.headersPayload(listOf(g)).copyOf(50)); fail() } catch (e: ProtocolException) { }

        val inv = Wire.parseInv(Wire.invPayload(listOf(InvItem(2, ByteArray(32) { 7 }))))
        assertEquals(1, inv.size); assertEquals(2L, inv[0].type)
    }

    @Test
    fun blockMessageRoundTrip() {
        val g = genesisHex.hexToBytes() + byteArrayOf(0) // 81 bytes dummy "block"
        val enc = Wire.encode("block", g)
        val m = Wire.read(ByteArrayInputStream(enc))
        assertEquals("block", m.command) // skipped (not processed), but framing stays valid
    }

    /** Cabecera de mensaje con longitud declarada [len] pero sin payload: solo sirve para los casos que se rechazan antes de leerlo. */
    private fun headerOnly(cmd: String, len: Long): ByteArray {
        val h = ByteArray(24)
        System.arraycopy(Wire.MAGIC, 0, h, 0, 4)
        cmd.toByteArray().copyInto(h, 4)
        for (i in 0..3) h[16 + i] = (len ushr (8 * i)).toByte()
        return h
    }

    private fun assertViolation(cmd: String, len: Long) {
        try { Wire.read(ByteArrayInputStream(headerOnly(cmd, len))); fail("$cmd $len deberia desconectar") } catch (e: ProtocolException) { }
    }

    @Test
    fun perCommandPayloadLimitsAreEnforcedBeforeAllocating() {
        assertViolation("version", 1025)
        assertViolation("verack", 1)
        assertViolation("sendheaders", 1)
        assertViolation("ping", 9)
        assertViolation("pong", 9)
        assertViolation("feefilter", 9)
        assertViolation("headers", 2000L * 81 + 10)
        assertViolation("inv", 50_000L * 36 + 10)
        assertViolation("getdata", 50_000L * 36 + 10)
        // justo en el limite se acepta
        assertEquals(2000 * 81 + 9, Wire.read(ByteArrayInputStream(Wire.encode("headers", ByteArray(2000 * 81 + 9)))).payload.size)
        assertEquals(1024, Wire.read(ByteArrayInputStream(Wire.encode("version", ByteArray(1024)))).payload.size)
    }

    @Test
    fun blockAndUnknownMessagesAreStreamedAwayWithoutBuffering() {
        val big = Wire.encode("block", ByteArray(3_000_000)) + Wire.encode("whatever", ByteArray(2_000_000)) + Wire.encode("pong", ByteArray(8))
        val ins = ByteArrayInputStream(big)
        val a = Wire.read(ins); assertEquals("block", a.command); assertEquals(0, a.payload.size)
        val b = Wire.read(ins); assertEquals("whatever", b.command); assertEquals(0, b.payload.size)
        assertEquals("pong", Wire.read(ins).command)
        assertEquals(0, ins.available())
    }

    @Test
    fun versionCarriesThePeerTimestamp() {
        assertEquals(1_700_000_000L, Wire.parseVersion(Wire.versionPayload(1, 2, 1_700_000_000L)).timeSec)
    }
}
