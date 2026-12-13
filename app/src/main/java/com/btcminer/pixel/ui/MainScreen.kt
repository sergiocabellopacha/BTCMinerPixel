package com.btcminer.pixel.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.btcminer.pixel.btc.AddressType
import com.btcminer.pixel.btc.AddressValidator
import com.btcminer.pixel.btc.BtcNetwork
import com.btcminer.pixel.btc.shortForm
import com.btcminer.pixel.data.EventLog
import com.btcminer.pixel.data.LogEntry
import com.btcminer.pixel.data.LogLevel
import com.btcminer.pixel.data.MinerSettings
import com.btcminer.pixel.data.Estimates
import com.btcminer.pixel.data.MinerStats
import com.btcminer.pixel.data.MiningMode
import com.btcminer.pixel.data.PoolPresets
import com.btcminer.pixel.data.PowerProfile
import com.btcminer.pixel.data.UserMode
import com.btcminer.pixel.service.PowerGovernor
import com.btcminer.pixel.solo.BlockBuilder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

private val TAB_TITLES = listOf("Panel", "Mejores hashes", "Ajustes", "Registro")
private const val HISTORY_POINTS = 60

@Composable
fun MainScreen(vm: MainViewModel, onRequestIgnoreBattery: () -> Unit) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val stats by vm.stats.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val s = settings

    Scaffold { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            TabRow(selectedTabIndex = tab) {
                TAB_TITLES.forEachIndexed { i, title ->
                    Tab(selected = tab == i, onClick = { tab = i }, text = { Text(title, maxLines = 1) })
                }
            }
            if (s == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            } else {
                when (tab) {
                    0 -> PanelTab(s, stats, vm)
                    1 -> BestHashesTab(stats)
                    3 -> LogTab()
                    else -> SettingsTab(s, vm, onRequestIgnoreBattery)
                }
            }
        }
    }
}

// ---------------------------------------------------------------- Panel

