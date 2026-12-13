package com.btcminer.pixel.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.btcminer.pixel.MainActivity
import com.btcminer.pixel.R
import com.btcminer.pixel.data.PoolPresets
import com.btcminer.pixel.data.UserMode
import com.btcminer.pixel.data.EventLog
import com.btcminer.pixel.data.HashSample
import com.btcminer.pixel.data.LogLevel
import com.btcminer.pixel.data.MinerSettings
import com.btcminer.pixel.data.MinerStats
import com.btcminer.pixel.data.MiningMode
import com.btcminer.pixel.data.PowerProfile
import com.btcminer.pixel.data.SettingsRepository
import com.btcminer.pixel.data.StatsRepository
import com.btcminer.pixel.nativebridge.NativeMiner
import com.btcminer.pixel.solo.BlockBuilder
import com.btcminer.pixel.solo.NativeSoloEngine
import com.btcminer.pixel.solo.SoloSession
import com.btcminer.pixel.solo.net.DefaultHttpFetcher
import com.btcminer.pixel.solo.net.SoloNetwork
import com.btcminer.pixel.solo.tx.TxManager
import com.btcminer.pixel.solo.tx.TxPool
import com.btcminer.pixel.solo.tx.TxVerifier
import com.btcminer.pixel.stratum.JobBuilder
import com.btcminer.pixel.stratum.MiningJob
import com.btcminer.pixel.stratum.StratumClient
import com.btcminer.pixel.stratum.StratumConfig
import com.btcminer.pixel.stratum.StratumEvent
import com.btcminer.pixel.stratum.difficultyOfHash
import com.btcminer.pixel.stratum.shareTarget
import com.btcminer.pixel.stratum.verifyShare
import com.btcminer.pixel.ui.formatHashrate
import com.btcminer.pixel.ui.formatDifficulty
import com.btcminer.pixel.util.toHex
import com.btcminer.pixel.widget.MinerWidgetUpdater
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Servicio en primer plano (tipo specialUse) que orquesta Stratum + motor nativo + reguladores.
 * Solo lo inicia una accion explicita del usuario ([start]); la notificacion tiene boton Detener.
 */
class MiningService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var runJob: Job? = null
    @Volatile private var session: MiningSession? = null
    private lateinit var settingsRepo: SettingsRepository

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        settingsRepo = SettingsRepository(this)
        val channel = NotificationChannel(CHANNEL_ID, "Minado", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Estado del minado en curso"
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                if (runJob?.isActive != true) EventLog.info("Servicio iniciado")
                // Debe llamarse enseguida tras startForegroundService().
                startForeground(
                    NOTIF_ID,
                    buildNotification("Iniciando…"),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
                MinerWidgetUpdater.request(this, force = true)
                if (runJob?.isActive != true) {
                    // Si el trabajo anterior ya esta cancelado pero aun en su finally, el nuevo espera
                    // a que termine (join) y el anterior no detiene el servicio (runJob !== me).
                    val prev = runJob
                    runJob = serviceScope.launch {
                        val me = currentCoroutineContext()[Job]
                        try {
                            prev?.join()
                            val s = MiningSession(this@MiningService, settingsRepo, ::updateNotification)
                            session = s
                            s.run()
                        } finally {
                            withContext(NonCancellable + Dispatchers.Main) {
                                if (runJob === me) {
                                    EventLog.info("Sesión de minado finalizada")
                                    session = null
                                    stopForeground(STOP_FOREGROUND_REMOVE)
                                    stopSelf()
                                }
                            }
                        }
                    }
                }
            }
            ACTION_STOP -> {
                val job = runJob
                EventLog.info("Detención solicitada por el usuario")
                if (job?.isActive == true) job.cancel() else stopSelf()
            }
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        EventLog.info("Servicio detenido")
        MinerWidgetUpdater.request(this, force = true)
        serviceScope.coroutineContext[Job]?.cancel()
        session?.releaseNow() // sincrono: no depender de que el finally llegue a ejecutarse
        super.onDestroy()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val immutable = PendingIntent.FLAG_IMMUTABLE
        val stopPi = PendingIntent.getService(
            this, 1, Intent(this, MiningService::class.java).setAction(ACTION_STOP),
            immutable or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val openPi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            immutable,
        )
        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_launcher), "Detener", stopPi,
        ).build()
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("BTC Miner")
            .setContentText(text)
            .setContentIntent(openPi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(stopAction)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    companion object {
        const val ACTION_START = "com.btcminer.pixel.action.START"
        const val ACTION_STOP = "com.btcminer.pixel.action.STOP"
        private const val CHANNEL_ID = "mining"
        private const val NOTIF_ID = 1

        fun startIntent(context: Context): Intent =
            Intent(context, MiningService::class.java).setAction(ACTION_START)

        fun stopIntent(context: Context): Intent =
            Intent(context, MiningService::class.java).setAction(ACTION_STOP)
    }
}

