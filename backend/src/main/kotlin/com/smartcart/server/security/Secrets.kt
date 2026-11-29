package com.smartcart.server.security

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Server-side keyed hashing derived from one master secret (SMARTCART_SECRET_KEY): IP hashes, recovery
 * code hashes, idempotency request fingerprints and signed challenge IDs each use their own sub-key.
 */
class Secrets(private val master: ByteArray) {
    init { require(master.size >= 32) { "secret key must be at least 32 bytes" } }

    fun subKey(label: String): ByteArray = hmac(master, label.toByteArray())

    fun hmac(label: String, data: String): ByteArray = hmac(subKey(label), data.toByteArray())

    fun hmacHex(label: String, data: String): String = hmac(label, data).joinToString("") { "%02x".format(it) }

    companion object {
        private val B64 = Base64.getUrlEncoder().withoutPadding()
        private val B64D = Base64.getUrlDecoder()

        fun random(): Secrets = Secrets(ByteArray(32).also(SecureRandom()::nextBytes))

        private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
            Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)
    }
}
