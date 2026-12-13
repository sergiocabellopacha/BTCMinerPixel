package com.btcminer.pixel.solo

import com.btcminer.pixel.btc.AddressType
import com.btcminer.pixel.btc.AddressValidator
import com.btcminer.pixel.btc.Base58
import com.btcminer.pixel.btc.Bech32
import com.btcminer.pixel.btc.BtcNetwork
import com.btcminer.pixel.stratum.sha256d
import com.btcminer.pixel.util.hexToBytes
import java.io.ByteArrayOutputStream
import java.math.BigInteger

/** Una salida de transaccion: valor en satoshis y scriptPubKey. */
class TxOut(val valueSats: Long, val script: ByteArray)

/**
 * Construccion de bloques para el modo Solo propio. Por defecto "coinbase-only": sin transacciones de usuarios, sin
 * comisiones, sin compromiso de witness, serializacion legacy. Con transacciones opcionales (ver [BlockAssembly]) se
 * usan ademas las funciones de Merkle y de compromiso de witness de este objeto.
 */
object BlockBuilder {
    const val MAX_SCRIPTSIG = 100
    const val EXTRANONCE_SIZE = 8
    const val MAX_TAG = 32
    const val BLOCK_VERSION = 0x20000000
    const val MAX_FUTURE_SEC = 7200L
    private const val HALVING_INTERVAL = 210_000L
    private const val INITIAL_SUBSIDY = 5_000_000_000L

    /** Subsidio de bloque en satoshis (50 BTC, mitad cada 210000 bloques; 0 tras 64 mitades). */
    fun subsidySats(height: Long): Long {
        require(height >= 0) { "Negative height" }
        val halvings = height / HALVING_INTERVAL
        return if (halvings >= 64) 0L else INITIAL_SUBSIDY shr halvings.toInt()
    }

    /** Solo ASCII imprimible (0x20..0x7E), maximo [MAX_TAG] caracteres. */
    fun sanitizeTag(raw: String): String = raw.filter { it.code in 0x20..0x7E }.take(MAX_TAG)

    /** null si [address] sirve como pago en modo solo; si no, un mensaje de error en espanol. */
    fun addressError(address: String): String? {
        val r = AddressValidator.validate(address.trim())
        return when {
            !r.valid -> "Dirección BTC no válida. Revísala en Ajustes."
            r.network != BtcNetwork.MAINNET ->
                "Solo propio solo admite direcciones de mainnet (1…, 3…, bc1…); esta es de testnet."
            else -> null
        }
    }

    /**
     * scriptPubKey de una direccion mainnet P2PKH/P2SH/P2WPKH/P2WSH/P2TR.
     * @throws IllegalArgumentException si la direccion no es valida o no es de mainnet.
     */
    fun scriptPubKeyFor(address: String): ByteArray {
        val r = AddressValidator.validate(address)
        require(r.valid) { r.error ?: "Invalid address" }
        require(r.network == BtcNetwork.MAINNET) { "Only mainnet addresses are supported" }
        return when (r.type!!) {
            AddressType.P2PKH -> {
                val h = Base58.decodeChecked(address)!!.copyOfRange(1, 21)
                byteArrayOf(0x76, 0xa9.toByte(), 0x14) + h + byteArrayOf(0x88.toByte(), 0xac.toByte())
            }
            AddressType.P2SH -> {
                val h = Base58.decodeChecked(address)!!.copyOfRange(1, 21)
                byteArrayOf(0xa9.toByte(), 0x14) + h + byteArrayOf(0x87.toByte())
            }
            AddressType.P2WPKH, AddressType.P2WSH, AddressType.P2TR -> {
                val d = Bech32.decode(address)!!
                val version = d.data[0].toInt()
                val program = Bech32.convertBits(d.data.copyOfRange(1, d.data.size), 5, 8, false)!!
                val op = if (version == 0) 0x00 else 0x50 + version
                byteArrayOf(op.toByte(), program.size.toByte()) + program
            }
        }
    }

