package com.btcminer.pixel.btc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AddressValidatorTest {

    private fun assertValid(addr: String, type: AddressType, net: BtcNetwork) {
        val r = AddressValidator.validate(addr)
        assertTrue("expected valid: $addr (${r.error})", r.valid)
        assertEquals(addr, type, r.type)
        assertEquals(addr, net, r.network)
        assertNull(r.error)
    }

    private fun assertInvalid(addr: String) {
        val r = AddressValidator.validate(addr)
        assertFalse("expected invalid: $addr", r.valid)
        assertNull(r.type)
        assertNull(r.network)
        assertNotNull(r.error)
    }

    @Test
    fun base58Valid() {
        assertValid("1A1zP1eP5QGefi2DMPTfTL5SLmv7DivfNa", AddressType.P2PKH, BtcNetwork.MAINNET)
        assertValid("1BvBMSEYstWetqTFn5Au4m4GFg7xJaNVN2", AddressType.P2PKH, BtcNetwork.MAINNET)
        assertValid("3J98t1WpEZ73CNmQviecrnyiWrnqRhWNLy", AddressType.P2SH, BtcNetwork.MAINNET)
        assertValid("mipcBbFg9gMiCh81Kj8tqqdgoZub1ZJRfn", AddressType.P2PKH, BtcNetwork.TESTNET)
        assertValid("2N2JD6wb56AfK4tfmM6PwdVmoYk2dCKf4Br", AddressType.P2SH, BtcNetwork.TESTNET)
    }

    @Test
    fun base58Invalid() {
        assertInvalid("1A1zP1eP5QGefi2DMPTfTL5SLmv7DivfNb") // bad checksum
        assertInvalid("3J98t1WpEZ73CNmQviecrnyiWrnqRhWNLz") // bad checksum
        assertInvalid("1A1zP1eP5QGefi2DMPTfTL5SLmv7Divf0a") // '0' not in alphabet
        assertInvalid("1A1zP1eP5QGefi2DMPTfTL5SLmv7Divf") // truncated
        assertInvalid("")
        assertInvalid(" 1A1zP1eP5QGefi2DMPTfTL5SLmv7DivfNa") // whitespace
        assertInvalid("1A1zP1eP5QGefi2DMPTfTL5SLmv7DivfNa\n")
    }

    @Test
    fun bech32Bip173Valid() {
        assertValid("BC1QW508D6QEJXTDG4Y5R3ZARVARY0C5XW7KV8F3T4", AddressType.P2WPKH, BtcNetwork.MAINNET)
        assertValid("bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4", AddressType.P2WPKH, BtcNetwork.MAINNET)
        assertValid("tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx", AddressType.P2WPKH, BtcNetwork.TESTNET)
        assertValid("bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq", AddressType.P2WPKH, BtcNetwork.MAINNET)
        assertValid("bc1qxy2kgdygjrsqtzq2n0yrf2493p83kkfjhx0wlh", AddressType.P2WPKH, BtcNetwork.MAINNET)
        assertValid(
            "tb1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3q0sl5k7",
            AddressType.P2WSH, BtcNetwork.TESTNET,
        )
    }

    @Test
    fun bech32Bip173Invalid() {
        assertInvalid("tc1qw508d6qejxtdg4y5r3zarvary0c5xw7kg3g4ty") // invalid hrp
        assertInvalid("bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t5") // bad checksum
        assertInvalid("BC13W508D6QEJXTDG4Y5R3ZARVARY0C5XW7KN40WF2") // witness v17
        assertInvalid("bc1rw5uspcuh") // invalid program length
        assertInvalid("BC1QR508D6QEJXTDG4Y5R3ZARVARYV98GJ9P") // v0 with 16-byte program
        assertInvalid("tb1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3q0sL5k7") // mixed case
        assertInvalid("bc1zw508d6qejxtdg4y5r3zarvaryvqyzf3du") // zero padding > 4 bits
        assertInvalid("tb1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3pjxtptv") // non-zero padding
        assertInvalid("bc1gmk9yu") // empty data
    }

    @Test
    fun bech32mBip350Valid() {
        assertValid("bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqzk5jj0", AddressType.P2TR, BtcNetwork.MAINNET)
        assertValid("tb1pqqqqp399et2xygdj5xreqhjjvcmzhxw4aywxecjdzew6hylgvsesf3hn0c", AddressType.P2TR, BtcNetwork.TESTNET)
    }

    @Test
    fun bech32mBip350Invalid() {
        assertInvalid("tc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vq5zuyut") // invalid hrp
        assertInvalid("bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqh2y7hd") // Bech32 used for v1
        assertInvalid("tb1z0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqglt7rf") // Bech32 used for v2
        assertInvalid("bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kemeawh") // Bech32m used for v0
        assertInvalid("tb1q0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vq24jc47") // Bech32m used for v0
        assertInvalid("BC130XLXVLHEMJA6C4DQV22UAPCTQUPFHLXM9H8Z3K2E72Q4K9HCZ7VQ7ZWS8R") // witness v17
        assertInvalid("bc1pw5dgrnzv") // program too short
        assertInvalid("bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7v8n0nx0muaewav253zgeav") // program too long
    }

    @Test
    fun unsupportedButChecksumValidWitnessPrograms() {
        // BIP-350 valid vectors that are not payable mining destinations here: v1 with 40-byte program, v2, v16.
        assertInvalid("bc1pw508d6qejxtdg4y5r3zarvary0c5xw7kw508d6qejxtdg4y5r3zarvary0c5xw7kt5nd6y")
        assertInvalid("bc1zw508d6qejxtdg4y5r3zarvaryvaxxpcs")
        assertInvalid("BC1SW50QGDZ25J")
    }

    @Test
    fun shortFormKeepsEnds() {
        assertEquals("bc1q…5mdq", shortForm("bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq"))
        assertEquals("abc", shortForm("abc"))
    }
}
