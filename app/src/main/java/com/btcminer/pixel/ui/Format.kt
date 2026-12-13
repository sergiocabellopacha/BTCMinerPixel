package com.btcminer.pixel.ui

import java.util.Locale

private val ES: Locale = Locale.forLanguageTag("es-ES")

/** Valor numerico y unidad ("H/s", "kH/s", "MH/s", "GH/s", "TH/s") con escalado automatico. */
data class ScaledRate(val value: String, val unit: String)

fun scaleHashrate(hashesPerSecond: Double): ScaledRate {
    val h = if (hashesPerSecond.isFinite() && hashesPerSecond > 0.0) hashesPerSecond else 0.0
    return when {
        h >= 1e12 -> ScaledRate(String.format(ES, "%.2f", h / 1e12), "TH/s")
        h >= 1e9 -> ScaledRate(String.format(ES, "%.2f", h / 1e9), "GH/s")
        h >= 1e6 -> ScaledRate(String.format(ES, "%.2f", h / 1e6), "MH/s")
        h >= 1e3 -> ScaledRate(String.format(ES, "%.2f", h / 1e3), "kH/s")
        else -> ScaledRate(String.format(ES, "%.0f", h), "H/s")
    }
}

fun formatHashrate(hashesPerSecond: Double): String = scaleHashrate(hashesPerSecond).let { "${it.value} ${it.unit}" }

/** Dificultad con sufijos K/M/G/T (p. ej. 4,2 K). */
fun formatDifficulty(d: Double): String {
    if (!d.isFinite() || d <= 0.0) return "0"
    return when {
        d >= 1e12 -> String.format(ES, "%.2f T", d / 1e12)
        d >= 1e9 -> String.format(ES, "%.2f G", d / 1e9)
        d >= 1e6 -> String.format(ES, "%.2f M", d / 1e6)
        d >= 1e3 -> String.format(ES, "%.2f K", d / 1e3)
        d >= 1.0 -> String.format(ES, "%.2f", d)
        else -> String.format(ES, "%.4f", d)
    }
}

/** Hash de 64 caracteres abreviado: primeros 12 + "…" + ultimos 4. */
fun shortHash(hex: String): String = if (hex.length <= 18) hex else hex.take(12) + "…" + hex.takeLast(4)

/** Tiempo transcurrido legible: "12 s", "9 min 05 s", "1 h 03 min". */
fun formatElapsed(ms: Long): String {
    val s = (ms.coerceAtLeast(0L)) / 1000
    return when {
        s < 60 -> "$s s"
        s < 3600 -> String.format(Locale.ROOT, "%d min %02d s", s / 60, s % 60)
        else -> String.format(Locale.ROOT, "%d h %02d min", s / 3600, (s % 3600) / 60)
    }
}