    /** CompactSize / varint de Bitcoin. */
    fun varint(n: Long): ByteArray = when {
        n < 0 -> throw IllegalArgumentException("Negative varint")
        n < 0xFD -> byteArrayOf(n.toByte())
        n <= 0xFFFF -> byteArrayOf(0xFD.toByte()) + le(n, 2)
        n <= 0xFFFFFFFFL -> byteArrayOf(0xFE.toByte()) + le(n, 4)
        else -> byteArrayOf(0xFF.toByte()) + le(n, 8)
    }

    private fun le(v: Long, size: Int): ByteArray = ByteArray(size) { (v ushr (8 * it)).toByte() }

    /**
     * Empuje BIP34 de la altura, igual que `CScript() << height` de Bitcoin Core: 0 -> OP_0, 1..16 -> OP_1..OP_16,
     * resto -> longitud + entero little-endian minimo con bit de signo (se anade 0x00 si el bit alto esta activo).
     */
    fun bip34Push(height: Long): ByteArray {
        require(height >= 0) { "Negative height" }
        if (height == 0L) return byteArrayOf(0x00)
        if (height in 1..16) return byteArrayOf((0x50 + height.toInt()).toByte())
        val out = ByteArrayOutputStream()
        var v = height
        while (v > 0) {
            out.write((v and 0xFF).toInt())
            v = v ushr 8
        }
        val bytes = out.toByteArray()
        val padded = if ((bytes.last().toInt() and 0x80) != 0) bytes + 0x00.toByte() else bytes
        return byteArrayOf(padded.size.toByte()) + padded
    }

    /** extranonce de 8 bytes little-endian a partir de un contador. */
    fun extranonceBytes(counter: Long): ByteArray = le(counter, EXTRANONCE_SIZE)

    /**
     * scriptSig de la coinbase: empuje BIP34 de la altura | empuje de 8 bytes de extranonce | empuje opcional de la
     * etiqueta ASCII (recortada para que el total sea <= [MAX_SCRIPTSIG]).
     */
    fun coinbaseScriptSig(height: Long, extranonce: ByteArray, tag: String): ByteArray {
        require(extranonce.size == EXTRANONCE_SIZE) { "Extranonce must be $EXTRANONCE_SIZE bytes" }
        val base = bip34Push(height) + byteArrayOf(EXTRANONCE_SIZE.toByte()) + extranonce
        require(base.size <= MAX_SCRIPTSIG) { "scriptSig too long" }
        val room = MAX_SCRIPTSIG - base.size - 1 // 1 byte de opcode de empuje
        val t = sanitizeTag(tag).take(minOf(room, MAX_TAG)).toByteArray(Charsets.US_ASCII)
        return if (t.isEmpty()) base else base + byteArrayOf(t.size.toByte()) + t
    }

    /**
     * Serializacion legacy (sin witness) de una coinbase: una entrada con prevout nulo (0xff..ff, indice 0xffffffff),
     * [scriptSig], secuencia 0xffffffff, las [outputs] dadas y locktime 0.
     */
    fun serializeCoinbase(scriptSig: ByteArray, outputs: List<TxOut>, version: Int = 2, witnessReserved: Boolean = false): ByteArray {
        val o = ByteArrayOutputStream()
        o.write(le(version.toLong() and 0xFFFFFFFFL, 4))
        if (witnessReserved) { o.write(0); o.write(1) } // marker + flag (BIP141)
        o.write(varint(1))
        o.write(ByteArray(32) { 0 }) // prevout hash nulo
        o.write(le(0xFFFFFFFFL, 4)) // prevout index
        o.write(varint(scriptSig.size.toLong()))
        o.write(scriptSig)
        o.write(le(0xFFFFFFFFL, 4)) // sequence
        o.write(varint(outputs.size.toLong()))
        for (out in outputs) {
            o.write(le(out.valueSats, 8))
            o.write(varint(out.script.size.toLong()))
            o.write(out.script)
        }
        if (witnessReserved) { o.write(1); o.write(32); o.write(ByteArray(32)) } // pila de witness: valor reservado de 32 ceros
        o.write(le(0, 4)) // locktime
        return o.toByteArray()
    }

    /** Raiz de Merkle (orden interno) de [hashes] (txids o wtxids en orden interno); un nodo impar se duplica. */
    fun merkleRoot(hashes: List<ByteArray>): ByteArray {
        require(hashes.isNotEmpty()) { "Empty merkle tree" }
        var level: List<ByteArray> = hashes
        while (level.size > 1) {
            val l = if (level.size % 2 == 1) level + level.last() else level
            level = (l.indices step 2).map { sha256d(l[it] + l[it + 1]) }
        }
        return level[0]
    }

