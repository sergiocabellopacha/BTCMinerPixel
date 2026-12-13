package com.btcminer.pixel.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.btcminer.pixel.data.MinerSettings
import com.btcminer.pixel.data.PoolPresets
import com.btcminer.pixel.diag.DiagPool
import com.btcminer.pixel.diag.DiagResult
import com.btcminer.pixel.diag.NetworkDiagnostics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Tipo de red activa (WiFi / datos moviles / ...). Solo requiere ACCESS_NETWORK_STATE. */
fun connectionType(ctx: Context): String = try {
    val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
    when {
        caps == null -> "sin conexión"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WiFi"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "datos móviles"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
        else -> "desconocida"
    }
} catch (e: Exception) {
    "desconocida"
}

@Composable
fun DiagnosticsCard(settings: MinerSettings) {
    val ctx = LocalContextCompat()
    val scope = rememberCoroutineScope()
    val results = remember { mutableStateListOf<DiagResult>() }
    var running by remember { mutableStateOf(false) }
    var verdict by remember { mutableStateOf<String?>(null) }
    var conn by remember { mutableStateOf("") }
    var text by remember { mutableStateOf("") }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Diagnóstico de red", style = MaterialTheme.typography.titleMedium)
            Text(
                "Comprueba que el teléfono puede enviar y recibir en las redes que usa la app (algunas WiFi bloquean puertos). " +
                    "Solo se contacta con el pool seleccionado y servicios públicos de Bitcoin; no se envía tu dirección.",
                style = MaterialTheme.typography.bodySmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(
                    enabled = !running,
                    onClick = {
                        val r = PoolPresets.resolve(settings)
                        val pool = DiagPool(r.name, r.host, r.port, r.tls)
                        results.clear()
                        verdict = null
                        running = true
                        conn = connectionType(ctx)
                        scope.launch {
                            try {
                                val report = withContext(Dispatchers.IO) {
                                    NetworkDiagnostics().run(pool) { res ->
                                        scope.launch(Dispatchers.Main) { results.add(res) }
                                    }
                                }
                                verdict = report.verdict()
                                text = report.asText(conn)
                            } finally {
                                running = false
                            }
                        }
                    },
                ) { Text("Probar conexión") }
                if (running) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                OutlinedButton(
                    enabled = !running && text.isNotEmpty(),
                    onClick = {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("diagnostico", text))
                    },
                ) { Text("Copiar resultados") }
            }
            if (conn.isNotEmpty()) Text("Conexión actual: $conn", style = MaterialTheme.typography.bodyMedium)
            results.forEach {
                Text(
                    it.line(),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (it.ok) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
                )
            }
            verdict?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

@Composable
private fun LocalContextCompat(): Context = androidx.compose.ui.platform.LocalContext.current
