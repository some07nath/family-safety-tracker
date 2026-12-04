package com.familysafety.tracker.util

import android.net.Uri
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object CircleCrypto {
    private const val CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private const val GCM_IV_LENGTH = 12
    private const val GCM_TAG_BITS = 128
    private val random = SecureRandom()

    fun generateCircleCode(): String {
        val chars = CharArray(8) { CODE_ALPHABET[random.nextInt(CODE_ALPHABET.length)] }
        val raw = String(chars)
        return "FS-${raw.substring(0, 4)}-${raw.substring(4, 8)}"
    }

    fun buildQrPayload(circleCode: String): String {
        return "familysafety://join?code=${Uri.encode(circleCode)}"
    }

    fun normalizeCode(rawInput: String): String? {
        var candidate = rawInput.trim()
        if (candidate.contains("code=", ignoreCase = true)) {
            val parsed = runCatching { Uri.parse(candidate).getQueryParameter("code") }.getOrNull()
            if (!parsed.isNullOrBlank()) {
                candidate = parsed
            }
        }
        val alphanum = candidate.uppercase().filter { it in 'A'..'Z' || it in '0'..'9' }
        return when {
            alphanum.length == 10 && alphanum.startsWith("FS") -> {
                "FS-${alphanum.substring(2, 6)}-${alphanum.substring(6, 10)}"
            }
            alphanum.length == 8 -> {
                "FS-${alphanum.substring(0, 4)}-${alphanum.substring(4, 8)}"
            }
            alphanum.length in 4..24 -> alphanum
            else -> null
        }
    }

    fun topicHash(normalizedCode: String): String {
        val digest = sha256("familysafety_topic_v1:$normalizedCode")
        return digest.take(16).joinToString("") { "%02x".format(it) }
    }

    fun encrypt(normalizedCode: String, plaintext: String): String {
        val keyBytes = sha256("familysafety_aes_v1:$normalizedCode")
        val secretKey = SecretKeySpec(keyBytes, "AES")
        val iv = ByteArray(GCM_IV_LENGTH).apply { random.nextBytes(this) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        val encrypted = cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8))
        val combined = ByteArray(iv.size + encrypted.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(encrypted, 0, combined, iv.size, encrypted.size)
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    fun decrypt(normalizedCode: String, encoded: String): String? {
        return try {
            val combined = Base64.decode(encoded, Base64.NO_WRAP)
            if (combined.size <= GCM_IV_LENGTH) return null
            val iv = combined.copyOfRange(0, GCM_IV_LENGTH)
            val ciphertext = combined.copyOfRange(GCM_IV_LENGTH, combined.size)
            val keyBytes = sha256("familysafety_aes_v1:$normalizedCode")
            val secretKey = SecretKeySpec(keyBytes, "AES")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    private fun sha256(input: String): ByteArray {
        return MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(StandardCharsets.UTF_8))
    }
}