    /**
     * Rama de Merkle de la posicion 0 (la coinbase) dado el resto de txids [others] (orden interno): los hermanos que
     * hay que combinar con el txid de la coinbase. Permite recalcular la raiz por hilo con log2(n) hashes.
     */
    fun merkleBranch(others: List<ByteArray>): List<ByteArray> {
        val branch = ArrayList<ByteArray>()
        var level: List<ByteArray> = listOf(ByteArray(32)) + others // el hueco 0 nunca afecta a los hermanos necesarios
        while (level.size > 1) {
            branch.add(level[1])
            val l = if (level.size % 2 == 1) level + level.last() else level
            level = (l.indices step 2).map { sha256d(l[it] + l[it + 1]) }
        }
        return branch
    }

    /** Raiz de Merkle a partir del txid de la coinbase y su [branch] (ver [merkleBranch]). */
    fun merkleRootFromBranch(coinbaseTxid: ByteArray, branch: List<ByteArray>): ByteArray {
        var h = coinbaseTxid
        for (b in branch) h = sha256d(h + b)
        return h
    }

    /** scriptPubKey del compromiso de witness (BIP141): OP_RETURN 0x24 aa21a9ed || sha256d(raiz witness || 32 ceros). */
    fun witnessCommitmentScript(witnessRoot: ByteArray): ByteArray =
        byteArrayOf(0x6a, 0x24, 0xaa.toByte(), 0x21, 0xa9.toByte(), 0xed.toByte()) + sha256d(witnessRoot + ByteArray(32))

    /** Raiz de witness: wtxid de la coinbase = 32 ceros, seguida de los [wtxids] (orden interno) del resto. */
    fun witnessMerkleRoot(wtxids: List<ByteArray>): ByteArray = merkleRoot(listOf(ByteArray(32)) + wtxids)

    /** Coinbase completa: subsidio de [height] a [scriptPubKey], sin comisiones. */
    fun buildCoinbase(height: Long, extranonce: ByteArray, tag: String, scriptPubKey: ByteArray): ByteArray =
        serializeCoinbase(coinbaseScriptSig(height, extranonce, tag), listOf(TxOut(subsidySats(height), scriptPubKey)))

    /** txid en orden interno (el hash crudo, no invertido). */
    fun txid(serialized: ByteArray): ByteArray = sha256d(serialized)

    /**
     * Tiempo del bloque: max(ahora, MTP+1). null si eso supera ahora + 2 h (el reloj del dispositivo va muy por detras del
     * MTP de la red): un bloque con ese tiempo seria rechazado por futuro, y recortarlo dejaria time <= MTP (invalido).
     */
    fun blockTime(nowSec: Long, medianTimePast: Long, peerOffsetSec: Long? = null): Long? {
        // reloj local adelantado respecto a los pares (> 10 min): max(MTP+1, min(ahora, hora de los pares))
        val base = if (peerOffsetSec != null && peerOffsetSec < -CLOCK_CAP_SEC) minOf(nowSec, nowSec + peerOffsetSec) else nowSec
        val t = maxOf(base, medianTimePast + 1)
        return if (t > nowSec + MAX_FUTURE_SEC) null else t
    }

    /** Desfase (reloj local adelantado) a partir del cual la hora de la cabecera se recorta a la de los pares (10 min). */
    const val CLOCK_CAP_SEC = 600L
    /** Reloj local adelantado respecto a la mediana de los pares: a partir de 2 h - 15 min se arriesgan bloques rechazados. */
    const val CLOCK_FAST_SEC = 7200L - 900L
    /** Pares con hora conocida necesarios para fiarse de su mediana. */
    const val CLOCK_MIN_PEERS = 3

    /** Mediana verdadera (media de los dos centrales si hay un numero par); null si hay menos de [minCount] valores. */
    fun medianOffset(offsets: List<Long>, minCount: Int = CLOCK_MIN_PEERS): Long? {
        if (offsets.size < minCount || offsets.isEmpty()) return null
        val o = offsets.sorted()
        val n = o.size
        return if (n % 2 == 1) o[n / 2] else (o[n / 2 - 1] + o[n / 2]) / 2
    }

