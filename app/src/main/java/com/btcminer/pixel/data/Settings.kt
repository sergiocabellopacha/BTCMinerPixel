package com.btcminer.pixel.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.btcminer.pixel.solo.BlockBuilder
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.IOException

/** Perfiles de potencia (seccion 7 del plan). */
enum class PowerProfile(val label: String) {
    ECO("Eco"),
    EQUILIBRADO("Equilibrado"),
    MAXIMO("Máximo"),
    PERSONALIZADO("Personalizado"),
}

/** Modo de minado: contra un pool Stratum o solo propio (bloques propios sin pool). */
enum class MiningMode { POOL, SOLO }

/** Ajustes persistentes del minero. Solo se guarda una direccion publica; nunca claves ni semillas. */
data class MinerSettings(
    val address: String = "",
    val miningMode: MiningMode = MiningMode.POOL,
    /** Etiqueta ASCII (max. 32) escrita en la coinbase en modo solo. */
    val soloTag: String = "",
    /** Modo solo: incluir transacciones del mempool (experimental). false = solo coinbase. */
    val soloIncludeTxs: Boolean = false,
    /** Usuario de cuenta del pool (solo para pools en modo ACCOUNT). */
    val account: String = "",
    val poolPresetId: String = PoolPresets.DEFAULT_ID,
    /** Modo de usuario de la entrada "Personalizado". */
    val userMode: UserMode = UserMode.ADDRESS,
    val customHost: String = "",
    val customPort: Int = 3333,
    val customTls: Boolean = false,
    val worker: String = "pixel9pro",
    val password: String = "x",
    val profile: PowerProfile = PowerProfile.ECO,
    val customThreads: Int = 4,
    val customDuty: Int = 75,
    val onlyCharging: Boolean = false,
    val minBatteryPct: Int = 20,
    val onlyWifi: Boolean = false,
    val tempPauseC: Int = 42,
    val tempResumeC: Int = 38,
)

private val Context.minerDataStore: DataStore<Preferences> by preferencesDataStore(name = "miner_settings")

private object Keys {
    val ADDRESS = stringPreferencesKey("address")
    val MINING_MODE = stringPreferencesKey("mining_mode")
    val SOLO_TAG = stringPreferencesKey("solo_tag")
    val SOLO_INCLUDE_TXS = booleanPreferencesKey("solo_include_txs")
    val POOL_HOST = stringPreferencesKey("pool_host") // legado, solo lectura (migracion)
    val POOL_PORT = intPreferencesKey("pool_port") // legado
    val TLS = booleanPreferencesKey("tls") // legado
    val ACCOUNT = stringPreferencesKey("account")
    val POOL_PRESET = stringPreferencesKey("pool_preset_id")
    val USER_MODE = stringPreferencesKey("user_mode")
    val CUSTOM_HOST = stringPreferencesKey("custom_host")
    val CUSTOM_PORT = intPreferencesKey("custom_port")
    val CUSTOM_TLS = booleanPreferencesKey("custom_tls")
    val WORKER = stringPreferencesKey("worker")
    val PASSWORD = stringPreferencesKey("password")
    val PROFILE = stringPreferencesKey("profile")
    val CUSTOM_THREADS = intPreferencesKey("custom_threads")
    val CUSTOM_DUTY = intPreferencesKey("custom_duty")
    val ONLY_CHARGING = booleanPreferencesKey("only_charging")
    val MIN_BATTERY = intPreferencesKey("min_battery_pct")
    val ONLY_WIFI = booleanPreferencesKey("only_wifi")
    val TEMP_PAUSE = intPreferencesKey("temp_pause_c")
    val TEMP_RESUME = intPreferencesKey("temp_resume_c")
}

