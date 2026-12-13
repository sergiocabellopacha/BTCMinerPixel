package com.btcminer.pixel.solo

import com.btcminer.pixel.data.EventLog
import com.btcminer.pixel.nativebridge.NativeMiner
import com.btcminer.pixel.solo.net.ChainTip
import com.btcminer.pixel.solo.net.SoloNetStatus
import com.btcminer.pixel.solo.net.TipSource
import com.btcminer.pixel.solo.tx.BlockAssembly
import com.btcminer.pixel.solo.tx.TxManager
import com.btcminer.pixel.solo.tx.TxSelection
import com.btcminer.pixel.stratum.DIFF1_TARGET
import com.btcminer.pixel.stratum.JobBuilder
import com.btcminer.pixel.stratum.hashHeader
import com.btcminer.pixel.stratum.sha256d
import com.btcminer.pixel.stratum.headerWithNonce
import com.btcminer.pixel.stratum.verifyShare
import com.btcminer.pixel.util.toHex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Parte del motor nativo que usa el modo solo (abstraida para poder probar la logica sin JNI). */
interface SoloEngine {
    fun setJob(generation: Long, headers: ByteArray, shareTarget: ByteArray)
    fun setThreadHeader(thread: Int, generation: Long, header76: ByteArray)
    fun pollShares(): LongArray
    fun exhaustedMask(): Long
}

object NativeSoloEngine : SoloEngine {
    override fun setJob(generation: Long, headers: ByteArray, shareTarget: ByteArray) = NativeMiner.setJob(generation, headers, shareTarget)
    override fun setThreadHeader(thread: Int, generation: Long, header76: ByteArray) = NativeMiner.setThreadHeader(thread, generation, header76)
    override fun pollShares(): LongArray = NativeMiner.pollShares()
    override fun exhaustedMask(): Long = NativeMiner.exhaustedMask()
}

/** Bloque encontrado (hash en orden de visualizacion). */
data class FoundBlock(val height: Long, val hashHex: String)

/**
 * Orquesta el minado solo propio sobre un [TipSource] y un [SoloEngine].
 *
 * Hilos: todo el estado mutable se toca solo desde el contexto de [scope] (el servicio pasa un ambito de un unico
 * hilo) y desde [poll], que el servicio llama en ese mismo hilo. [ready]/[stateText] son @Volatile para lecturas externas.
 *
 * Con [txs] (opcion "incluir transacciones del mempool") el bloque puede llevar transacciones verificadas; se reconstruye
 * el trabajo en cada tip nuevo (siempre sin txs hasta verificarlas para ese tip) y, como maximo cada [minRebuildMs],
 * cuando la seleccion cambia de forma material. Sin [txs] el comportamiento es el de solo coinbase.
 */
