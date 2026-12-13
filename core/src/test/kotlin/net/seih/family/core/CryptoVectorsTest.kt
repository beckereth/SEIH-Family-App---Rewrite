package net.seih.family.core

import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Test vectors from docs/spec/01-protocol.md section 9 (public TEST secret, not a real family secret). */
class CryptoVectorsTest {
    private val secret = Crypto.fromHex("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f")
    private val iv = Base64.getDecoder().decode("AAECAwQFBgcICQoL")
    private val ct = Base64.getDecoder().decode(
        "6agjDq3lDEqqgsyKr3o9xBoHGW0u2JKFIj3aaFjEcAEHtohBm/aC9VI114qeqi7uNZ9gG3sQhstwy6Kyrj5oEZEany5iftdkCdIuaVsWQC4Zsi6tChkibnr+s/YTXkhPngqx7mS/eF87nji5mlUmzOoihjDpFYXP"
    )
    private val plain = """{"lat":39.5,"lng":-105,"acc":12.5,"fixTs":1797201974000,"bat":87,"chg":false,"src":"PING","fix":"FRESH"}"""

    @Test fun secretTextDecodes() {
        assertArrayEquals(secret, Crypto.decodeSecret("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"))
    }

    @Test fun channelAndTopics() {
        val ch = Crypto.channel(secret)
        assertEquals("642b931b9ccaee80", ch)
        assertEquals("wearbro-parent-642b931b9ccaee80", Crypto.parentTopic(ch))
        assertEquals("wearbro-ping-642b931b9ccaee80", Crypto.pingTopic(ch))
        assertEquals("wearbro-watch-642b931b9ccaee80-a1b2c3", Crypto.watchTopic(ch, "watch-a1b2c3"))
    }

    @Test fun envelopeKey() {
        assertEquals("53586d4521bbcc13e08c6064a67f81b164e5f59f9edd4d185d025d6297832fc2", Crypto.hex(Crypto.envelopeKey(secret)))
    }

    @Test fun sealMatchesVector() {
        val aad = Crypto.aad("LOC", "watch-a1b2c3", 1797201975368)
        assertArrayEquals(ct, Crypto.seal(Crypto.envelopeKey(secret), iv, aad, plain.toByteArray()))
    }

    @Test fun openMatchesVector() {
        val key = Crypto.envelopeKey(secret)
        val out = Crypto.open(key, iv, Crypto.aad("LOC", "watch-a1b2c3", 1797201975368), ct)
        assertNotNull(out)
        assertEquals(plain, String(out!!))
    }

    @Test fun tamperedFieldsFail() {
        val key = Crypto.envelopeKey(secret)
        assertNull(Crypto.open(key, iv, Crypto.aad("CMD", "watch-a1b2c3", 1797201975368), ct))
        assertNull(Crypto.open(key, iv, Crypto.aad("LOC", "watch-a1b2c4", 1797201975368), ct))
        assertNull(Crypto.open(key, iv, Crypto.aad("LOC", "watch-a1b2c3", 1797201975369), ct))
        val bad = ct.copyOf().also { it[5] = (it[5].toInt() xor 1).toByte() }
        assertNull(Crypto.open(key, iv, Crypto.aad("LOC", "watch-a1b2c3", 1797201975368), bad))
    }

    @Test fun relaySignature() {
        val body = """{"targetTopics":["wearbro-parent-642b931b9ccaee80"],"envelope":{"v":2}}"""
        val sig = Crypto.signRequest("test-hmac-key", "net.seih.family.watch", "1797201975368", "00112233445566778899aabbccddeeff", body.toByteArray())
        assertEquals("c570d239520d27176bca8839068490c4b281222a570ebab8c7dcea7cda7381e4", sig)
    }
}