private fun Preferences.toSettings(): MinerSettings {
    val d = MinerSettings()
    val legacyHost = this[Keys.POOL_HOST]
    val presetId = this[Keys.POOL_PRESET]
        ?: PoolPresets.migrateLegacy(legacyHost, this[Keys.POOL_PORT], this[Keys.TLS])
    // Sin ajustes nuevos guardados y con un pool antiguo no reconocido: conservarlo como personalizado.
    val migratedCustom = this[Keys.POOL_PRESET] == null && presetId == PoolPresets.CUSTOM_ID
    return MinerSettings(
        address = this[Keys.ADDRESS] ?: d.address,
        miningMode = this[Keys.MINING_MODE]?.let { n -> MiningMode.entries.firstOrNull { it.name == n } } ?: d.miningMode,
        soloTag = BlockBuilder.sanitizeTag(this[Keys.SOLO_TAG] ?: d.soloTag),
        soloIncludeTxs = this[Keys.SOLO_INCLUDE_TXS] ?: d.soloIncludeTxs,
        account = this[Keys.ACCOUNT] ?: d.account,
        poolPresetId = presetId,
        userMode = this[Keys.USER_MODE]?.let { n -> UserMode.entries.firstOrNull { it.name == n } } ?: d.userMode,
        customHost = this[Keys.CUSTOM_HOST] ?: if (migratedCustom) legacyHost.orEmpty() else d.customHost,
        customPort = this[Keys.CUSTOM_PORT] ?: if (migratedCustom) (this[Keys.POOL_PORT] ?: d.customPort) else d.customPort,
        customTls = this[Keys.CUSTOM_TLS] ?: if (migratedCustom) (this[Keys.TLS] ?: d.customTls) else d.customTls,
        worker = this[Keys.WORKER] ?: d.worker,
        password = this[Keys.PASSWORD] ?: d.password,
        profile = this[Keys.PROFILE]?.let { name -> PowerProfile.entries.firstOrNull { it.name == name } } ?: d.profile,
        customThreads = this[Keys.CUSTOM_THREADS] ?: d.customThreads,
        customDuty = this[Keys.CUSTOM_DUTY] ?: d.customDuty,
        onlyCharging = this[Keys.ONLY_CHARGING] ?: d.onlyCharging,
        minBatteryPct = this[Keys.MIN_BATTERY] ?: d.minBatteryPct,
        onlyWifi = this[Keys.ONLY_WIFI] ?: d.onlyWifi,
        tempPauseC = this[Keys.TEMP_PAUSE] ?: d.tempPauseC,
        tempResumeC = this[Keys.TEMP_RESUME] ?: d.tempResumeC,
    )
}

private fun androidx.datastore.preferences.core.MutablePreferences.write(s: MinerSettings) {
    this[Keys.ADDRESS] = s.address
    this[Keys.MINING_MODE] = s.miningMode.name
    this[Keys.SOLO_TAG] = BlockBuilder.sanitizeTag(s.soloTag)
    this[Keys.SOLO_INCLUDE_TXS] = s.soloIncludeTxs
    this[Keys.ACCOUNT] = s.account
    this[Keys.POOL_PRESET] = s.poolPresetId
    this[Keys.USER_MODE] = s.userMode.name
    this[Keys.CUSTOM_HOST] = s.customHost
    this[Keys.CUSTOM_PORT] = s.customPort
    this[Keys.CUSTOM_TLS] = s.customTls
    this[Keys.WORKER] = s.worker
    this[Keys.PASSWORD] = s.password
    this[Keys.PROFILE] = s.profile.name
    this[Keys.CUSTOM_THREADS] = s.customThreads
    this[Keys.CUSTOM_DUTY] = s.customDuty
    this[Keys.ONLY_CHARGING] = s.onlyCharging
    this[Keys.MIN_BATTERY] = s.minBatteryPct
    this[Keys.ONLY_WIFI] = s.onlyWifi
    this[Keys.TEMP_PAUSE] = s.tempPauseC
    this[Keys.TEMP_RESUME] = s.tempResumeC
}

/** Acceso a los ajustes (DataStore Preferences). */
class SettingsRepository(context: Context) {
    private val store = context.applicationContext.minerDataStore

    val settings: Flow<MinerSettings> = store.data
        .catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }
        .map { it.toSettings() }

    /** Aplica [transform] sobre los ajustes actuales y los guarda de forma atomica. */
    suspend fun update(transform: (MinerSettings) -> MinerSettings) {
        store.edit { prefs -> prefs.write(transform(prefs.toSettings())) }
    }
}
