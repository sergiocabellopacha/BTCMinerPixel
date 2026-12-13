package com.btcminer.pixel.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Un hash (32 bytes, orden de visualizacion: ceros a la izquierda) con su dificultad. */
data class HashSample(val hashHex: String, val difficulty: Double)

/** Estado en vivo del minero. Lo escribe el servicio y lo lee la UI. */
data class MinerStats(
    val running: Boolean = false,
    val connectionState: String = "Detenido",
    val errorMessage: String? = null,
    /** Hashes/s medidos en los ultimos ~3 s. */
    val hashrateNow: Double = 0.0,
    /** Media de los ultimos 5 minutos (o lo que haya). */
    val hashrateAvg5min: Double = 0.0,
    /** Un valor por segundo, ultimos 60 s (el mas antiguo primero). */
    val hashrateHistory: List<Double> = emptyList(),
    val accepted: Int = 0,
    val rejected: Int = 0,
    val bestDifficulty: Double = 0.0,
    /** Dificultad de share fijada por el pool. */
    val currentDifficulty: Double = 0.0,
    /** Ultimas muestras de hash (la mas reciente primero, ~10). */
    val recentSamples: List<HashSample> = emptyList(),
    /** Mejores hashes vistos, mayor dificultad primero. */
    val bestHashes: List<HashSample> = emptyList(),
    val batteryTempC: Float = Float.NaN,
    val batteryPct: Int = -1,
    val charging: Boolean = false,
    /** Valor de PowerManager.THERMAL_STATUS_*. */
    val thermalStatus: Int = 0,
    /** Motivo de pausa/limitacion, vacio si no hay. */
    val throttledReason: String = "",
    val paused: Boolean = false,
    /** Hilos activos y ciclo de trabajo aplicados ahora. */
    val threads: Int = 0,
    val duty: Int = 0,

    // ---- Estado detallado ----
    /** "host:puerto" del pool, vacio si no hay sesion. */
    val poolHostPort: String = "",
    /** Epoch ms del ultimo Connected; null si no esta conectado. */
    val connectedSinceMs: Long? = null,
    /** Tiempo conectado en ms (refrescado por el servicio cada sondeo). */
    val uptimeMs: Long = 0,
    val reconnectCount: Int = 0,
    val lastShareLatencyMs: Long? = null,
    val avgShareLatencyMs: Long? = null,
    val jobsReceived: Int = 0,
    val lastJobId: String? = null,
    val lastCleanJobs: Boolean? = null,
    val extranonce1: String? = null,
    val extranonce2Size: Int? = null,
    val sharesSubmitted: Int = 0,
    val lastRejectReason: String? = null,
    /** Rechazos agrupados por motivo. */
    val rejectReasons: Map<String, Int> = emptyMap(),
    val totalHashes: Long = 0,
    /** Tiempo desde el inicio de la sesion, en ms. */
    val runningTimeMs: Long = 0,
    /** Implementacion del motor: "SHA2 ARMv8" o "Portable"; vacio si no se sabe. */
    val engineImpl: String = "",

    // ---- Modo "solo propio" (peers/tip null en modo pool) ----
    val soloMode: Boolean = false,
    val blocksFound: Int = 0,
    val lastBlockHash: String? = null,
    /** Texto de estado del minado solo (p. ej. "Esperando pares (1/2)"). */
    val soloState: String = "",
    /** Epoch ms desde el que se mina la altura actual en modo solo; 0 si no se esta minando. */
    val soloMiningSinceMs: Long = 0L,
    val peersConnected: Int? = null,
    val peersTarget: Int? = null,
    val tipHeight: Long? = null,
    val tipAgreement: String? = null,
    /** Modo solo con transacciones: activo, txs en el pool, incluidas en el bloque actual, su peso (WU) y comisiones reclamadas (sats). */
    val soloIncludeTxs: Boolean = false,
    val soloTxPool: Int = 0,
    val soloTxIncluded: Int = 0,
    val soloTxWeight: Long = 0,
    val soloTxFeesSats: Long = 0,
)

enum class LogLevel { INFO, WARN, ERROR }

data class LogEntry(val timeMs: Long, val level: LogLevel, val text: String)

/** Registro de eventos del proceso: anillo de las ultimas [MAX_ENTRIES] entradas, seguro entre hilos. */
object EventLog {
    const val MAX_ENTRIES = 500
    private val lock = Any()
    private val ring = ArrayDeque<LogEntry>()
    private val _entries = MutableStateFlow<List<LogEntry>>(emptyList())
    val entries: StateFlow<List<LogEntry>> = _entries.asStateFlow()

    fun log(level: LogLevel, text: String, timeMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            ring.addLast(LogEntry(timeMs, level, text))
            while (ring.size > MAX_ENTRIES) ring.removeFirst()
            _entries.value = ring.toList()
        }
    }

    fun info(text: String) = log(LogLevel.INFO, text)
    fun warn(text: String) = log(LogLevel.WARN, text)
    fun error(text: String) = log(LogLevel.ERROR, text)

    fun clear() {
        synchronized(lock) {
            ring.clear()
            _entries.value = emptyList()
        }
    }
}

/** Singleton de proceso: el servicio escribe, la UI observa. */
object StatsRepository {
    private val _stats = MutableStateFlow(MinerStats())
    val stats: StateFlow<MinerStats> = _stats.asStateFlow()

    fun update(transform: (MinerStats) -> MinerStats) {
        _stats.update(transform)
    }

    fun reset(state: MinerStats = MinerStats()) {
        _stats.value = state
    }
}
