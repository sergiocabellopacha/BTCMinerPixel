package com.btcminer.pixel.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EstimatesTest {
    @Test fun expectedSecondsFormula() {
        assertEquals(4294967296.0, Estimates.expectedSeconds(1.0, 1.0)!!, 1e-6)
        assertEquals(4294967296.0 * 2 / 1000.0, Estimates.expectedSeconds(2.0, 1000.0)!!, 1e-6)
    }

    @Test fun expectedSecondsMissingData() {
        assertNull(Estimates.expectedSeconds(0.0, 1000.0))
        assertNull(Estimates.expectedSeconds(1.0, 0.0))
        assertNull(Estimates.expectedSeconds(Double.NaN, 1.0))
        assertNull(Estimates.expectedSeconds(1.0, Double.POSITIVE_INFINITY))
        assertNull(Estimates.expectedSeconds(-1.0, 1.0))
    }

    @Test fun probability() {
        assertEquals(1 - Math.exp(-1.0), Estimates.probabilityIn24h(86_400.0)!!, 1e-12)
        assertEquals(0.0, Estimates.probabilityIn24h(1e300)!!, 1e-12)
        assertTrue(Estimates.probabilityIn24h(1.0)!! > 0.999999)
        assertNull(Estimates.probabilityIn24h(null))
        assertNull(Estimates.probabilityIn24h(0.0))
        assertNotNull(Estimates.probabilityIn24h(100.0))
    }

    @Test fun durationUnits() {
        assertEquals("30 segundos", Estimates.formatDuration(30.0))
        assertEquals("1 segundo", Estimates.formatDuration(1.0))
        assertEquals("2 minutos", Estimates.formatDuration(120.0))
        assertEquals("1,5 horas", Estimates.formatDuration(5400.0))
        assertEquals("3 días", Estimates.formatDuration(3 * 86_400.0))
        assertEquals("2 años", Estimates.formatDuration(2 * 365.25 * 86_400.0))
    }

    @Test fun durationHuge() {
        val year = 365.25 * 86_400.0
        assertEquals("2,5 millones de años", Estimates.formatDuration(2.5e6 * year))
        assertEquals("250 millones de años", Estimates.formatDuration(2.5e8 * year))
        assertEquals("más de 1000 millones de años", Estimates.formatDuration(2e9 * year))
    }

    @Test fun durationMissing() {
        assertEquals("—", Estimates.formatDuration(null))
        assertEquals("calculando…", Estimates.formatDuration(null, "calculando…"))
        assertEquals("—", Estimates.formatDuration(Double.NaN))
    }

    @Test fun probabilityFormat() {
        assertEquals("63,21 %", Estimates.formatProbability(1 - Math.exp(-1.0)))
        assertEquals("<0,01 %", Estimates.formatProbability(1e-9))
        assertEquals(">99,99 %", Estimates.formatProbability(1.0))
        assertEquals("—", Estimates.formatProbability(null))
    }
}
