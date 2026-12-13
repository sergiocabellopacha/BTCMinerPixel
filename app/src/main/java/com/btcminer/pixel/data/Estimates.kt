package com.btcminer.pixel.data

import java.util.Locale

/** Estimaciones estadisticas de tiempo hasta encontrar un share/bloque. Son medias, no garantias. */
object Estimates {
    private val ES: Locale = Locale.forLanguageTag("es-ES")
    private const val TWO_POW_32 = 4294967296.0
    private const val DAY_S = 86_400.0
    private const val MIN_S = 60.0
    private const val HOUR_S = 3_600.0
    private const val YEAR_S = 365.25 * DAY_S

    /** Segundos medios hasta un hit: dificultad * 2^32 / hashrate. null si falta algun dato (<= 0, NaN, infinito). */
    fun expectedSeconds(difficulty: Double, hashrate: Double): Double? {
        if (!difficulty.isFinite() || difficulty <= 0.0 || !hashrate.isFinite() || hashrate <= 0.0) return null
        return difficulty * TWO_POW_32 / hashrate
    }

    /** Probabilidad de >= 1 hit en 24 h: 1 - exp(-86400 / esperado). null si no hay estimacion. */
    fun probabilityIn24h(expectedSeconds: Double?): Double? {
        if (expectedSeconds == null || !expectedSeconds.isFinite() || expectedSeconds <= 0.0) return null
        return -Math.expm1(-DAY_S / expectedSeconds)
    }

    /** Duracion legible ("12 minutos", "3,4 años", "2,5 millones de años"); [missing] si es null. */
    fun formatDuration(seconds: Double?, missing: String = "—"): String {
        if (seconds == null || seconds.isNaN() || seconds < 0.0) return missing
        if (seconds.isInfinite()) return "más de 1000 millones de años"
        return when {
            seconds < MIN_S -> plural(seconds, "segundo", "segundos")
            seconds < HOUR_S -> plural(seconds / MIN_S, "minuto", "minutos")
            seconds < DAY_S -> plural(seconds / HOUR_S, "hora", "horas")
            seconds < YEAR_S -> plural(seconds / DAY_S, "día", "días")
            else -> {
                val years = seconds / YEAR_S
                if (years < 1e6) plural(years, "año", "años")
                else {
                    val m = years / 1e6
                    if (m >= 1000.0) "más de 1000 millones de años"
                    else String.format(ES, if (m < 100.0) "%.1f millones de años" else "%.0f millones de años", m)
                }
            }
        }
    }

    /** Porcentaje legible ("63,21 %", "<0,01 %", ">99,99 %"); [missing] si es null. */
    fun formatProbability(p: Double?, missing: String = "—"): String {
        if (p == null || p.isNaN()) return missing
        val pct = p * 100.0
        return when {
            pct < 0.01 -> "<0,01 %"
            pct > 99.99 -> ">99,99 %"
            else -> String.format(ES, "%.2f %%", pct)
        }
    }

    private fun plural(v: Double, one: String, many: String): String {
        val rounded = if (v < 10.0) Math.round(v * 10.0) / 10.0 else Math.round(v).toDouble()
        val text = if (rounded == Math.rint(rounded)) String.format(ES, "%.0f", rounded) else String.format(ES, "%.1f", rounded)
        return if (rounded == 1.0) "$text $one" else "$text $many"
    }
}