@Composable
private fun PanelTab(settings: MinerSettings, stats: MinerStats, vm: MainViewModel) {
    val solo = settings.miningMode == MiningMode.SOLO
    val addressOk = if (solo) BlockBuilder.addressError(settings.address) == null
    else PoolPresets.identityValid(settings) && PoolPresets.poolValid(settings)
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Estado, temperatura y bateria
        Row(verticalAlignment = Alignment.CenterVertically) {
            val dot = when {
                !stats.running -> Color.Gray
                stats.paused -> Color(0xFFFFB300)
                else -> Color(0xFF43A047)
            }
            Box(Modifier.size(12.dp).clip(CircleShape).background(dot))
            Spacer(Modifier.size(8.dp))
            Text(
                if (stats.running && stats.paused) "Pausado" else if (stats.running) "Minando" else "Detenido",
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.weight(1f))
            val temp = if (stats.batteryTempC.isNaN()) "— °C" else String.format(Locale.forLanguageTag("es-ES"), "%.1f °C", stats.batteryTempC)
            val pct = if (stats.batteryPct < 0) "— %" else "${stats.batteryPct} %"
            Text("$temp  $pct" + if (stats.charging) " (cargando)" else "", style = MaterialTheme.typography.bodyMedium)
        }
        Text(stats.connectionState, style = MaterialTheme.typography.bodySmall)
        if (solo) SoloCard(stats)
        if (stats.throttledReason.isNotEmpty()) {
            Text(stats.throttledReason, color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.bodyMedium)
        }
        if (stats.thermalStatus > 0) {
            Text("Estado térmico del sistema: nivel ${stats.thermalStatus}", style = MaterialTheme.typography.bodySmall)
        }
        stats.errorMessage?.let { msg ->
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                Text(msg, Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onErrorContainer)
            }
        }

        // Hashrate
        val rate = scaleHashrate(stats.hashrateNow)
        Row(verticalAlignment = Alignment.Bottom) {
            Text(rate.value, style = MaterialTheme.typography.displayLarge, fontWeight = FontWeight.Bold)
            Text(" ${rate.unit}", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(bottom = 8.dp))
        }
        Sparkline(stats.hashrateHistory, Modifier.fillMaxWidth().height(80.dp))
        Text("Últimos 60 s · Media 5 min: ${formatHashrate(stats.hashrateAvg5min)}", style = MaterialTheme.typography.bodyMedium)

        if (!solo) Text("Shares: ${stats.accepted} aceptados · ${stats.rejected} rechazados", style = MaterialTheme.typography.bodyLarge)
        estimateRows(stats).forEach { (k, v) -> Text("$k: $v", style = MaterialTheme.typography.bodyMedium) }
        Text(
            "Mejor dificultad: ${formatDifficulty(stats.bestDifficulty)} · " +
                (if (solo) "Dificultad de la red: " else "Dificultad del pool: ") + formatDifficulty(stats.currentDifficulty),
            style = MaterialTheme.typography.bodyMedium,
        )

        HorizontalDivider()
        Text("Hashes (muestra en vivo)", style = MaterialTheme.typography.titleSmall)
        if (stats.recentSamples.isEmpty()) {
            Text("Sin muestras todavía.", style = MaterialTheme.typography.bodySmall)
        } else {
            stats.recentSamples.forEach { h ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(shortHash(h.hashHex), fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                    Text("diff ${formatDifficulty(h.difficulty)}", fontSize = 13.sp)
                }
            }
        }

        HorizontalDivider()
        DetailCard(stats)

        HorizontalDivider()
        PowerSection(settings, stats, vm)

        Button(
            onClick = { if (stats.running) vm.stopMining() else vm.startMining() },
            enabled = stats.running || addressOk,
            modifier = Modifier.fillMaxWidth().height(56.dp),
            colors = if (stats.running) ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error) else ButtonDefaults.buttonColors(),
        ) { Text(if (stats.running) "DETENER" else "INICIAR") }
        if (!stats.running && !addressOk) {
            Text(
                if (solo) BlockBuilder.addressError(settings.address) ?: ""
                else if (PoolPresets.resolve(settings).userMode == UserMode.ACCOUNT) "Configura un usuario de cuenta y un pool válidos en Ajustes para poder iniciar."
                else "Configura una dirección BTC válida y un pool válido en Ajustes para poder iniciar.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun SoloCard(stats: MinerStats) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Solo propio", style = MaterialTheme.typography.titleSmall)
            Text(
                "Pares: ${stats.peersConnected ?: 0}" + (stats.peersTarget?.let { " / $it" } ?: ""),
                style = MaterialTheme.typography.bodyLarge,
            )
            Text("Altura: ${stats.tipHeight?.toString() ?: "—"}", style = MaterialTheme.typography.bodyLarge)
            Text("Acuerdo: ${stats.tipAgreement ?: "—"}", style = MaterialTheme.typography.bodyLarge)
            val since = stats.soloMiningSinceMs
            val elapsed = if (since > 0L) " · desde hace ${formatElapsed(System.currentTimeMillis() - since)}" else ""
            Text("Estado: ${stats.soloState.ifEmpty { "—" }}$elapsed", style = MaterialTheme.typography.bodyMedium)
            if (stats.soloIncludeTxs) {
                Text("Transacciones en el pool: ${stats.soloTxPool}", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "Incluidas en el bloque actual: ${stats.soloTxIncluded} · ${stats.soloTxWeight} WU",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text("Comisiones reclamadas: ${stats.soloTxFeesSats} sats", style = MaterialTheme.typography.bodyMedium)
            }
            Text("Bloques encontrados: ${stats.blocksFound}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            stats.lastBlockHash?.let { Text(it, fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
        }
    }
}

