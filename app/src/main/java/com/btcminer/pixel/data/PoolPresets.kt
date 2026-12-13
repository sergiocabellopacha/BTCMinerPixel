package com.btcminer.pixel.data

import com.btcminer.pixel.btc.AddressValidator

/** Que identifica al minero ante el pool: una direccion BTC o un usuario de cuenta del pool. */
enum class UserMode { ADDRESS, ACCOUNT }

data class PoolPreset(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val tls: Boolean = false,
    val userMode: UserMode,
    val description: String,
)

/** Pool efectivo resuelto a partir de los ajustes. */
data class ResolvedPool(
    val name: String,
    val host: String,
    val port: Int,
    val tls: Boolean,
    val userMode: UserMode,
)

object PoolPresets {
    const val CUSTOM_ID = "custom"
    const val DEFAULT_ID = "solo_ckpool"

    val presets: List<PoolPreset> = listOf(
        PoolPreset(
            "solo_ckpool", "Solo CKPool", "solo.ckpool.org", 3333, false, UserMode.ADDRESS,
            "Pool de minado en solitario: si tu hash resuelve un bloque, la recompensa va a tu dirección. Sin cuenta ni registro.",
        ),
        PoolPreset(
            "solo_ckpool_eu", "Solo CKPool Europa", "eusolo.ckpool.org", 3333, false, UserMode.ADDRESS,
            "Mismo pool, servidor europeo (menor latencia desde Europa).",
        ),
        PoolPreset(
            "public_pool", "Public Pool", "public-pool.io", 3333, false, UserMode.ADDRESS,
            "Pool abierto de solo mining, código abierto; usa tu dirección como usuario.",
        ),
        PoolPreset(
            "public_pool_21496", "Public Pool (puerto 21496)", "public-pool.io", 21496, false, UserMode.ADDRESS,
            "Mismo pool, puerto alternativo 21496 (algunas fuentes del operador lo indican en lugar del 3333).",
        ),
        PoolPreset(
            "ocean", "OCEAN", "mine.ocean.xyz", 3334, false, UserMode.ADDRESS,
            "Pool con pago por TIDES; el usuario es tu dirección BTC. Estadísticas por dirección en ocean.xyz sin registro.",
        ),
        PoolPreset(
            "braiins", "Braiins Pool", "stratum.braiins.com", 3333, false, UserMode.ACCOUNT,
            "Pool con cuenta; usuario = cuenta.worker. Requiere registrarse en la web de Braiins y configurar el pago allí.",
        ),
        PoolPreset(
            "f2pool", "F2Pool", "btc.f2pool.com", 1314, false, UserMode.ACCOUNT,
            "Pool con cuenta; usuario = cuenta.worker. Requiere cuenta en f2pool.com y configurar el pago allí.",
        ),
        PoolPreset(
            "viabtc", "ViaBTC", "btc.viabtc.io", 3333, false, UserMode.ACCOUNT,
            "Pool con cuenta; usuario = cuenta.worker. Requiere cuenta en viabtc.com y configurar el pago allí.",
        ),
    )

    const val CUSTOM_NAME = "Personalizado"
    const val CUSTOM_DESCRIPTION = "Introduce host, puerto y TLS de cualquier pool Stratum."

    fun byId(id: String): PoolPreset? = presets.firstOrNull { it.id == id }

    /** Quita espacios y prefijos de esquema (p. ej. `stratum+tcp://`) y barras finales. */
    fun normalizeHost(raw: String): String {
        var h = raw.trim()
        val schemeEnd = h.indexOf("://")
        if (schemeEnd >= 0) h = h.substring(schemeEnd + 3)
        return h.trimEnd('/').trim()
    }

    /** Una cuenta de pool no puede estar vacia ni contener espacios. */
    fun isValidAccount(account: String): Boolean {
        val a = account.trim()
        return a.isNotEmpty() && a.none { it.isWhitespace() }
    }

    fun isValidPort(port: Int): Boolean = port in 1..65535

    fun resolve(s: MinerSettings): ResolvedPool {
        val p = byId(s.poolPresetId)
        return if (p != null) {
            ResolvedPool(p.name, p.host, p.port, p.tls, p.userMode)
        } else {
            ResolvedPool(CUSTOM_NAME, normalizeHost(s.customHost), s.customPort, s.customTls, s.userMode)
        }
    }

    /** Valor de identidad (direccion o cuenta) segun el modo del pool. */
    fun identity(s: MinerSettings): String =
        if (resolve(s).userMode == UserMode.ACCOUNT) s.account.trim() else s.address.trim()

    fun identityValid(s: MinerSettings): Boolean =
        if (resolve(s).userMode == UserMode.ACCOUNT) isValidAccount(s.account)
        else AddressValidator.validate(s.address.trim()).valid

    fun poolValid(s: MinerSettings): Boolean {
        val r = resolve(s)
        return r.host.isNotBlank() && r.host.none { it.isWhitespace() } && isValidPort(r.port)
    }

    /** Nombre de usuario Stratum: `identidad.worker`. */
    fun stratumUsername(identity: String, worker: String): String = "${identity.trim()}.${worker.trim()}"

    /**
     * Migracion de ajustes antiguos (host/puerto/TLS sin id de preset): devuelve el id del preset
     * coincidente, o [CUSTOM_ID] si no hay ninguno.
     */
    fun migrateLegacy(host: String?, port: Int?, tls: Boolean?): String {
        if (host == null) return DEFAULT_ID
        val h = normalizeHost(host)
        val p = port ?: 3333
        val t = tls ?: false
        return presets.firstOrNull { it.host.equals(h, ignoreCase = true) && it.port == p && it.tls == t }?.id
            ?: CUSTOM_ID
    }
}
