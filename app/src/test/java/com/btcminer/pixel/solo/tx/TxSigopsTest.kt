package com.btcminer.pixel.solo.tx

import com.btcminer.pixel.solo.TxOut
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TxSigopsTest {
    private fun legacy(scriptSig: ByteArray): Tx {
        val ins = listOf(TxIn(TestTxs.confirmedPrev(1), 0, scriptSig, 0xFFFFFFFDL, emptyList()))
        return Tx.parse(Tx.serialize(2, ins, listOf(TxOut(1_000, byteArrayOf(0x51))), 0, false))
    }

    @Test
    fun p2wpkhInputCountsOneSigop() {
        // regresion L2: la clave (33 bytes de 0x02) leida como script daba 0 sigops
        val tx = TestTxs.simple(1)
        assertEquals(2, tx.inputs[0].witness.size)
        assertEquals(33, tx.inputs[0].witness[1].size)
        assertEquals(1, tx.sigopsCostUpperBound())
        val two = TestTxs.tx(listOf(TestTxs.confirmedPrev(1) to 0L, TestTxs.confirmedPrev(2) to 1L))
        assertEquals(2, two.sigopsCostUpperBound())
    }

    @Test
    fun witnessScriptIsStillScannedAndNeverBelowOne() {
        val ins = listOf(TxIn(TestTxs.confirmedPrev(1), 0, ByteArray(0), 0xFFFFFFFDL, listOf(ByteArray(71) { 1 }, byteArrayOf(0x52, 0xae.toByte()))))
        val tx = Tx.parse(Tx.serialize(2, ins, listOf(TxOut(1_000, byteArrayOf(0x51))), 0, true))
        assertEquals(20, tx.sigopsCostUpperBound())        // script de witness 2-de-?: OP_CHECKMULTISIG no preciso = 20 x1
    }

    @Test
    fun pushdata4RedeemScriptAtTheEndOfScriptSigIsCounted() {
        // 0x4e + longitud LE de 4 bytes + redeem script "OP_2 OP_CHECKMULTISIG" (2 sigops precisos x4)
        val tx = legacy(byteArrayOf(0x4e, 2, 0, 0, 0, 0x52, 0xae.toByte()))
        assertEquals(8, tx.sigopsCostUpperBound())
        // longitud que se sale del script: no es un push valido, no se cuenta nada
        assertEquals(0, legacy(byteArrayOf(0x4e, 100, 0, 0, 0, 0x52, 0xae.toByte())).sigopsCostUpperBound())
        // el recuento legacy del scriptSig continua tras un PUSHDATA4
        assertEquals(1, Tx.scriptSigops(byteArrayOf(0x4e, 1, 0, 0, 0, 0x00, 0xac.toByte()), false))
        assertTrue(legacy(byteArrayOf(0x4e, 1, 0, 0, 0, 0x00, 0xac.toByte())).sigopsCostUpperBound() >= 4)
    }
}
