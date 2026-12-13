package com.btcminer.pixel.service

import com.btcminer.pixel.data.MinerSettings
import com.btcminer.pixel.data.PowerProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerGovernorTest {
    private val ok = PowerInputs(
        batteryTempC = 30f, batteryPct = 80, charging = true, onWifi = true,
        thermalStatus = 0, thermalHeadroom = Float.NaN, powerSave = false,
    )

    private fun run(s: MinerSettings, i: PowerInputs, g: PowerGovernor = PowerGovernor()) = g.evaluate(s, i)

    @Test fun profilesMapToThreadsAndDuty() {
        assertEquals(PowerDecision.Run(2, 50), run(MinerSettings(profile = PowerProfile.ECO), ok))
        assertEquals(PowerDecision.Run(4, 75), run(MinerSettings(profile = PowerProfile.EQUILIBRADO), ok))
        assertEquals(PowerDecision.Run(8, 100), run(MinerSettings(profile = PowerProfile.MAXIMO), ok))
    }

    @Test fun customIsClamped() {
        val s = MinerSettings(profile = PowerProfile.PERSONALIZADO, customThreads = 99, customDuty = 3)
        assertEquals(PowerDecision.Run(8, 10), run(s, ok))
        val s2 = MinerSettings(profile = PowerProfile.PERSONALIZADO, customThreads = 3, customDuty = 60)
        assertEquals(PowerDecision.Run(3, 60), run(s2, ok))
    }

    @Test fun ecoUsesSmallCoreMask() {
        assertEquals(0x0FL, PowerGovernor.cpuMaskFor(MinerSettings(profile = PowerProfile.ECO)))
        assertEquals(0L, PowerGovernor.cpuMaskFor(MinerSettings(profile = PowerProfile.MAXIMO)))
    }

    @Test fun moderateThermalHalvesDuty() {
        val d = run(MinerSettings(profile = PowerProfile.EQUILIBRADO), ok.copy(thermalStatus = 2))
        assertTrue(d is PowerDecision.Run)
        assertEquals(4, (d as PowerDecision.Run).activeThreads)
        assertEquals(37, d.dutyPercent)
    }

    @Test fun severeOrWorseThermalPauses() {
        for (st in 3..6) {
            assertTrue(run(MinerSettings(), ok.copy(thermalStatus = st)) is PowerDecision.Paused)
        }
    }

    @Test fun headroomReducesThenPauses() {
        val s = MinerSettings(profile = PowerProfile.MAXIMO)
        assertEquals(PowerDecision.Run(8, 100), run(s, ok.copy(thermalHeadroom = 0.89f)).let {
            (it as PowerDecision.Run).copy(note = null)
        })
        val r = run(s, ok.copy(thermalHeadroom = 0.9f)) as PowerDecision.Run
        assertEquals(50, r.dutyPercent)
        assertTrue(run(s, ok.copy(thermalHeadroom = 1.0f)) is PowerDecision.Paused)
    }

    @Test fun moderateAndHeadroomDoNotStack() {
        val r = run(MinerSettings(profile = PowerProfile.MAXIMO), ok.copy(thermalStatus = 2, thermalHeadroom = 0.95f))
        assertEquals(50, (r as PowerDecision.Run).dutyPercent)
    }

    @Test fun temperatureHysteresis() {
        val g = PowerGovernor()
        val s = MinerSettings(tempPauseC = 42, tempResumeC = 38)
        assertTrue(g.evaluate(s, ok.copy(batteryTempC = 41.9f)) is PowerDecision.Run)
        assertTrue(g.evaluate(s, ok.copy(batteryTempC = 42f)) is PowerDecision.Paused)
        // Entre ambos umbrales sigue en pausa.
        assertTrue(g.evaluate(s, ok.copy(batteryTempC = 40f)) is PowerDecision.Paused)
        assertTrue(g.evaluate(s, ok.copy(batteryTempC = 38.1f)) is PowerDecision.Paused)
        assertTrue(g.evaluate(s, ok.copy(batteryTempC = 38f)) is PowerDecision.Run)
        // Y al volver a subir sin llegar al tope no pausa.
        assertTrue(g.evaluate(s, ok.copy(batteryTempC = 40f)) is PowerDecision.Run)
    }

    @Test fun resumeAboveTemperatureLimitIsClamped() {
        val g = PowerGovernor()
        val s = MinerSettings(tempPauseC = 40, tempResumeC = 45) // incoherente
        assertTrue(g.evaluate(s, ok.copy(batteryTempC = 40f)) is PowerDecision.Paused)
        assertTrue(g.evaluate(s, ok.copy(batteryTempC = 39f)) is PowerDecision.Run)
    }

    @Test fun onlyChargingRule() {
        val s = MinerSettings(onlyCharging = true)
        assertTrue(run(s, ok.copy(charging = false)) is PowerDecision.Paused)
        assertTrue(run(s, ok) is PowerDecision.Run)
    }

    @Test fun minBatteryAppliesOnlyWhenNotCharging() {
        val s = MinerSettings(minBatteryPct = 30)
        assertTrue(run(s, ok.copy(charging = false, batteryPct = 29)) is PowerDecision.Paused)
        assertTrue(run(s, ok.copy(charging = false, batteryPct = 30)) is PowerDecision.Run)
        assertTrue(run(s, ok.copy(charging = true, batteryPct = 5)) is PowerDecision.Run)
    }

    @Test fun onlyWifiRule() {
        val s = MinerSettings(onlyWifi = true)
        assertTrue(run(s, ok.copy(onWifi = false)) is PowerDecision.Paused)
        assertTrue(run(s, ok) is PowerDecision.Run)
    }

    @Test fun powerSavePauses() {
        assertTrue(run(MinerSettings(), ok.copy(powerSave = true)) is PowerDecision.Paused)
    }

    @Test fun unknownBatteryDoesNotPause() {
        val r = run(MinerSettings(), ok.copy(batteryTempC = Float.NaN, batteryPct = -1, charging = false))
        assertTrue(r is PowerDecision.Run)
    }
}
