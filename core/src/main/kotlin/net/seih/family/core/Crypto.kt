package net.seih.family.core

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Derivation, sealing and request signing exactly as in docs/spec/01-protocol.md (sections 2-4). */
object Crypto {
    private val rng = SecureRandom()

    fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

    fun fromHex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun hmac(key: ByteArray, msg: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(msg)
        }

    /** RFC 5869 HKDF-SHA256 with a 32-byte all-zero salt. */
    fun hkdf(secret: ByteArray, info: String, length: Int): ByteArray {
        val prk = hmac(ByteArray(32), secret)
        val out = java.io.ByteArrayOutputStream()
        var t = ByteArray(0)
        var i = 1
        while (out.size() < length) {
            t = hmac(prk, t + info.toByteArray(Charsets.UTF_8) + byteArrayOf(i.toByte()))
            out.write(t)
            i++
        }
        return out.toByteArray().copyOf(length)
    }

    /** Family secret text (base64url, no padding) to its 32 raw bytes. */
    fun decodeSecret(b64url: String): ByteArray {
        val raw = Base64.getUrlDecoder().decode(b64url.trim())
        require(raw.size == 32) { "family secret must be 32 bytes" }
        return raw
    }

    fun channel(secret: ByteArray): String = hex(hkdf(secret, "seih/v2/channel", 8))
    fun envelopeKey(secret: ByteArray): ByteArray = hkdf(secret, "seih/v2/key/envelope", 32)

    fun parentTopic(channel: String) = "wearbro-parent-$channel"
    fun pingTopic(channel: String) = "wearbro-ping-$channel"
    fun watchTopic(channel: String, deviceId: String) = "wearbro-watch-$channel-${deviceId.substringAfter('-')}"

    fun aad(type: String, from: String, ts: Long): ByteArray = "seih2|$type|$from|$ts".toByteArray(Charsets.UTF_8)

    fun randomIv(): ByteArray = ByteArray(12).also { rng.nextBytes(it) }

    /** Returns ciphertext || 16-byte tag. */
    fun seal(key: ByteArray, iv: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            updateAAD(aad)
            doFinal(plaintext)
        }

    /** Returns the plaintext, or null if authentication fails. */
    fun open(key: ByteArray, iv: ByteArray, aad: ByteArray, ctWithTag: ByteArray): ByteArray? = try {
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            updateAAD(aad)
            doFinal(ctWithTag)
        }
    } catch (e: java.security.GeneralSecurityException) {
        null
    }

    /** X-WearBro-Signature value for one relay request. */
    fun signRequest(hmacKey: String, appId: String, timestamp: String, nonce: String, body: ByteArray): String {
        val bodyHash = hex(MessageDigest.getInstance("SHA-256").digest(body))
        val signString = "$appId:$timestamp:$nonce:$bodyHash"
        return hex(hmac(hmacKey.toByteArray(Charsets.UTF_8), signString.toByteArray(Charsets.UTF_8)))
    }

    /** Device id suffix: first 6 hex of SHA-256(ANDROID_ID). */
    fun idSuffix(androidId: String): String =
        hex(MessageDigest.getInstance("SHA-256").digest(androidId.toByteArray(Charsets.UTF_8))).take(6)
}
