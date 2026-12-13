package com.btcminer.pixel.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PoolPresetsTest {
    @Test fun idsAreUniqueAndNotCustom() {
        val ids = PoolPresets.presets.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertFalse(PoolPresets.CUSTOM_ID in ids)
        assertNotNull(PoolPresets.byId(PoolPresets.DEFAULT_ID))
    }

    @Test fun portsHostsAndTextsAreValid() {
        PoolPresets.presets.forEach {
            assertTrue(it.id, PoolPresets.isValidPort(it.port))
            assertTrue(it.id, it.host.isNotBlank() && !it.host.contains("://") && it.host.none(Char::isWhitespace))
            assertTrue(it.id, it.name.isNotBlank() && it.description.isNotBlank())
        }
    }

    @Test fun bothUserModesPresent() {
        assertTrue(PoolPresets.presets.any { it.userMode == UserMode.ADDRESS })
        assertTrue(PoolPresets.presets.any { it.userMode == UserMode.ACCOUNT })
    }

    @Test fun defaultSettingsResolveToSoloCkpool() {
        val r = PoolPresets.resolve(MinerSettings())
        assertEquals("solo.ckpool.org", r.host)
        assertEquals(3333, r.port)
        assertEquals(UserMode.ADDRESS, r.userMode)
    }

    @Test fun customResolveUsesCustomFieldsAndNormalizesHost() {
        val s = MinerSettings(poolPresetId = "custom", customHost = " stratum+tcp://pool.example.com/ ", customPort = 4444, customTls = true, userMode = UserMode.ACCOUNT)
        val r = PoolPresets.resolve(s)
        assertEquals("pool.example.com", r.host)
        assertEquals(4444, r.port)
        assertTrue(r.tls)
        assertEquals(UserMode.ACCOUNT, r.userMode)
        assertTrue(PoolPresets.poolValid(s))
        assertFalse(PoolPresets.poolValid(s.copy(customHost = "  ")))
        assertFalse(PoolPresets.poolValid(s.copy(customPort = 70000)))
    }

    @Test fun accountValidation() {
        assertTrue(PoolPresets.isValidAccount("miCuenta"))
        assertTrue(PoolPresets.isValidAccount("user.sub"))
        assertFalse(PoolPresets.isValidAccount(""))
        assertFalse(PoolPresets.isValidAccount("  "))
        assertFalse(PoolPresets.isValidAccount("a b"))
    }

    @Test fun identityFollowsUserMode() {
        val s = MinerSettings(address = " bc1abc ", account = " acc ", poolPresetId = "braiins")
        assertEquals("acc", PoolPresets.identity(s))
        assertEquals("bc1abc", PoolPresets.identity(s.copy(poolPresetId = "ocean")))
        assertTrue(PoolPresets.identityValid(s))
        assertFalse(PoolPresets.identityValid(s.copy(account = "")))
    }

    @Test fun usernameComposition() {
        assertEquals("acc.rig1", PoolPresets.stratumUsername(" acc ", " rig1 "))
        assertEquals("acc.rig1", com.btcminer.pixel.stratum.StratumConfig("h", 1, false, "acc", "rig1").username)
    }

    @Test fun legacyMigration() {
        assertEquals("solo_ckpool", PoolPresets.migrateLegacy(null, null, null))
        assertEquals("solo_ckpool", PoolPresets.migrateLegacy("solo.ckpool.org", 3333, false))
        assertEquals("ocean", PoolPresets.migrateLegacy("mine.ocean.xyz", 3334, false))
        assertEquals("custom", PoolPresets.migrateLegacy("solo.ckpool.org", 3333, true))
        assertEquals("custom", PoolPresets.migrateLegacy("other.pool", 1, false))
        assertNull(PoolPresets.byId("custom"))
    }
}
