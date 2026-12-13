package com.btcminer.pixel.service

import com.btcminer.pixel.data.MinerSettings
import com.btcminer.pixel.data.PowerProfile

/** Entradas del regulador (sin dependencias de Android para poder probarlo con JUnit). */
data class PowerInputs(
    val batteryTempC: Float,
    val batteryPct: Int,
    val charging: Boolean,
    val onWifi: Boolean,
    /** Valor de PowerManager.THERMAL_STATUS_* (0 = ninguno). */
    val thermalStatus: Int,
    /** PowerManager.getThermalHeadroom; NaN si no esta disponible. 1.0 = limite severo. */
    val thermalHeadroom: Float,
    val powerSave: Boolean,
)

sealed class PowerDecision {
    /** Minar con [activeThreads] hilos y [dutyPercent] % de ciclo. [note] explica una limitacion, si la hay. */
    data class Run(val activeThreads: Int, val dutyPercent: Int, val note: String? = null) : PowerDecision()

    data class Paused(val reason: String) : PowerDecision()
}

/**
 * Decide la potencia permitida a partir de los ajustes y las entradas. Con estado solo para la histeresis de
 * temperatura (pausa a tempPauseC, reanuda a tempResumeC). No es thread-safe: usar desde un unico hilo.
 */
class PowerGovernor {
    private var pausedByTemp = false

    fun reset() {
        pausedByTemp = false
    }

    fun evaluate(settings: MinerSettings, inputs: PowerInputs): PowerDecision {
        // Reglas duras (pausa).
        if (settings.onlyCharging && !inputs.charging) return PowerDecision.Paused("Solo con cargador")
        if (settings.onlyWifi && !inputs.onWifi) return PowerDecision.Paused("Sin wifi")
        if (!inputs.charging && inputs.batteryPct in 0 until settings.minBatteryPct) {
            return PowerDecision.Paused("Batería baja (${inputs.batteryPct} % < ${settings.minBatteryPct} %)")
        }
        if (inputs.powerSave) return PowerDecision.Paused("Ahorro de energía activo")
        if (inputs.thermalStatus >= THERMAL_SEVERE) return PowerDecision.Paused("Térmica del sistema: severa")

        // Histeresis de temperatura de batería (la reanudacion siempre por debajo de la pausa).
        val pauseAt = settings.tempPauseC.toFloat()
        val resumeAt = minOf(settings.tempResumeC, settings.tempPauseC - 1).toFloat()
        val temp = inputs.batteryTempC
        if (!temp.isNaN()) {
            if (temp >= pauseAt) pausedByTemp = true else if (temp <= resumeAt) pausedByTemp = false
        }
        if (pausedByTemp) {
            return PowerDecision.Paused("Temperatura de batería alta (reanuda a ${settings.tempResumeC} °C)")
        }

        // Margen termico: 1.0 equivale al umbral severo, antes de eso se reduce.
        val headroom = inputs.thermalHeadroom
        if (!headroom.isNaN() && headroom >= HEADROOM_PAUSE) return PowerDecision.Paused("Margen térmico agotado")

        val (threads, baseDuty) = baseFor(settings)
        var duty = baseDuty
        var note: String? = null
        if (inputs.thermalStatus == THERMAL_MODERATE) {
            duty /= 2
            note = "Térmica moderada: ciclo reducido a la mitad"
        } else if (!headroom.isNaN() && headroom >= HEADROOM_REDUCE) {
            duty /= 2
            note = "Margen térmico bajo: ciclo reducido a la mitad"
        }
        duty = duty.coerceIn(MIN_DUTY, 100)
        return PowerDecision.Run(threads, duty, note)
    }

    companion object {
        const val THERMAL_MODERATE = 2
        const val THERMAL_SEVERE = 3
        const val HEADROOM_REDUCE = 0.9f
        const val HEADROOM_PAUSE = 1.0f
        const val MIN_DUTY = 10
        const val MAX_THREADS = 8

        /**
         * Mascara de afinidad para el motor nativo. Eco usa los nucleos 0-3. Se ASUME que en el Tensor G4
         * del Pixel 9 Pro los nucleos 0-3 son los A520 pequenos, 4-6 los A720 y 7 el X4; no esta verificado
         * y el kernel/planificador de Android puede ignorar la afinidad. Otros perfiles: 0 = sin afinidad.
         */
        fun cpuMaskFor(settings: MinerSettings): Long =
            if (settings.profile == PowerProfile.ECO) 0x0FL else 0L

        /** (hilos, ciclo %) del perfil antes de aplicar reguladores. */
        fun baseFor(settings: MinerSettings): Pair<Int, Int> = when (settings.profile) {
            PowerProfile.ECO -> 2 to 50
            PowerProfile.EQUILIBRADO -> 4 to 75
            PowerProfile.MAXIMO -> 8 to 100
            PowerProfile.PERSONALIZADO ->
                settings.customThreads.coerceIn(1, MAX_THREADS) to settings.customDuty.coerceIn(MIN_DUTY, 100)
        }
    }
}