class SoloSession(
    private val scope: CoroutineScope,
    private val tips: TipSource,
    private val engine: SoloEngine,
    address: String,
    tag: String,
    private val threads: Int,
    private val nowSec: () -> Long = { System.currentTimeMillis() / 1000 },
    private val minPeers: Int = MIN_PEERS,
    private val onBlockFound: (FoundBlock) -> Unit = {},
    private val txs: TxManager? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val txIntervalMs: Long = TX_INTERVAL_MS,
    private val minRebuildMs: Long = MIN_REBUILD_MS,
    private val submitRetryMs: Long = SUBMIT_RETRY_MS,
    private val submitRepeatMs: Long = SUBMIT_REPEAT_MS,
    /** Persistencia del bloque encontrado (se llama una vez, antes del primer envio, con el bloque serializado). */
    private val foundBlockSink: (FoundBlock, ByteArray) -> Unit = { _, _ -> },
) {
    /** [assembly]/[cb] solo existen en trabajos con txs; [tipHash] = tip sobre el que se construyo. */
    private class Assignment(
        val prefix: ByteArray,
        val coinbase: ByteArray,
        val assembly: BlockAssembly?,
        val cb: BlockAssembly.Coinbase?,
        val tipHash: String,
    )

    private val scriptPubKey = BlockBuilder.scriptPubKeyFor(address)
    private val tag = BlockBuilder.sanitizeTag(tag)

    private var tip: ChainTip? = null
    private var status: SoloNetStatus? = null
    private var builtFor: ChainTip? = null
    private var generation = 0L
    private var nextExtranonce = 0L
    private var jobTarget: ByteArray? = null
    private var jobHeight = 0L
    private var jobTime = 0L
    private var jobNbits = 0L
    private var jobPrev: ByteArray = ByteArray(32)
    @Volatile private var jobTipHash = ""
    private val assignments = HashMap<Long, Assignment>()
    private var lastState = ""
    private var jobAssembly: BlockAssembly? = null
    private var jobSelection: TxSelection = TxSelection.empty()
    private var lastBuildMs = 0L

    /** true si hay un job vigente y se cumple la condicion de minado. */
    @Volatile var ready: Boolean = false
        private set
    @Volatile var stateText: String = "Esperando red…"
        private set
    @Volatile var blocksFound: Int = 0
        private set
    @Volatile var lastBlockHash: String? = null
        private set
    @Volatile var networkDifficulty: Double = 0.0
        private set
    @Volatile var lastStatus: SoloNetStatus? = null
        private set
    /** Momento (reloj de la sesion) desde el que se mina la altura actual; 0 si no se esta minando. */
    @Volatile var miningSinceMs: Long = 0L
        private set
    private var miningHeight = -1L
    @Volatile private var stopped = false

    // ---- modo con transacciones (todo 0 si esta desactivado) ----
    /** true si el modo con transacciones esta activo. */
    val txEnabled: Boolean get() = txs != null
    /** Txs en el pool en memoria. */
    val txPoolSize: Int get() = txs?.pool?.size ?: 0
    /** Txs del pool verificadas para el tip actual. */
    val txVerified: Int get() = txs?.verifiedCount ?: 0
    /** Txs incluidas en el trabajo actual. */
    @Volatile var txIncluded: Int = 0
        private set
    /** Peso (WU) de las txs del trabajo actual, sin la coinbase. */
    @Volatile var txWeight: Long = 0
        private set
    /** Comisiones reclamadas en la coinbase del trabajo actual, en sats. */
    @Volatile var txFeesSats: Long = 0
        private set

    /** Empieza a recoger tip y estado del [TipSource] (que debe arrancarse por separado con start()). */
    fun start() {
        stopped = false
        scope.launch { tips.tip.collect { onTip(it) } }
        scope.launch { tips.status.collect { onStatus(it) } }
        if (txs != null) {
            scope.launch {
                while (true) {
                    delay(txIntervalMs)
                    try {
                        txRefresh()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        EventLog.warn("Solo: error en el ciclo de transacciones: ${e.message ?: e.javaClass.simpleName}")
                    }
                }
            }
        }
    }

    /**
     * Un ciclo del modo con txs: evicta las confirmadas del tip actual, verifica un lote y reconstruye el trabajo si la
     * seleccion cambio de forma material (con un minimo de [minRebuildMs] desde la ultima construccion).
     */
    suspend fun txRefresh() {
        val m = txs ?: return
        val t = tip ?: return
        if (!ready || builtFor != t) return
        m.setTip(t)
        m.evictConfirmed(t)
        m.verifyBatch(t)
        if (tip != t || builtFor != t) return // tip nuevo durante las esperas
        val sel = m.select(t)
        val cur = jobSelection.ids
        val added = sel.ids.count { it !in cur }
        val removed = cur.count { it !in sel.ids }
        val material = removed > 0 || added >= MATERIAL_ADDED || (cur.isEmpty() && sel.txs.isNotEmpty())
        if (material && clockMs() - lastBuildMs >= minRebuildMs) {
            EventLog.info("Solo: seleccion de txs cambiada (+$added -$removed), reconstruyendo trabajo")
            rebuild()
        }
    }

    fun onTip(t: ChainTip?) {
        tip = t
        refresh()
    }

    fun onStatus(s: SoloNetStatus) {
        status = s
        lastStatus = s
        refresh()
    }

    /** Fuerza un job nuevo con el mismo tip (p. ej. tras reiniciar el motor). */
    fun rebuild() {
        builtFor = null
        refresh()
    }

    private fun refresh() {
        val t = tip
        val s = status
        val state: String = when {
            t == null -> "Esperando red…"
            s == null || s.peersConnected < minPeers -> "Esperando pares (${s?.peersConnected ?: 0}/$minPeers)"
            t.nextNbits == 0L -> "Esperando dificultad"
            else -> BlockBuilder.clockProblem(nowSec(), t.timeSec, s?.peerTimeOffsetSec, s?.peerTimeOffsetPeers ?: 0) ?: ""
        }
        if (state.isNotEmpty()) {
            ready = false
            builtFor = null
            miningSinceMs = 0L
            setState(state)
            return
        }
        if (t != null && t != builtFor) {
            if (buildJob(t)) builtFor = t else {
                ready = false
                return
            }
        }
        ready = builtFor != null
        if (ready) {
            val h = tip!!.height + 1
            if (miningHeight != h || miningSinceMs == 0L) {
                miningHeight = h
                miningSinceMs = clockMs()
            }
            setState("Minando bloque $h")
        }
    }

    private fun setState(text: String) {
        stateText = text
        if (text != lastState) {
            lastState = text
            EventLog.info("Solo: $text")
        }
    }

    private fun assign(thread: Int): Assignment {
        val en = BlockBuilder.extranonceBytes(nextExtranonce++)
        val asm = jobAssembly
        val a = if (asm == null) {
            val cb = BlockBuilder.buildCoinbase(jobHeight, en, tag, scriptPubKey)
            val prefix = BlockBuilder.headerPrefix76(
                BlockBuilder.BLOCK_VERSION, jobPrev, BlockBuilder.txid(cb), jobTime, jobNbits,
            )
            Assignment(prefix, cb, null, null, jobTipHash)
        } else {
            val cb = asm.coinbase(en)
            val prefix = BlockBuilder.headerPrefix76(
                BlockBuilder.BLOCK_VERSION, jobPrev, asm.merkleRoot(sha256d(cb.legacy)), jobTime, jobNbits,
            )
            Assignment(prefix, cb.legacy, asm, cb, jobTipHash)
        }
        assignments[key(generation, thread)] = a
        return a
    }

    private fun key(gen: Long, thread: Int): Long = (gen shl 6) or thread.toLong()

    private fun buildJob(t: ChainTip): Boolean {
        try {
            val time = BlockBuilder.blockTime(nowSec(), t.medianTimePast, status?.takeIf { it.peerTimeOffsetPeers >= BlockBuilder.CLOCK_MIN_PEERS }?.peerTimeOffsetSec)
            if (time == null) { // max(ahora, MTP+1) se pasaria de ahora + 2 h: no se construye
                EventLog.warn("Solo: el MTP de la red (${t.medianTimePast}) va mas de 2 h por delante del reloj local; no se construye el trabajo")
                setState("Reloj del dispositivo incoherente")
                return false
            }
            jobHeight = t.height + 1
            jobNbits = t.nextNbits
            jobTarget = BlockBuilder.targetBytes(jobNbits)
            jobPrev = BlockBuilder.displayHexToInternal(t.hashHex)
            jobTipHash = t.hashHex
            selectTxs(t)
            jobTime = time
            networkDifficulty = DIFF1_TARGET.toDouble() / BlockBuilder.compactToTarget(jobNbits).toDouble()
            generation++
            val headers = ByteArray(threads * JobBuilder.PREFIX_SIZE)
            for (i in 0 until threads) {
                val a = assign(i)
                System.arraycopy(a.prefix, 0, headers, i * JobBuilder.PREFIX_SIZE, JobBuilder.PREFIX_SIZE)
            }
            assignments.keys.removeAll { (it shr 6) < generation - 2 }
            engine.setJob(generation, headers, jobTarget!!)
            lastBuildMs = clockMs()
            EventLog.info("Solo: trabajo nuevo para altura $jobHeight (prev ${t.hashHex.take(16)}…, nbits 0x${jobNbits.toString(16)})" +
                (if (txs != null) ", ${jobSelection.txs.size} txs, ${jobSelection.weight} WU, comisiones reclamadas ${jobSelection.feesSats} sats" else ""))
            return true
        } catch (e: IllegalArgumentException) {
            EventLog.warn("Solo: no se pudo construir el trabajo: ${e.message}")
            setState("Datos de la red no válidos")
            return false
        }
    }

    /** Elige las txs del trabajo (vacio si el modo esta desactivado o ninguna esta verificada para [t]) y monta [jobAssembly]. */
    private fun selectTxs(t: ChainTip) {
        var asm: BlockAssembly? = null
        var sel = TxSelection.empty(t.hashHex)
        val m = txs
        if (m != null) {
            m.setTip(t)
            val s = m.select(t)
            if (s.txs.isNotEmpty()) {
                try {
                    val candidate = BlockAssembly(jobHeight, tag, scriptPubKey, s.txs, s.feesSats)
                    val w = candidate.blockWeight(candidate.coinbase(BlockBuilder.extranonceBytes(0)))
                    if (w > BlockAssembly.MAX_BLOCK_WEIGHT) {
                        EventLog.warn("Solo: el bloque con txs pesaria $w WU (> ${BlockAssembly.MAX_BLOCK_WEIGHT}); se mina solo con coinbase")
                    } else {
                        asm = candidate
                        sel = s
                    }
                } catch (e: IllegalArgumentException) {
                    EventLog.warn("Solo: no se pudo montar el bloque con txs (${e.message}); se mina solo con coinbase")
                }
            }
        }
        jobAssembly = asm
        jobSelection = sel
        txIncluded = sel.txs.size
        txWeight = sel.weight
        txFeesSats = sel.feesSats
    }

    /** Llamar en cada sondeo (mismo hilo): procesa shares (= bloques) y reasigna hilos agotados. */
    fun poll() {
        // Mascara de agotados ANTES de procesar shares y reasignacion DESPUES (igual que en modo pool).
        val mask = engine.exhaustedMask()
        processShares()
        if (mask != 0L && builtFor != null) {
            for (i in 0 until threads) {
                if ((mask and (1L shl i)) != 0L) engine.setThreadHeader(i, generation, assign(i).prefix)
            }
        }
    }

    private fun processShares() {
        val arr = engine.pollShares()
        val target = jobTarget
        var i = 0
        while (i + 2 < arr.size) {
            val thread = arr[i].toInt()
            val gen = arr[i + 1]
            val nonce = arr[i + 2].toInt()
            i += 3
            val a = assignments[key(gen, thread)] ?: continue
            if (a.tipHash != jobTipHash || target == null || builtFor == null) continue // job obsoleto: el tip ya cambio
            if (!verifyShare(a.prefix, nonce, target)) {
                EventLog.warn("Solo: candidato descartado: no supera la verificación local (hilo $thread)")
                continue
            }
            val header = headerWithNonce(a.prefix, nonce)
            val hashHex = hashHeader(header).toHex()
            val asm = a.assembly
            val block = if (asm == null) BlockBuilder.serializeBlock(header, a.coinbase) else {
                val w = asm.blockWeight(a.cb!!)
                if (w > BlockAssembly.MAX_BLOCK_WEIGHT) {
                    EventLog.error("Solo: candidato descartado: el bloque pesa $w WU")
                    continue
                }
                asm.serializeBlock(header, a.cb)
            }
            val found = FoundBlock(jobHeight, hashHex)
            blocksFound++
            lastBlockHash = hashHex
            EventLog.error("¡BLOQUE ENCONTRADO! altura ${found.height} hash $hashHex" + (asm?.let { " con ${it.txs.size} txs" } ?: ""))
            onBlockFound(found)
            val tipAtFind = a.tipHash
            scope.launch { submitFound(block, found, hashHex, tipAtFind) }
        }
    }

    /**
     * Envia el bloque encontrado. Si no llego a ningun par se reintenta cada [submitRetryMs] (los pares nuevos que se hayan
     * conectado entre tanto reciben el bloque) hasta que el tip cambie; ademas, pasados [submitRepeatMs] se reenvia una vez
     * a todos los pares aunque ya hubiera llegado. Cada intento se registra.
     */
    private suspend fun submitFound(block: ByteArray, found: FoundBlock, hashHex: String, tipAtFind: String) {
        var attempt = 0
        try {
            foundBlockSink(found, block)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            EventLog.error("¡BLOQUE ENCONTRADO! no se pudo guardar el bloque en disco: ${e.message ?: e.javaClass.simpleName}")
        }
        suspend fun send(): Int {
            attempt++
            return try {
                val r = tips.submitBlock(block)
                EventLog.error("¡BLOQUE ENCONTRADO! enviado a ${r.peersSent}/${r.peersTotal} pares (altura ${found.height}, $hashHex, intento $attempt)")
                r.peersSent
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                EventLog.error("¡BLOQUE ENCONTRADO! pero el envío falló (intento $attempt): ${e.message ?: e.javaClass.simpleName}. Bloque: ${block.toHex()}")
                0
            }
        }
        var sent = send()
        if (sent == 0) EventLog.error("¡BLOQUE ENCONTRADO! no llegó a ningún par; bloque (hex) altura ${found.height} $hashHex: ${block.toHex()}")
        var waited = 0L
        while (sent == 0 && !stopped && jobTipHash == tipAtFind) {
            delay(submitRetryMs)
            waited += submitRetryMs
            if (stopped) return
            sent = send()
        }
        if (stopped) return
        if (waited < submitRepeatMs) delay(submitRepeatMs - waited)
        if (!stopped) send()
    }

    fun stop() {
        stopped = true
        ready = false
        runCatching { tips.stop() }
    }

    companion object {
        /** Pares minimos conectados para minar. */
        const val MIN_PEERS = 2
        const val TX_INTERVAL_MS = 10_000L
        /** Minimo entre reconstrucciones del trabajo por cambios en la seleccion de txs. */
        const val MIN_REBUILD_MS = 30_000L
        private const val MATERIAL_ADDED = 3
        /** Reintento del envio de un bloque encontrado que no llego a ningun par. */
        const val SUBMIT_RETRY_MS = 10_000L
        /** Reenvio unico a todos los pares tras este tiempo, aunque el primer envio ya hubiera llegado. */
        const val SUBMIT_REPEAT_MS = 30_000L
    }
}