/**
 * Una sesion de minado. Todo el estado mutable se toca solo desde [dispatcher] (un unico hilo), excepto
 * [thermalStatus] (escrito por el callback del sistema, de ahi @Volatile).
 */
private class MiningSession(
    private val context: Context,
    private val settingsRepo: SettingsRepository,
    private val notify: (String) -> Unit,
) {
    private class Assignment(val jobId: String, val extranonce2Hex: String, val ntimeHex: String, val prefix: ByteArray)
    private class Point(val timeMs: Long, val total: Long)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val dispatcher = Dispatchers.Default.limitedParallelism(1)

    private val governor = PowerGovernor()
    private var settings = MinerSettings()

    // Estado Stratum / trabajo
    private var client: StratumClient? = null
    private var solo: SoloSession? = null
    private var extranonce1: String? = null
    private var extranonce2Size = 4
    private var target: ByteArray? = null
    private var job: MiningJob? = null
    private var generation = 0L
    private var minValidGeneration = 0L
    private var nextExtranonce2 = 0L
    private val assignments = HashMap<Long, Assignment>()
    private val pendingSubmits = HashSet<Int>()
    private var connected = false
    private var accepted = 0
    private var rejected = 0

    // Diagnostico
    private val submitTimes = HashMap<Int, Long>()
    private var latencySum = 0L
    private var latencyCount = 0
    private var lastLatency: Long? = null
    private var sharesSubmitted = 0
    private var jobsReceived = 0
    private var reconnects = 0
    private var hasConnectedBefore = false
    private val rejectReasons = LinkedHashMap<String, Int>()
    private var lastRejectReason: String? = null
    private var connectedSinceMs: Long? = null
    private var connectedSinceElapsed = 0L
    private var sessionStartElapsed = 0L
    private var lastLoggedDecision: String? = null
    private var lastLoggedThermal = 0
    private var lastLoggedProfile: PowerProfile? = null
    private val throttleLast = HashMap<String, Long>()

    // Motor
    private var engineMask = 0L
    private var hashBase = 0L
    private var lastNativeTotal = 0L

    // Estadisticas
    private val points = ArrayDeque<Point>()
    private val history = ArrayDeque<Double>()
    private var tickCount = 0
    private var lastWidgetPaused = false
    private var recent: List<HashSample> = emptyList()
    private var best: List<HashSample> = emptyList()
    private var bestDifficulty = 0.0

    // Entradas del sistema
    @Volatile private var thermalStatus = 0
    private var headroom = Float.NaN
    private val thermalListener = PowerManager.OnThermalStatusChangedListener { status -> thermalStatus = status }
    private var thermalRegistered = false
    @Volatile private var wakeLock: PowerManager.WakeLock? = null

    private val fatal = CompletableDeferred<Unit>()

    suspend fun run() {
        StatsRepository.reset(MinerStats(running = true, connectionState = "Iniciando…"))
        sessionStartElapsed = SystemClock.elapsedRealtime()
        EventLog.info("Sesión de minado iniciada")
        val s = settingsRepo.settings.first()
        settings = s
        val isSolo = s.miningMode == MiningMode.SOLO
        val identity = if (isSolo) s.address.trim() else PoolPresets.identity(s)
        if (isSolo) {
            BlockBuilder.addressError(identity)?.let { fail(it); return }
        } else if (!PoolPresets.identityValid(s)) {
            fail(
                if (PoolPresets.resolve(s).userMode == UserMode.ACCOUNT) "Usuario de cuenta del pool no válido. Revísalo en Ajustes."
                else "Dirección BTC no válida. Revísala en Ajustes.",
            )
            return
        }
        if (!isSolo && !PoolPresets.poolValid(s)) {
            fail("Configuración del pool no válida.")
            return
        }
        val selfTestOk = try {
            NativeMiner.selfTest()
        } catch (t: Throwable) {
            Log.e(TAG, "selfTest failed to run", t)
            EventLog.error("Autotest: excepción ${t.message ?: t.javaClass.simpleName}")
            false
        }
        if (selfTestOk) EventLog.info("Autotest del motor nativo: correcto")
        if (!selfTestOk) {
            fail("Autotest del motor nativo fallido: no se inicia el minado.")
            return
        }
        val pm = context.getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "btcminer:mining").also {
            it.setReferenceCounted(false) // acquire(timeout) renueva el plazo; un release basta
            it.acquire(WAKELOCK_MS)
        }
        try {
            if (isSolo) mineSolo(identity, pm) else mine(identity, pm)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.e(TAG, "error no controlado en la sesion", t)
            EventLog.error("Error interno no controlado: ${t.message ?: t.javaClass.simpleName}")
            StatsRepository.update { it.copy(errorMessage = "Error interno: ${t.message ?: t.javaClass.simpleName}") }
        } finally {
            withContext(NonCancellable) { cleanup() }
        }
    }

    private fun fail(message: String) {
        Log.w(TAG, message)
        EventLog.error(message)
        StatsRepository.update { it.copy(running = false, connectionState = "Error", errorMessage = message) }
        MinerWidgetUpdater.request(context, force = true)
    }

    private suspend fun mine(address: String, pm: PowerManager) { // address = direccion BTC o cuenta del pool
        val s = settings
        val worker = s.worker.trim().ifEmpty { "pixel9pro" }
        val pool = PoolPresets.resolve(s)
        val config = StratumConfig(pool.host, pool.port, pool.tls, address, worker, s.password)
        thermalStatus = pm.currentThermalStatus
        pm.addThermalStatusListener(context.mainExecutor, thermalListener)
        thermalRegistered = true
        lastLoggedThermal = thermalStatus
        val implText = try { if (NativeMiner.hasShaExtension()) "SHA2 ARMv8" else "Portable" } catch (t: Throwable) { "Portable" }
        EventLog.info("Motor elegido: $implText")
        EventLog.info("Pool: ${pool.name} — ${config.host}:${config.port} (${if (config.tls) "TLS" else "sin TLS"}), worker $worker")
        StatsRepository.update { it.copy(poolHostPort = "${pool.name} · ${config.host}:${config.port}", engineImpl = implText) }

        withContext(dispatcher) {
            coroutineScope {
                engineStart(PowerGovernor.cpuMaskFor(s))
                val c = StratumClient(config, this)
                client = c
                StatsRepository.update { it.copy(connectionState = "Conectando…") }
                EventLog.info("Conectando a ${config.host}:${config.port}…")
                // Recoger eventos ANTES de iniciar el cliente (el flujo no tiene replay).
                val collector = launch(start = CoroutineStart.UNDISPATCHED) { c.events.collect { guarded { handleEvent(it) } } }
                val poller = launch { pollLoop(pm) }
                val settingsJob = launch { settingsRepo.settings.collect { settings = it } }
                val clientJob = launch { c.start() }
                fatal.await()
                listOf(collector, poller, settingsJob, clientJob).forEach { it.cancel() }
            }
        }
    }

    private suspend fun mineSolo(address: String, pm: PowerManager) {
        val s = settings
        thermalStatus = pm.currentThermalStatus
        pm.addThermalStatusListener(context.mainExecutor, thermalListener)
        thermalRegistered = true
        lastLoggedThermal = thermalStatus
        val implText = try { if (NativeMiner.hasShaExtension()) "SHA2 ARMv8" else "Portable" } catch (t: Throwable) { "Portable" }
        EventLog.info("Motor elegido: $implText")
        EventLog.info("Modo Solo propio: pago a ${com.btcminer.pixel.btc.shortForm(address)}" + (s.soloTag.takeIf { it.isNotEmpty() }?.let { ", etiqueta «${BlockBuilder.sanitizeTag(it)}»" } ?: ""))
        StatsRepository.update {
            it.copy(poolHostPort = "Solo propio (P2P + APIs)", engineImpl = implText, soloMode = true, soloState = "Esperando red…")
        }

        withContext(dispatcher) {
            coroutineScope {
                engineStart(PowerGovernor.cpuMaskFor(s))
                val txPool = if (s.soloIncludeTxs) TxPool() else null
                if (txPool != null) EventLog.info("Solo: incluyendo transacciones del mempool (experimental): recepción por P2P, comisiones verificadas con 2 APIs")
                val net = SoloNetwork(this, log = { EventLog.info("Red: $it") }, txPool = txPool)
                val txMgr = txPool?.let { TxManager(it, TxVerifier(DefaultHttpFetcher), log = { m -> EventLog.info(m) }) }
                val ss = SoloSession(
                    scope = this, tips = net, engine = NativeSoloEngine, address = address, tag = s.soloTag, threads = THREADS,
                    onBlockFound = { b -> notify("¡BLOQUE ENCONTRADO! altura ${b.height}") },
                    txs = txMgr,
                    foundBlockSink = { b, raw ->
                        java.io.File(context.filesDir, "found_blocks.txt").appendText("${System.currentTimeMillis()} ${b.height} ${b.hashHex} ${raw.toHex()}\n")
                    },
                )
                solo = ss
                ss.start() // recoge tip/estado ANTES de arrancar la red
                val poller = launch { pollLoop(pm) }
                val settingsJob = launch { settingsRepo.settings.collect { settings = it } }
                net.start()
                fatal.await()
                listOf(poller, settingsJob).forEach { it.cancel() }
            }
        }
    }

    /** Libera motor nativo y wake lock de forma sincrona (llamable desde onDestroy; idempotente). */
    fun releaseNow() {
        runCatching { NativeMiner.stop() }
        releaseWakeLock()
    }

    private fun releaseWakeLock() {
        val wl = wakeLock
        wakeLock = null
        if (wl != null) runCatching { if (wl.isHeld) wl.release() }
    }

    private fun cleanup() {
        EventLog.info("Limpieza: deteniendo motor y cliente Stratum")
        runCatching { client?.stop() }
        runCatching { solo?.stop() }
        runCatching { NativeMiner.stop() }
        if (thermalRegistered) {
            runCatching { context.getSystemService(PowerManager::class.java).removeThermalStatusListener(thermalListener) }
            thermalRegistered = false
        }
        releaseWakeLock()
        StatsRepository.update {
            it.copy(
                running = false,
                connectionState = if (it.errorMessage != null) "Error" else "Detenido",
                hashrateNow = 0.0, threads = 0, duty = 0, paused = false, throttledReason = "",
                connectedSinceMs = null,
            )
        }
        MinerWidgetUpdater.request(context, force = true)
    }

    // ---- Motor nativo ----

    private fun engineStart(mask: Long) {
        NativeMiner.start(THREADS, mask)
        EventLog.info("Motor nativo iniciado: $THREADS hilos, máscara de afinidad 0x${mask.toString(16)}")
        NativeMiner.setPower(0, 100) // inactivo hasta tener trabajo
        engineMask = mask
        lastNativeTotal = 0
    }

    private fun restartEngine(mask: Long) {
        EventLog.info("Reiniciando motor (afinidad 0x${engineMask.toString(16)} → 0x${mask.toString(16)})")
        hashBase += lastNativeTotal
        NativeMiner.stop()
        engineStart(mask)
        solo?.rebuild() ?: pushJob()
    }

    // ---- Stratum ----

    private fun handleEvent(e: StratumEvent) {
        when (e) {
            is StratumEvent.Connected -> {
                connected = true
                connectedSinceMs = System.currentTimeMillis()
                connectedSinceElapsed = SystemClock.elapsedRealtime()
                if (hasConnectedBefore) {
                    reconnects++
                    EventLog.info("Conectado al pool (reconexión nº $reconnects)")
                } else {
                    EventLog.info("Conectado al pool")
                }
                hasConnectedBefore = true
                StatsRepository.update { it.copy(connectedSinceMs = connectedSinceMs, reconnectCount = reconnects) }
                setConnection("Conectado, suscribiendo…")
            }
            is StratumEvent.Subscribed -> {
                if (e.extranonce2Size !in 1..MAX_EXTRANONCE2_SIZE) {
                    fatalError("El pool usa un tamaño de extranonce2 no soportado (${e.extranonce2Size}).")
                    return
                }
                extranonce1 = e.extranonce1Hex
                extranonce2Size = e.extranonce2Size
                EventLog.info("Suscrito: extranonce1=${e.extranonce1Hex}, extranonce2 de ${e.extranonce2Size} bytes")
                StatsRepository.update { it.copy(extranonce1 = e.extranonce1Hex, extranonce2Size = e.extranonce2Size) }
                nextExtranonce2 = 0 // extranonce1 nuevo: el contador vuelve a empezar
                setConnection("Suscrito, autorizando…")
                if (job != null) pushJob()
            }
            is StratumEvent.Authorized -> {
                if (e.ok) {
                    EventLog.info("Autorizado por el pool")
                    setConnection("Conectado y autorizado")
                } else fatalError("El pool rechazó la autorización. Revisa dirección/cuenta y worker.")
            }
            is StratumEvent.Difficulty -> {
                try {
                    target = shareTarget(e.value)
                } catch (ex: IllegalArgumentException) {
                    EventLog.warn("Dificultad ignorada (no válida): ${e.value}")
                    return
                }
                if (StatsRepository.stats.value.currentDifficulty != e.value) {
                    EventLog.info("Dificultad del pool: ${formatDifficulty(e.value)}")
                }
                StatsRepository.update { it.copy(currentDifficulty = e.value) }
                if (job != null) pushJob() // el objetivo cambia: nueva generacion
            }
            is StratumEvent.Job -> {
                job = e.job
                jobsReceived++
                EventLog.info("Trabajo nuevo ${e.job.jobId}${if (e.job.cleanJobs) " (clean: descarta el anterior)" else ""}")
                StatsRepository.update {
                    it.copy(jobsReceived = jobsReceived, lastJobId = e.job.jobId, lastCleanJobs = e.job.cleanJobs)
                }
                nextExtranonce2 = 0 // trabajo nuevo: espacio de extranonce2 propio
                if (target == null) { // el pool no reenvio set_difficulty tras reconectar: dificultad 1
                    target = shareTarget(1.0)
                    EventLog.warn("El pool no envió set_difficulty: se asume dificultad 1")
                    StatsRepository.update { it.copy(currentDifficulty = 1.0) }
                }
                if (e.job.cleanJobs) minValidGeneration = generation + 1
                pushJob()
            }
            is StratumEvent.ShareResult -> {
                if (pendingSubmits.remove(e.id)) {
                    val t0 = submitTimes.remove(e.id)
                    val latency = t0?.let { SystemClock.elapsedRealtime() - it }
                    if (latency != null) {
                        lastLatency = latency
                        latencySum += latency
                        latencyCount++
                    }
                    val latText = latency?.let { " (${it} ms)" } ?: ""
                    if (e.accepted) {
                        accepted++
                        EventLog.info("Share aceptado$latText")
                    } else {
                        rejected++
                        val reason = e.reason ?: "desconocido"
                        lastRejectReason = reason
                        rejectReasons[reason] = (rejectReasons[reason] ?: 0) + 1
                        Log.i(TAG, "share rechazado: ${e.reason}")
                        EventLog.warn("Share rechazado: $reason$latText")
                    }
                    StatsRepository.update {
                        it.copy(
                            accepted = accepted, rejected = rejected,
                            lastShareLatencyMs = lastLatency,
                            avgShareLatencyMs = if (latencyCount > 0) latencySum / latencyCount else null,
                            lastRejectReason = lastRejectReason, rejectReasons = rejectReasons.toMap(),
                        )
                    }
                }
            }
            is StratumEvent.Disconnected -> {
                connected = false
                connectedSinceMs = null
                EventLog.warn("Desconectado: ${e.reason}. Reintentando conexión…")
                StatsRepository.update { it.copy(connectedSinceMs = null, uptimeMs = 0) }
                submitTimes.clear()
                job = null
                target = null // dificultad por-conexion: esperar set_difficulty (o caer a 1 en el primer notify)
                generation++
                minValidGeneration = generation
                assignments.clear()
                pendingSubmits.clear()
                setConnection("Desconectado (${e.reason}); reconectando…")
            }
        }
    }

    /** Una excepcion no prevista no debe tumbar el proceso: se muestra como error y se detiene la sesion. */
    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.e(TAG, "error no controlado", t)
            EventLog.error("Excepción no controlada: ${t.javaClass.simpleName}: ${t.message}")
            fatalError("Error interno: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun fatalError(message: String) {
        StatsRepository.update { it.copy(errorMessage = message) }
        Log.w(TAG, message)
        EventLog.error(message)
        fatal.complete(Unit)
    }

    private fun setConnection(text: String) {
        StatsRepository.update { it.copy(connectionState = text) }
    }

    private fun extranonce2Bytes(counter: Long): ByteArray {
        val out = ByteArray(extranonce2Size)
        for (i in 0 until minOf(extranonce2Size, 8)) out[i] = (counter ushr (8 * i)).toByte()
        return out
    }

    private fun key(gen: Long, thread: Int): Long = (gen shl 6) or thread.toLong()

    /** Numero de valores distintos de extranonce2 (256^size); saturado para size >= 8. */
    private fun extranonce2Capacity(): Long = if (extranonce2Size >= 8) Long.MAX_VALUE else 1L shl (8 * extranonce2Size)

    /**
     * null si el espacio de extranonce2 esta agotado y [wrap] es false (el hilo queda agotado hasta el
     * siguiente trabajo). Con [wrap] se reutilizan valores (solo en pushJob, que necesita cabecera para todos).
     */
    private fun newAssignment(j: MiningJob, en1: String, thread: Int, wrap: Boolean = false): Assignment? {
        val cap = extranonce2Capacity()
        if (!wrap && nextExtranonce2 >= cap) return null
        val en2 = extranonce2Bytes(nextExtranonce2++ % cap)
        val a = Assignment(j.jobId, en2.toHex(), j.ntimeHex, JobBuilder.buildHeaderPrefix(j, en1, en2))
        assignments[key(generation, thread)] = a
        return a
    }

    /** Nueva generacion: cabeceras distintas (extranonce2 propio) para cada hilo. */
    private fun pushJob() {
        val j = job ?: return
        val en1 = extranonce1 ?: return
        val tgt = target ?: return
        generation++
        val headers = ByteArray(THREADS * JobBuilder.PREFIX_SIZE)
        try {
            for (t in 0 until THREADS) {
                val a = newAssignment(j, en1, t, wrap = true)!!
                System.arraycopy(a.prefix, 0, headers, t * JobBuilder.PREFIX_SIZE, JobBuilder.PREFIX_SIZE)
            }
        } catch (ex: IllegalArgumentException) {
            Log.w(TAG, "job ignorado: ${ex.message}")
            logThrottled("job-ignored", LogLevel.WARN, "Trabajo ignorado: ${ex.message}")
            job = null
            return
        }
        val oldest = generation - 3
        assignments.keys.removeAll { (it shr 6) < oldest }
        NativeMiner.setJob(generation, headers, tgt)
    }

    // ---- Bucle de sondeo (500 ms) ----

    private suspend fun pollLoop(pm: PowerManager) {
        while (currentCoroutineContext().isActive) {
            delay(POLL_MS)
            guarded { tick(pm) }
        }
    }

    private fun tick(pm: PowerManager) {
        tickCount++
        val now = SystemClock.elapsedRealtime()
        if (tickCount % 20 == 0) runCatching { wakeLock?.acquire(WAKELOCK_MS) } // renueva el plazo

        // 1. Potencia
        val battery = readBattery()
        if (tickCount % 4 == 1) {
            val h = try { pm.getThermalHeadroom(HEADROOM_FORECAST_S) } catch (t: Throwable) { Float.NaN }
            if (!h.isNaN()) headroom = h
        }
        val inputs = PowerInputs(
            batteryTempC = battery.tempC, batteryPct = battery.pct, charging = battery.charging,
            onWifi = isOnWifi(), thermalStatus = thermalStatus, thermalHeadroom = headroom,
            powerSave = pm.isPowerSaveMode,
        )
        val decision = governor.evaluate(settings, inputs)
        val wantMask = PowerGovernor.cpuMaskFor(settings)
        if (wantMask != engineMask) restartEngine(wantMask)
        logPowerChanges(decision)
        val sl = solo
        val ready = if (sl != null) sl.ready else connected && job != null && target != null && extranonce1 != null
        var threads = 0
        var duty = 0
        var reason = ""
        var paused = false
        when (decision) {
            is PowerDecision.Paused -> {
                NativeMiner.setPower(0, 100)
                paused = true
                reason = decision.reason
            }
            is PowerDecision.Run -> if (ready) {
                NativeMiner.setPower(decision.activeThreads, decision.dutyPercent)
                threads = decision.activeThreads
                duty = decision.dutyPercent
                reason = decision.note ?: ""
            } else {
                NativeMiner.setPower(0, 100)
            }
        }

        // 2. Shares. Se lee la mascara de agotados ANTES de procesar shares y se reasigna DESPUES, para
        // que un share del ultimo chunk de un hilo se verifique contra la asignacion que lo produjo.
        if (sl != null) {
            sl.poll() // modo solo: bloques candidatos y reasignacion de hilos agotados
        } else {
            val mask = NativeMiner.exhaustedMask()
            processShares()

            // 3. Espacio de nonces agotado -> siguiente extranonce2
            val j = job
            val en1 = extranonce1
            if (mask != 0L && j != null && en1 != null) {
                for (t in 0 until THREADS) {
                    if ((mask and (1L shl t)) != 0L) {
                        try {
                            // null: extranonce2 agotado; el hilo sigue agotado hasta el siguiente trabajo.
                            val a = newAssignment(j, en1, t) ?: continue
                            NativeMiner.setThreadHeader(t, generation, a.prefix)
                        } catch (ex: IllegalArgumentException) {
                            Log.w(TAG, "extranonce2 siguiente fallido: ${ex.message}")
                            logThrottled("en2-fail", LogLevel.WARN, "extranonce2 siguiente fallido: ${ex.message}")
                        }
                    }
                }
            }
        }

        // 4. Hashrate
        lastNativeTotal = NativeMiner.totalHashes()
        points.addLast(Point(now, hashBase + lastNativeTotal))
        while (points.size > 1 && now - points.first().timeMs > AVG_WINDOW_MS + 5_000) points.removeFirst()
        val rateNow = rateOver(RATE_WINDOW_MS)
        val rateAvg = rateOver(AVG_WINDOW_MS)
        if (tickCount % 2 == 0) {
            history.addLast(rateNow)
            while (history.size > HISTORY_SECONDS) history.removeFirst()
        }

        // 5. Muestras y mejores hashes
        pollHashes()

        StatsRepository.update {
            it.copy(
                hashrateNow = rateNow, hashrateAvg5min = rateAvg, hashrateHistory = history.toList(),
                accepted = accepted, rejected = rejected, bestDifficulty = bestDifficulty,
                recentSamples = recent, bestHashes = best,
                batteryTempC = battery.tempC, batteryPct = battery.pct, charging = battery.charging,
                thermalStatus = thermalStatus, throttledReason = reason, paused = paused,
                threads = threads, duty = duty,
                totalHashes = hashBase + lastNativeTotal,
                runningTimeMs = now - sessionStartElapsed,
                uptimeMs = if (connectedSinceMs != null) now - connectedSinceElapsed else 0,
                sharesSubmitted = sharesSubmitted,
            ).let { st ->
                if (sl == null) st else {
                    val ns = sl.lastStatus
                    st.copy(
                        soloMode = true, blocksFound = sl.blocksFound, lastBlockHash = sl.lastBlockHash,
                        soloState = sl.stateText, connectionState = sl.stateText,
                        soloMiningSinceMs = sl.miningSinceMs,
                        currentDifficulty = sl.networkDifficulty,
                        peersConnected = ns?.peersConnected, peersTarget = ns?.peersTarget,
                        tipHeight = ns?.tipHeight,
                        soloIncludeTxs = sl.txEnabled, soloTxPool = sl.txPoolSize, soloTxIncluded = sl.txIncluded,
                        soloTxWeight = sl.txWeight, soloTxFeesSats = sl.txFeesSats,
                        tipAgreement = ns?.let { n ->
                            n.agreement + if (n.httpSourcesTotal > 0) " · APIs ${n.httpSourcesAgree}/${n.httpSourcesTotal}" else ""
                        },
                    )
                }
            }
        }
        MinerWidgetUpdater.request(context, force = paused != lastWidgetPaused)
        lastWidgetPaused = paused
        if (tickCount % 4 == 0) {
            notify(
                when {
                    paused -> "Pausado: $reason"
                    sl != null -> (if (sl.blocksFound > 0) "¡BLOQUE ENCONTRADO! " else "") +
                        "${formatHashrate(rateNow)} · ${sl.stateText}"
                    else -> "${formatHashrate(rateNow)} · $accepted aceptados"
                },
            )
        }
    }

    /** Registra solo cambios de decision de potencia / termica / perfil (no cada sondeo). */
    private fun logPowerChanges(decision: PowerDecision) {
        val profile = settings.profile
        if (profile != lastLoggedProfile) {
            val (bt, bd) = PowerGovernor.baseFor(settings)
            EventLog.info("Perfil de potencia: $profile ($bt hilos, ciclo $bd %)")
            lastLoggedProfile = profile
        }
        val ts = thermalStatus
        if (ts != lastLoggedThermal) {
            val level = if (ts >= PowerGovernor.THERMAL_SEVERE) LogLevel.WARN else LogLevel.INFO
            EventLog.log(level, "Estado térmico del sistema: $lastLoggedThermal → $ts")
            lastLoggedThermal = ts
        }
        val key = when (decision) {
            is PowerDecision.Paused -> "P:${decision.reason}"
            is PowerDecision.Run -> "R:${decision.activeThreads}/${decision.dutyPercent}/${decision.note ?: ""}"
        }
        if (key != lastLoggedDecision) {
            lastLoggedDecision = key
            when (decision) {
                is PowerDecision.Paused -> EventLog.warn(
                    "Minado en pausa: ${decision.reason} (umbrales batería: pausa ${settings.tempPauseC} °C, reanuda ${settings.tempResumeC} °C)",
                )
                is PowerDecision.Run -> EventLog.info(
                    "Potencia: ${decision.activeThreads} hilos, ciclo ${decision.dutyPercent} %" +
                        (decision.note?.let { " · $it" } ?: ""),
                )
            }
        }
    }

    /** Como mucho una entrada por [key] cada 30 s para mensajes repetitivos. */
    private fun logThrottled(key: String, level: com.btcminer.pixel.data.LogLevel, text: String) {
        val now = SystemClock.elapsedRealtime()
        val last = throttleLast[key]
        if (last != null && now - last < THROTTLE_MS) return
        throttleLast[key] = now
        EventLog.log(level, text)
    }

    private fun rateOver(windowMs: Long): Double {
        val last = points.lastOrNull() ?: return 0.0
        val first = points.firstOrNull { last.timeMs - it.timeMs <= windowMs } ?: return 0.0
        val dt = last.timeMs - first.timeMs
        if (dt <= 0) return 0.0
        return (last.total - first.total).coerceAtLeast(0L) * 1000.0 / dt
    }

    private fun processShares() {
        val arr = NativeMiner.pollShares()
        val tgt = target
        var i = 0
        while (i + 2 < arr.size) {
            val thread = arr[i].toInt()
            val gen = arr[i + 1]
            val nonce = arr[i + 2].toInt()
            i += 3
            if (gen < minValidGeneration) {
                logThrottled("share-stale", LogLevel.INFO, "Share obsoleto descartado (trabajo ya reemplazado)")
                continue // obsoleto
            }
            val a = assignments[key(gen, thread)] ?: continue
            if (tgt == null || !connected) continue
            if (!verifyShare(a.prefix, nonce, tgt)) {
                Log.w(TAG, "share descartado: no supera la verificación local (thread=$thread gen=$gen)")
                logThrottled("share-discard", LogLevel.WARN, "Share descartado: no supera la verificación local (hilo $thread)")
                continue
            }
            EventLog.info("Share encontrado: hilo $thread, nonce ${JobBuilder.nonceToHex(nonce)}, verificado localmente")
            val id = client?.submit(a.jobId, a.extranonce2Hex, a.ntimeHex, JobBuilder.nonceToHex(nonce)) ?: continue
            pendingSubmits.add(id)
            submitTimes[id] = SystemClock.elapsedRealtime()
            sharesSubmitted++
            EventLog.info("Share enviado al pool (job ${a.jobId}, id $id)")
        }
    }

    private fun pollHashes() {
        val raw = NativeMiner.pollSamples()
        val fresh = ArrayList<HashSample>()
        var off = 0
        while (off + 32 <= raw.size) {
            val h = raw.copyOfRange(off, off + 32)
            off += 32
            val d = difficultyOfHash(h)
            if (d.isFinite()) fresh.add(HashSample(h.toHex(), d))
        }
        val bh = NativeMiner.bestHash()
        val bestSample = if (bh.size == 32 && bh.any { it != 0xFF.toByte() }) {
            difficultyOfHash(bh).takeIf { it.isFinite() }?.let { HashSample(bh.toHex(), it) }
        } else null
        if (fresh.isNotEmpty()) recent = (fresh.asReversed() + recent).take(RECENT_COUNT)
        if (fresh.isNotEmpty() || bestSample != null) {
            val merged = (best + fresh + listOfNotNull(bestSample))
                .distinctBy { it.hashHex }
                .sortedByDescending { it.difficulty }
                .take(BEST_COUNT)
            best = merged
            bestDifficulty = maxOf(bestDifficulty, merged.firstOrNull()?.difficulty ?: 0.0)
        }
    }

    // ---- Entradas del sistema ----

    private class Battery(val tempC: Float, val pct: Int, val charging: Boolean)

    private fun readBattery(): Battery {
        val i = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return Battery(Float.NaN, -1, false)
        val rawTemp = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
        return Battery(
            tempC = if (rawTemp == Int.MIN_VALUE) Float.NaN else rawTemp / 10f,
            pct = pct,
            charging = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0,
        )
    }

    private fun isOnWifi(): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    private companion object {
        const val TAG = "MiningService"
        const val THREADS = 8
        const val MAX_EXTRANONCE2_SIZE = 32
        const val POLL_MS = 500L
        const val WAKELOCK_MS = 10 * 60 * 1000L
        const val RATE_WINDOW_MS = 3_000L
        const val AVG_WINDOW_MS = 300_000L
        const val HISTORY_SECONDS = 60
        const val RECENT_COUNT = 10
        const val BEST_COUNT = 20
        const val HEADROOM_FORECAST_S = 10
        const val THROTTLE_MS = 30_000L
    }
}
