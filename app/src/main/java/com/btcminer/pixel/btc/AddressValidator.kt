package com.btcminer.pixel.btc

enum class AddressType { P2PKH, P2SH, P2WPKH, P2WSH, P2TR }

enum class BtcNetwork { MAINNET, TESTNET }

/**
 * Outcome of [AddressValidator.validate]. When [valid] is true, [type] and [network] are set and
 * [error] is null; otherwise [type]/[network] are null and [error] holds a short English reason.
 */
data class AddressResult(
    val valid: Boolean,
    val type: AddressType?,
    val network: BtcNetwork?,
    val error: String?,
)

/**
 * Strict Bitcoin address validation (public addresses only).
 *
 * Accepted: Base58Check P2PKH/P2SH (mainnet 1/3, testnet m/n/2), Bech32 witness v0 (P2WPKH 20 bytes,
 * P2WSH 32 bytes) and Bech32m witness v1 (P2TR, 32 bytes) for hrp `bc` / `tb`. Witness v2+ and
 * regtest (`bcrt`) are rejected as unsupported. Input is not trimmed: callers should trim first.
 */
object AddressValidator {
    private fun invalid(msg: String) = AddressResult(false, null, null, msg)
    private fun ok(t: AddressType, n: BtcNetwork) = AddressResult(true, t, n, null)

    fun validate(input: String): AddressResult {
        if (input.isEmpty()) return invalid("Empty address")
        if (input != input.trim() || input.any { it.isWhitespace() }) return invalid("Address contains whitespace")
        val lower = input.lowercase()
        return if (lower.startsWith("bc1") || lower.startsWith("tb1")) validateSegwit(input) else validateBase58(input)
    }

    private fun validateBase58(input: String): AddressResult {
        if (input.length < 26 || input.length > 35) return invalid("Invalid address length")
        val payload = Base58.decodeChecked(input) ?: return invalid("Invalid Base58Check encoding or checksum")
        if (payload.size != 21) return invalid("Invalid payload length")
        return when (payload[0].toInt() and 0xFF) {
            0x00 -> ok(AddressType.P2PKH, BtcNetwork.MAINNET)
            0x05 -> ok(AddressType.P2SH, BtcNetwork.MAINNET)
            0x6F -> ok(AddressType.P2PKH, BtcNetwork.TESTNET)
            0xC4 -> ok(AddressType.P2SH, BtcNetwork.TESTNET)
            else -> invalid("Unknown address version byte")
        }
    }

    private fun validateSegwit(input: String): AddressResult {
        val dec = Bech32.decode(input) ?: return invalid("Invalid Bech32 encoding or checksum")
        val network = when (dec.hrp) {
            "bc" -> BtcNetwork.MAINNET
            "tb" -> BtcNetwork.TESTNET
            else -> return invalid("Unsupported network prefix")
        }
        if (dec.data.isEmpty()) return invalid("Missing witness version")
        val version = dec.data[0].toInt()
        if (version > 16) return invalid("Invalid witness version")
        val program = Bech32.convertBits(dec.data.copyOfRange(1, dec.data.size), 5, 8, false)
            ?: return invalid("Invalid witness program padding")
        if (program.size < 2 || program.size > 40) return invalid("Invalid witness program length")
        return when (version) {
            0 -> {
                if (dec.encoding != Bech32.Encoding.BECH32) return invalid("Witness v0 must use Bech32, not Bech32m")
                when (program.size) {
                    20 -> ok(AddressType.P2WPKH, network)
                    32 -> ok(AddressType.P2WSH, network)
                    else -> invalid("Invalid witness v0 program length")
                }
            }
            1 -> {
                if (dec.encoding != Bech32.Encoding.BECH32M) return invalid("Witness v1 must use Bech32m")
                if (program.size == 32) ok(AddressType.P2TR, network) else invalid("Invalid witness v1 program length")
            }
            else -> invalid("Unsupported witness version $version")
        }
    }
}

/** Short display form, e.g. `bc1q…5mdq`: first 4 + "…" + last 4 characters; strings of 10 chars or fewer are returned unchanged. */
fun shortForm(addr: String): String =
    if (addr.length <= 10) addr else addr.take(4) + "…" + addr.takeLast(4)
