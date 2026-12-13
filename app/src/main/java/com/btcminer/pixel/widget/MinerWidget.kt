package com.btcminer.pixel.widget

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.glance.action.ActionParameters
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.action.Action
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.action.actionStartService
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.updateAll
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxHeight
import androidx.glance.layout.padding
import androidx.glance.layout.height
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import com.btcminer.pixel.MainActivity
import com.btcminer.pixel.data.MinerStats
import com.btcminer.pixel.data.StatsRepository
import com.btcminer.pixel.service.MiningService
import com.btcminer.pixel.ui.formatHashrate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.Locale

/** Widget de pantalla de inicio (2x1, ampliable a 3x1): hashrate, estado, temperatura, shares/pares y boton. */
class MinerWidget : GlanceAppWidget() {
    override val sizeMode = SizeMode.Responsive(setOf(NARROW, WIDE))

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val notifOk = context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        provideContent {
            // Se lee dentro de la composicion para que cada update() (servicio o boton) muestre valores actuales.
            val stats by StatsRepository.stats.collectAsState()
            GlanceTheme { Content(context, stats, notifOk) }
        }
    }

    @Composable
    private fun Content(context: Context, stats: MinerStats, notifOk: Boolean) {
        val wide = androidx.glance.LocalSize.current.width >= WIDE.width
        val running = stats.running
        val state = when {
            running && stats.paused -> "Pausado"
            running -> "Minando"
            else -> "Detenido"
        }
        val temp = if (running && !stats.batteryTempC.isNaN()) String.format(ES, "%.1f °C", stats.batteryTempC) else "— °C"
        val hash = if (running) formatHashrate(stats.hashrateNow) else "—"
        val counter = when {
            !running -> "—"
            stats.soloMode -> "${stats.peersConnected ?: 0} pares"
            else -> "${stats.accepted} shares"
        }
        val line2 = if (wide) "$state · $temp · $counter" else "$state · $temp"
        val openApp = actionStartActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val buttonAction: Action = when {
            running -> actionStartService(MiningService.stopIntent(context), isForegroundService = false)
            notifOk -> actionStartService(MiningService.startIntent(context), isForegroundService = true)
            else -> openApp // sin permiso de notificaciones se pide desde la app
        }
        Box(
            modifier = GlanceModifier.fillMaxSize().background(GlanceTheme.colors.widgetBackground).clickable(openApp),
            contentAlignment = Alignment.TopStart,
        ) {
        Row(
            modifier = GlanceModifier.fillMaxSize().padding(start = 20.dp, end = 10.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = GlanceModifier.defaultWeight()) {
                Text(hash, maxLines = 1, style = TextStyle(color = GlanceTheme.colors.onSurface, fontSize = 15.sp, fontWeight = FontWeight.Bold))
                Text(line2, maxLines = 1, style = TextStyle(color = GlanceTheme.colors.onSurfaceVariant, fontSize = 11.sp))
                if (!wide) Text(counter, maxLines = 1, style = TextStyle(color = GlanceTheme.colors.onSurfaceVariant, fontSize = 11.sp))
            }
            Spacer(GlanceModifier.width(6.dp))
            Box(
                modifier = GlanceModifier.fillMaxHeight().width(if (wide) 64.dp else 40.dp).padding(vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = GlanceModifier.fillMaxSize().cornerRadius(8.dp)
                        .background(if (running) GlanceTheme.colors.error else GlanceTheme.colors.primary)
                        .clickable(buttonAction),
                    contentAlignment = Alignment.Center,
                ) {
                    val label = if (wide) (if (running) "Detener" else "Iniciar") else (if (running) "■" else "▶")
                    Text(
                        label,
                        style = TextStyle(
                            color = if (running) GlanceTheme.colors.onError else GlanceTheme.colors.onPrimary,
                            fontSize = 12.sp, fontWeight = FontWeight.Bold,
                        ),
                    )
                }
            }
        }
        // Boton de refrescar, arriba a la izquierda.
        Box(
            modifier = GlanceModifier.width(20.dp).height(20.dp).clickable(actionRunCallback<RefreshWidgetAction>()),
            contentAlignment = Alignment.Center,
        ) {
            Text("⟳", style = TextStyle(color = GlanceTheme.colors.onSurfaceVariant, fontSize = 13.sp, fontWeight = FontWeight.Bold))
        }
        }
    }

    private companion object {
        val NARROW = DpSize(110.dp, 40.dp)
        val WIDE = DpSize(180.dp, 40.dp)
        val ES: Locale = Locale.forLanguageTag("es-ES")
    }
}

/** Boton ⟳ del widget: redibuja con los valores actuales de [StatsRepository]. */
class RefreshWidgetAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        MinerWidget().update(context, glanceId)
    }
}

class MinerWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = MinerWidget()
}

/** El servicio llama a [request]; se limita a una actualizacion cada ~5 s salvo [force] (cambio de estado). */
object MinerWidgetUpdater {
    private const val MIN_INTERVAL_MS = 5_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var lastMs = 0L

    fun request(context: Context, force: Boolean = false) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && now - lastMs < MIN_INTERVAL_MS) return
        lastMs = now
        val app = context.applicationContext
        scope.launch {
            runCatching {
                if (GlanceAppWidgetManager(app).getGlanceIds(MinerWidget::class.java).isNotEmpty()) {
                    MinerWidget().updateAll(app)
                }
            }
        }
    }
}