    /** Holgura sobre las 2 h antes de sospechar de un reloj adelantado respecto al ultimo bloque. */
    const val CLOCK_SLACK_SEC = 3600L
    /** Desfase maximo tolerado entre el reloj local y la mediana de las marcas de tiempo de los pares (70 min). */
    const val CLOCK_PEER_TOLERANCE_SEC = 4200L

    /**
     * Comprobacion de cordura del reloj: si el ahora local supera el tiempo del ultimo bloque en mas de 2 h + holgura Y la
     * mediana de las marcas de tiempo de los pares ([peerOffsetSec] = hora del par - hora local, null si no hay datos)
     * difiere en mas de 70 min, el reloj no es de fiar y no se mina. null = todo bien.
     */
    fun clockProblem(nowSec: Long, tipTimeSec: Long, peerOffsetSec: Long?, offsetPeers: Int = CLOCK_MIN_PEERS): String? {
        // reloj adelantado ~2-3 h: se detecta con la sola mediana de los pares, sea cual sea la edad del ultimo bloque
        if (peerOffsetSec != null && offsetPeers >= CLOCK_MIN_PEERS && peerOffsetSec < -CLOCK_FAST_SEC)
            return "Reloj del dispositivo incoherente (adelantado ${kotlin.math.abs(peerOffsetSec) / 60} min respecto a los pares)"
        if (nowSec <= tipTimeSec + MAX_FUTURE_SEC + CLOCK_SLACK_SEC) return null
        val off = peerOffsetSec ?: return null
        if (kotlin.math.abs(off) <= CLOCK_PEER_TOLERANCE_SEC) return null
        return "Reloj del dispositivo incoherente (desfase de ${kotlin.math.abs(off) / 60} min respecto a los pares)"
    }

    /** Hash de bloque en orden de visualizacion (hex de 64 caracteres) -> bytes en orden interno (cabecera). */
    fun displayHexToInternal(hashHex: String): ByteArray {
        val raw = hashHex.hexToBytes()
        require(raw.size == 32) { "Hash must be 32 bytes" }
        return raw.reversedArray()
    }

    /** Los 76 primeros bytes de la cabecera (todo salvo el nonce), little-endian. */
    fun headerPrefix76(version: Int, prevHashInternal: ByteArray, merkleRootInternal: ByteArray, timeSec: Long, nbits: Long): ByteArray {
        require(prevHashInternal.size == 32 && merkleRootInternal.size == 32) { "Hashes must be 32 bytes" }
        return le(version.toLong() and 0xFFFFFFFFL, 4) + prevHashInternal + merkleRootInternal +
            le(timeSec and 0xFFFFFFFFL, 4) + le(nbits and 0xFFFFFFFFL, 4)
    }

    /** Objetivo de la codificacion compacta [nbits]. @throws IllegalArgumentException si es negativo, cero o desborda 256 bits. */
    fun compactToTarget(nbits: Long): BigInteger {
        val exp = ((nbits ushr 24) and 0xFF).toInt()
        val mant = nbits and 0x7FFFFF
        require((nbits and 0x800000L) == 0L) { "Negative compact target" }
        val t = if (exp <= 3) BigInteger.valueOf(mant ushr (8 * (3 - exp))) else BigInteger.valueOf(mant).shiftLeft(8 * (exp - 3))
        require(t.signum() > 0 && t.bitLength() <= 256) { "Invalid compact target" }
        return t
    }

    /** Objetivo de red como 32 bytes big-endian (el formato que espera el motor nativo). */
    fun targetBytes(nbits: Long): ByteArray {
        val raw = compactToTarget(nbits).toByteArray()
        val out = ByteArray(32)
        val src = if (raw.size > 32) raw.size - 32 else 0
        System.arraycopy(raw, src, out, 32 - (raw.size - src), raw.size - src)
        return out
    }

    /** Bloque completo: cabecera de 80 bytes | varint(1) | coinbase. */
    fun serializeBlock(header80: ByteArray, coinbase: ByteArray): ByteArray {
        require(header80.size == 80) { "Header must be 80 bytes" }
        return header80 + varint(1) + coinbase
    }
}