@Composable
private fun PowerSection(settings: MinerSettings, stats: MinerStats, vm: MainViewModel) {
    Text("Potencia", style = MaterialTheme.typography.titleSmall)
    val chipLabels = mapOf(
        PowerProfile.ECO to "Eco",
        PowerProfile.EQUILIBRADO to "Equil.",
        PowerProfile.MAXIMO to "Máx.",
        PowerProfile.PERSONALIZADO to "Pers.",
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PowerProfile.entries.forEach { p ->
            FilterChip(
                selected = settings.profile == p,
                onClick = { vm.update { it.copy(profile = p) } },
                label = { Text(chipLabels.getValue(p), maxLines = 1) },
                modifier = Modifier.weight(1f),
            )
        }
    }
    val (baseThreads, baseDuty) = PowerGovernor.baseFor(settings)
    val shownThreads = if (stats.running && stats.threads > 0) stats.threads else baseThreads
    val shownDuty = if (stats.running && stats.duty > 0) stats.duty else baseDuty
    Text("Hilos $shownThreads · Ciclo $shownDuty %", style = MaterialTheme.typography.bodyMedium)
    if (settings.profile == PowerProfile.ECO) {
        Text(
            "Eco intenta fijar los hilos a los núcleos 0-3 (se asume que son los pequeños); el sistema puede ignorarlo.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
    if (settings.profile == PowerProfile.PERSONALIZADO) {
        IntSlider("Hilos", settings.customThreads, 1..8, 1, "") { v -> vm.update { it.copy(customThreads = v) } }
        IntSlider("Ciclo de trabajo", settings.customDuty, 10..100, 5, " %") { v -> vm.update { it.copy(customDuty = v) } }
    }
}

@Composable
private fun Sparkline(values: List<Double>, modifier: Modifier) {
    val lineColor = MaterialTheme.colorScheme.primary
    val fillColor = lineColor.copy(alpha = 0.18f)
    val baseColor = MaterialTheme.colorScheme.outlineVariant
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        drawLine(baseColor, Offset(0f, h), Offset(w, h), strokeWidth = 1.dp.toPx())
        if (values.size < 2) return@Canvas
        val maxV = max(values.max(), 1.0)
        val step = w / (HISTORY_POINTS - 1)
        val n = values.size
        val line = Path()
        val fill = Path()
        for (i in 0 until n) {
            val x = w - (n - 1 - i) * step
            val y = (h - (values[i] / maxV * (h - 4.dp.toPx())).toFloat()).coerceIn(0f, h)
            if (i == 0) {
                line.moveTo(x, y)
                fill.moveTo(x, h)
                fill.lineTo(x, y)
            } else {
                line.lineTo(x, y)
                fill.lineTo(x, y)
            }
        }
        fill.lineTo(w, h)
        fill.close()
        drawPath(fill, fillColor)
        drawPath(line, lineColor, style = Stroke(width = 2.dp.toPx()))
    }
}

// ---------------------------------------------------------------- Mejores hashes

@Composable
private fun BestHashesTab(stats: MinerStats) {
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Text("Récord de dificultad: ${formatDifficulty(stats.bestDifficulty)}", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(8.dp))
        if (stats.bestHashes.isEmpty()) {
            Text("Aún no hay hashes. Inicia el minado.", style = MaterialTheme.typography.bodyMedium)
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(stats.bestHashes, key = { it.hashHex }) { h ->
                    Column {
                        Text(h.hashHex, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                        Text("dificultad ${formatDifficulty(h.difficulty)}", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------- Ajustes

@Composable
private fun SettingsTab(settings: MinerSettings, vm: MainViewModel, onRequestIgnoreBattery: () -> Unit) {
    val ctx = LocalContext.current
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val solo = settings.miningMode == MiningMode.SOLO
        ModeSelector(settings, vm)
        HorizontalDivider()
        val pool = PoolPresets.resolve(settings)
        val isAccount = !solo && pool.userMode == UserMode.ACCOUNT
        if (!solo) {
            PoolSelector(settings, vm)
            HorizontalDivider()
        }
        DiagnosticsCard(settings)
        HorizontalDivider()
        if (solo) {
            AddressSection(settings, vm, ctx, solo = true)
            HorizontalDivider()
            SoloSection(settings, vm)
        } else if (isAccount) {
            Text("Usuario del pool (cuenta)", style = MaterialTheme.typography.titleMedium)
            var acc by remember { mutableStateOf(settings.account) }
            val accOk = PoolPresets.isValidAccount(acc)
            OutlinedTextField(
                value = acc,
                onValueChange = { acc = it; vm.update { s -> s.copy(account = it.trim()) } },
                label = { Text("Usuario del pool (cuenta)") },
                singleLine = true,
                isError = acc.isNotBlank() && !accOk,
                supportingText = {
                    when {
                        acc.isBlank() -> Text("Escribe el nombre de tu cuenta en el pool.")
                        accOk -> Text("Usuario stratum: ${PoolPresets.stratumUsername(acc, settings.worker.trim().ifEmpty { "pixel9pro" })}")
                        else -> Text("La cuenta no puede contener espacios.")
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                "El pago se configura en la web del pool (dirección de cobro, umbrales, etc.); esta app no lo gestiona.",
                style = MaterialTheme.typography.bodySmall,
            )
        } else {
            AddressSection(settings, vm, ctx)
        }

        HorizontalDivider()
        if (!solo) {
            Text("Worker y contraseña", style = MaterialTheme.typography.titleMedium)
            CommitTextField("Worker", settings.worker) { v -> vm.update { it.copy(worker = v.trim()) } }
            CommitTextField("Contraseña del pool", settings.password) { v -> vm.update { it.copy(password = v) } }
        }
        Text("Los cambios de modo, dirección y pool se aplican al volver a iniciar el minado.", style = MaterialTheme.typography.bodySmall)

        HorizontalDivider()
        Text("Reglas automáticas", style = MaterialTheme.typography.titleMedium)
        SwitchRow("Solo cargando", settings.onlyCharging) { v -> vm.update { it.copy(onlyCharging = v) } }
        SwitchRow("Solo con wifi", settings.onlyWifi) { v -> vm.update { it.copy(onlyWifi = v) } }
        IntSlider("Batería mínima (sin cargador)", settings.minBatteryPct, 0..100, 5, " %") { v -> vm.update { it.copy(minBatteryPct = v) } }
        IntSlider("Pausar a", settings.tempPauseC, 36..50, 1, " °C") { v ->
            vm.update { it.copy(tempPauseC = v, tempResumeC = minOf(it.tempResumeC, v - 1)) }
        }
        IntSlider("Reanudar a", settings.tempResumeC, 25..49, 1, " °C") { v ->
            vm.update { it.copy(tempResumeC = minOf(v, it.tempPauseC - 1)) }
        }
        Text("Además se respeta el ahorro de energía y el estado térmico del sistema.", style = MaterialTheme.typography.bodySmall)

        HorizontalDivider()
        Text("Segundo plano", style = MaterialTheme.typography.titleMedium)
        OutlinedButton(onClick = onRequestIgnoreBattery) { Text("Excluir de la optimización de batería") }
    }
}

@Composable
private fun AddressSection(settings: MinerSettings, vm: MainViewModel, ctx: Context, solo: Boolean = false) {
    Text("Dirección BTC de recompensa", style = MaterialTheme.typography.titleMedium)
    var addr by remember { mutableStateOf(settings.address) }
    val result = remember(addr) { AddressValidator.validate(addr.trim()) }
    OutlinedTextField(
        value = addr,
        onValueChange = { addr = it; vm.update { s -> s.copy(address = it.trim()) } },
        label = { Text("Dirección pública (bc1…, 1…, 3…)") },
        isError = addr.isNotBlank() && !result.valid,
        supportingText = {
            when {
                addr.isBlank() -> Text("Pega o escribe tu dirección pública.")
                result.valid -> Text("Dirección válida")
                else -> Text("Dirección no válida (comprueba el checksum)")
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedButton(onClick = {
        readClipboard(ctx)?.trim()?.takeIf { it.isNotEmpty() }?.let { clip ->
            addr = clip
            vm.update { s -> s.copy(address = clip) }
        }
    }) { Text("Pegar del portapapeles") }

    if (result.valid) {
        Card {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Confirma tu dirección: ${shortForm(addr.trim())}", fontWeight = FontWeight.Bold)
                Text(addr.trim(), fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                Text("Tipo: ${typeLabel(result.type)} · Red: ${if (result.network == BtcNetwork.TESTNET) "testnet" else "mainnet"}", style = MaterialTheme.typography.bodySmall)
                Text("Una dirección equivocada hace perder los fondos. Compárala carácter a carácter.", style = MaterialTheme.typography.bodySmall)
            }
        }
        if (result.network == BtcNetwork.TESTNET) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                Text(
                    if (solo) "Error: es una dirección de TESTNET. Solo propio solo admite direcciones de mainnet (1…, 3…, bc1…); no podrás iniciar."
                    else "Aviso: es una dirección de TESTNET. Los pools de mainnet (como solo.ckpool.org) pagan en mainnet, " +
                        "así que cualquier recompensa no llegaría a esta dirección.",
                    Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }
    }
    Text(
        "Esta app solo necesita una dirección pública. Nunca introduzcas claves privadas ni frases semilla.",
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
private fun ModeSelector(settings: MinerSettings, vm: MainViewModel) {
    Text("Modo de minado", style = MaterialTheme.typography.titleMedium)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(
            selected = settings.miningMode == MiningMode.POOL,
            onClick = { vm.update { it.copy(miningMode = MiningMode.POOL) } },
            label = { Text("Pool", maxLines = 1) },
            modifier = Modifier.weight(1f),
        )
        FilterChip(
            selected = settings.miningMode == MiningMode.SOLO,
            onClick = { vm.update { it.copy(miningMode = MiningMode.SOLO) } },
            label = { Text("Solo propio", maxLines = 1) },
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun SoloSection(settings: MinerSettings, vm: MainViewModel) {
    Text("Etiqueta del bloque", style = MaterialTheme.typography.titleMedium)
    var tag by remember { mutableStateOf(settings.soloTag) }
    OutlinedTextField(
        value = tag,
        onValueChange = { v ->
            val clean = BlockBuilder.sanitizeTag(v)
            tag = clean
            vm.update { it.copy(soloTag = clean) }
        },
        label = { Text("Etiqueta (opcional)") },
        singleLine = true,
        supportingText = { Text("Etiqueta opcional escrita en el bloque (ASCII, máx. 32)") },
        modifier = Modifier.fillMaxWidth(),
    )
    SwitchRow("Incluir transacciones del mempool (experimental)", settings.soloIncludeTxs) { v -> vm.update { it.copy(soloIncludeTxs = v) } }
    Text(
        "Más datos y batería: las transacciones se reciben por P2P y las comisiones se verifican con 2 APIs. " +
            "Un fallo produciría un bloque inválido (la probabilidad de llegar a minar uno es prácticamente nula). " +
            "Se aplica al volver a iniciar el minado.",
        style = MaterialTheme.typography.bodySmall,
    )
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Solo propio: lo que debes saber", fontWeight = FontWeight.Bold)
            Text("• La probabilidad de encontrar un bloque es prácticamente nula con este hashrate.", style = MaterialTheme.typography.bodySmall)
            Text(
                if (settings.soloIncludeTxs) "• El bloque incluiría transacciones del mempool (experimental)."
                else "• El bloque solo contendría la transacción coinbase (sin comisiones).",
                style = MaterialTheme.typography.bodySmall,
            )
            Text("• Se necesita conexión a internet.", style = MaterialTheme.typography.bodySmall)
            Text("• La red se consulta por P2P y varias APIs.", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun PoolSelector(settings: MinerSettings, vm: MainViewModel) {
    Text("Pool", style = MaterialTheme.typography.titleMedium)
    val isCustom = PoolPresets.byId(settings.poolPresetId) == null
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(vertical = 4.dp)) {
            PoolPresets.presets.forEach { p ->
                PoolOptionRow(p.name, p.description, selected = settings.poolPresetId == p.id) {
                    vm.update { it.copy(poolPresetId = p.id) }
                }
            }
            PoolOptionRow(PoolPresets.CUSTOM_NAME, PoolPresets.CUSTOM_DESCRIPTION, selected = isCustom) {
                vm.update { it.copy(poolPresetId = PoolPresets.CUSTOM_ID) }
            }
        }
    }
    val pool = PoolPresets.resolve(settings)
    if (!isCustom) {
        Text("Host: ${pool.host}", style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
        Text("Puerto: ${pool.port}", style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
        Text("TLS: ${if (pool.tls) "sí" else "no"}", style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
    } else {
        var host by remember { mutableStateOf(settings.customHost) }
        val hostNorm = PoolPresets.normalizeHost(host)
        OutlinedTextField(
            value = host,
            onValueChange = { host = it; vm.update { s -> s.copy(customHost = PoolPresets.normalizeHost(it)) } },
            label = { Text("Host") },
            singleLine = true,
            isError = hostNorm.isEmpty() || hostNorm.any { it.isWhitespace() },
            supportingText = { Text("Sin prefijo (se quita «stratum+tcp://» si lo pegas).") },
            modifier = Modifier.fillMaxWidth(),
        )
        var portText by remember { mutableStateOf(settings.customPort.toString()) }
        val portVal = portText.trim().toIntOrNull()
        OutlinedTextField(
            value = portText,
            onValueChange = { portText = it; it.trim().toIntOrNull()?.takeIf(PoolPresets::isValidPort)?.let { p -> vm.update { s -> s.copy(customPort = p) } } },
            label = { Text("Puerto") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            isError = portVal == null || !PoolPresets.isValidPort(portVal),
            supportingText = { Text("Entre 1 y 65535.") },
            modifier = Modifier.fillMaxWidth(),
        )
        SwitchRow("TLS (stratum+ssl)", settings.customTls) { v -> vm.update { it.copy(customTls = v) } }
        Text("El pool identifica al minero por:", style = MaterialTheme.typography.bodyMedium)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = settings.userMode == UserMode.ADDRESS,
                onClick = { vm.update { it.copy(userMode = UserMode.ADDRESS) } },
                label = { Text("Dirección BTC", maxLines = 1) },
                modifier = Modifier.weight(1f),
            )
            FilterChip(
                selected = settings.userMode == UserMode.ACCOUNT,
                onClick = { vm.update { it.copy(userMode = UserMode.ACCOUNT) } },
                label = { Text("Usuario de cuenta", maxLines = 1) },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun PoolOptionRow(name: String, description: String, selected: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onSelect).padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onSelect)
        Column(Modifier.weight(1f).padding(start = 4.dp)) {
            Text(name, fontWeight = FontWeight.Bold)
            Text(description, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun CommitTextField(
    label: String,
    initial: String,
    keyboardType: KeyboardType = KeyboardType.Text,
    onCommit: (String) -> Unit,
) {
    var text by remember { mutableStateOf(initial) }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it; onCommit(it) },
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

/** Slider entero con paso; el valor se guarda al soltar. */
@Composable
private fun IntSlider(label: String, value: Int, range: IntRange, step: Int, unit: String, onCommit: (Int) -> Unit) {
    var v by remember(value) { mutableFloatStateOf(value.toFloat()) }
    Column {
        Text("$label: ${v.roundToInt()}$unit", style = MaterialTheme.typography.bodyMedium)
        Slider(
            value = v,
            onValueChange = { v = it },
            onValueChangeFinished = { onCommit(snap(v, range, step)) },
            valueRange = range.first.toFloat()..range.last.toFloat(),
            steps = ((range.last - range.first) / step - 1).coerceAtLeast(0),
        )
    }
}

private fun snap(v: Float, range: IntRange, step: Int): Int =
    (range.first + ((v - range.first) / step).roundToInt() * step).coerceIn(range.first, range.last)

private fun typeLabel(t: AddressType?): String = when (t) {
    AddressType.P2PKH -> "P2PKH (legacy)"
    AddressType.P2SH -> "P2SH"
    AddressType.P2WPKH -> "SegWit P2WPKH"
    AddressType.P2WSH -> "SegWit P2WSH"
    AddressType.P2TR -> "Taproot P2TR"
    null -> "—"
}

private fun readClipboard(ctx: Context): String? {
    val cm = ctx.getSystemService(ClipboardManager::class.java) ?: return null
    val clip = cm.primaryClip ?: return null
    if (clip.itemCount == 0) return null
    return clip.getItemAt(0).coerceToText(ctx)?.toString()
}

// ---------------------------------------------------------------- Estado detallado

private fun formatDuration(ms: Long): String {
    val t = (ms / 1000).coerceAtLeast(0)
    val h = t / 3600
    val m = (t % 3600) / 60
    val sec = t % 60
    return if (h > 0) String.format(Locale.ROOT, "%d h %02d min %02d s", h, m, sec)
    else String.format(Locale.ROOT, "%d min %02d s", m, sec)
}

private fun formatCount(n: Long): String = String.format(Locale.forLanguageTag("es-ES"), "%,d", n)

@Composable
private fun DetailCard(stats: MinerStats) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                Modifier.fillMaxWidth().clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Estado detallado", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                Text(if (expanded) "▲" else "▼")
            }
            if (expanded) {
                val rows = buildList<Pair<String, String?>> {
                    add("Pool" to stats.poolHostPort.ifEmpty { null })
                    add("Conectado desde" to stats.connectedSinceMs?.let { formatClock(it) })
                    add("Tiempo conectado" to if (stats.connectedSinceMs != null) formatDuration(stats.uptimeMs) else null)
                    add("Reconexiones" to if (stats.running) stats.reconnectCount.toString() else null)
                    add("Latencia último share" to stats.lastShareLatencyMs?.let { "$it ms" })
                    add("Latencia media" to stats.avgShareLatencyMs?.let { "$it ms" })
                    add("Trabajos recibidos" to if (stats.running || stats.jobsReceived > 0) stats.jobsReceived.toString() else null)
                    add("Último trabajo" to stats.lastJobId)
                    add("Último clean" to stats.lastCleanJobs?.let { if (it) "sí" else "no" })
                    add("Extranonce1" to stats.extranonce1)
                    add("Tamaño extranonce2" to stats.extranonce2Size?.let { "$it bytes" })
                    add("Shares enviados" to stats.sharesSubmitted.toString())
                    add("Último rechazo" to stats.lastRejectReason)
                    add(
                        "Rechazos por motivo" to
                            stats.rejectReasons.entries.joinToString("\n") { "${it.key}: ${it.value}" }.ifEmpty { null },
                    )
                    estimateRows(stats).forEach { add(it.first to it.second) }
                    add("Hashes totales" to formatCount(stats.totalHashes))
                    add("Tiempo en marcha" to if (stats.running) formatDuration(stats.runningTimeMs) else null)
                    add("Motor" to stats.engineImpl.ifEmpty { null })
                    add("Hilos activos" to stats.threads.toString())
                    add("Ciclo de trabajo" to "${stats.duty} %")
                    add("Motivo de pausa" to stats.throttledReason.ifEmpty { null })
                    if (stats.peersConnected != null) {
                        add("Pares" to "${stats.peersConnected}" + (stats.peersTarget?.let { " / $it" } ?: ""))
                    }
                    if (stats.peersConnected != null) add("Altura" to stats.tipHeight?.toString())
                    if (stats.peersConnected != null) add("Acuerdo" to stats.tipAgreement)
                }
                rows.forEach { (k, v) ->
                    if (v != null) {
                        Row(Modifier.fillMaxWidth()) {
                            Text(k, Modifier.weight(0.45f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(v, Modifier.weight(0.55f), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                        }
                    }
                }
            }
        }
    }
}

/** Estimaciones (medias, no garantias) con la dificultad actual y la media de 5 min. */
private fun estimateRows(stats: MinerStats): List<Pair<String, String>> {
    val missing = if (stats.running) "calculando…" else "—"
    val seconds = Estimates.expectedSeconds(stats.currentDifficulty, stats.hashrateAvg5min)
    val time = if (seconds == null) missing else "≈ " + Estimates.formatDuration(seconds)
    val prob = if (seconds == null) missing else Estimates.formatProbability(Estimates.probabilityIn24h(seconds))
    return if (stats.soloMode) listOf(
        "Tiempo medio por bloque (dificultad de la red)" to time,
        "Prob. de ≥1 bloque en 24 h" to prob,
        "Nota" to "es una media estadística, no una garantía",
    ) else listOf(
        "Tiempo medio por share (dificultad del pool)" to time,
        "Prob. de ≥1 share en 24 h" to prob,
        "Nota" to "es una media estadística, no una garantía",
    )
}

private fun formatClock(ms: Long): String = SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date(ms))

// ---------------------------------------------------------------- Registro

@Composable
private fun LogTab() {
    val ctx = LocalContext.current
    val entries by EventLog.entries.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    LaunchedEffect(entries.size, entries.lastOrNull()?.timeMs) {
        if (entries.isNotEmpty()) listState.scrollToItem(entries.size - 1)
    }
    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = { copyLog(ctx, entries) }, enabled = entries.isNotEmpty()) { Text("Copiar todo") }
            OutlinedButton(onClick = { EventLog.clear() }, enabled = entries.isNotEmpty()) { Text("Limpiar") }
            Spacer(Modifier.weight(1f))
            Text("${entries.size} / ${EventLog.MAX_ENTRIES}", style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.height(8.dp))
        if (entries.isEmpty()) {
            Text("Sin eventos todavía.", style = MaterialTheme.typography.bodyMedium)
        } else {
            val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.ROOT) }
            LazyColumn(Modifier.fillMaxSize(), state = listState, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                items(entries.size) { i ->
                    val e = entries[i]
                    val color = when (e.level) {
                        LogLevel.INFO -> MaterialTheme.colorScheme.onSurface
                        LogLevel.WARN -> Color(0xFFFFB300)
                        LogLevel.ERROR -> MaterialTheme.colorScheme.error
                    }
                    Text(
                        "${fmt.format(Date(e.timeMs))}  ${e.text}",
                        color = color, fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                    )
                }
            }
        }
    }
}

private fun copyLog(ctx: Context, entries: List<LogEntry>) {
    val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
    val text = entries.joinToString("\n") { "${fmt.format(Date(it.timeMs))} [${it.level}] ${it.text}" }
    val cm = ctx.getSystemService(ClipboardManager::class.java) ?: return
    cm.setPrimaryClip(ClipData.newPlainText("Registro BTC Miner", text))
}
