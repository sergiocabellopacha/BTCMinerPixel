package com.btcminer.pixel.stratum

/**
 * Pool connection settings. The Stratum username is `address.worker`; [address] is the BTC address or the pool account name.
 */
data class StratumConfig(
    val host: String,
    val port: Int,
    val tls: Boolean,
    val address: String,
    val worker: String,
    val password: String = "x",
) {
    val username: String get() = com.btcminer.pixel.data.PoolPresets.stratumUsername(address, worker)
}

/**
 * A `mining.notify` job exactly as received (all hex strings in Stratum wire form; see [JobBuilder]).
 */
data class MiningJob(
    val jobId: String,
    val prevHashHex: String,
    val coinb1: String,
    val coinb2: String,
    val merkleBranch: List<String>,
    val versionHex: String,
    val nbitsHex: String,
    val ntimeHex: String,
    val cleanJobs: Boolean,
)

/** Events published by [StratumClient.events]. */
sealed class StratumEvent {
    /** Transport connected (before subscribe). */
    object Connected : StratumEvent()

    /** `mining.subscribe` succeeded, or the pool changed it via `mining.set_extranonce`. */
    data class Subscribed(val extranonce1Hex: String, val extranonce2Size: Int) : StratumEvent()

    /** Result of `mining.authorize`. */
    data class Authorized(val ok: Boolean) : StratumEvent()

    /** `mining.set_difficulty`. */
    data class Difficulty(val value: Double) : StratumEvent()

    /** `mining.notify`. If [MiningJob.cleanJobs] is true the current work must be abandoned. */
    data class Job(val job: MiningJob) : StratumEvent()

    /** Pool response to a `mining.submit` identified by [id] (the value returned by `submit`). */
    data class ShareResult(val id: Int, val accepted: Boolean, val reason: String?) : StratumEvent()

    /** Session ended (a reconnect follows automatically unless the client was stopped). */
    data class Disconnected(val reason: String) : StratumEvent()
}
