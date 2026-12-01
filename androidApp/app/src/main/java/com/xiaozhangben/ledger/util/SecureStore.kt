package com.xiaozhangben.ledger.util

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.xiaozhangben.ledger.data.Ledger
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

sealed class SecretResult {
    data class Success(val value: String) : SecretResult()
    data object NotConfigured : SecretResult()
    data object KeyUnavailable : SecretResult()
    data object DecryptionFailed : SecretResult()
}

/**
 * API Key 使用 AndroidKeystore 中的不可导出 AES-256/GCM 密钥加密。
 * 数据库只保存 Base64(IV + 密文)，不保存明文，也不打印任何 Key 或密文。
 */
object SecureStore {

    const val SETTINGS_KEY = "ai_api_key_enc"
    private const val KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "xzb_ai_key"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    fun loadSecret(): SecretResult {
        val encoded = Ledger.getSetting(SETTINGS_KEY) ?: return SecretResult.NotConfigured
        val key = loadKey() ?: return SecretResult.KeyUnavailable
        return try {
            val payload = Base64.decode(encoded, Base64.NO_WRAP)
            if (payload.size <= IV_BYTES) return SecretResult.DecryptionFailed
            val iv = payload.copyOfRange(0, IV_BYTES)
            val cipherText = payload.copyOfRange(IV_BYTES, payload.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
            val plain = cipher.doFinal(cipherText).toString(Charsets.UTF_8)
            if (plain.isEmpty()) SecretResult.DecryptionFailed else SecretResult.Success(plain)
        } catch (_: Exception) {
            SecretResult.DecryptionFailed
        }
    }

    /** 保存成功返回 true；失败不覆盖已有密文，也不写日志。 */
    fun saveSecret(plain: String): Boolean {
        if (plain.isEmpty()) return false
        return try {
            val key = loadKey() ?: createKey()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            if (iv.size != IV_BYTES) return false
            val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val payload = iv + encrypted
            Ledger.putSetting(
                SETTINGS_KEY,
                Base64.encodeToString(payload, Base64.NO_WRAP)
            )
            true
        } catch (_: Exception) {
            false
        }
    }

    fun clearSecret() {
        Ledger.deleteSetting(SETTINGS_KEY)
    }

    fun mask(value: String): String {
        val tail = value.takeLast(4)
        return if (value.length <= 4) "****" else "sk-****$tail"
    }

    private fun loadKey(): SecretKey? = try {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        if (!keyStore.containsAlias(ALIAS)) null
        else keyStore.getKey(ALIAS, null) as? SecretKey
    } catch (_: Exception) {
        null
    }

    private fun createKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        keyStore.getKey(ALIAS, null)?.let { return it as SecretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(false)
                .build()
        )
        return generator.generateKey()
    }
}
