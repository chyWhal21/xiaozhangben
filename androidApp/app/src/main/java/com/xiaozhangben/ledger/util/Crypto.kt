package com.xiaozhangben.ledger.util

import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/*
 * 加密备份：PBKDF2-SHA256（150000 次）+ AES-GCM。
 * 算法与网页版 js/crypto.js 完全一致，两端导出的加密文件可以互相解密。
 */
object Crypto {

    fun sha256Hex(text: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val bytes = md.digest(text.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun b64encode(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)
    private fun b64decode(str: String): ByteArray = Base64.decode(str, Base64.NO_WRAP)

    /* 手写 PBKDF2-HMAC-SHA256：密码按 UTF-8 编码，与 Web Crypto API 行为一致 */
    private fun pbkdf2Sha256(password: ByteArray, salt: ByteArray, iterations: Int, dkLen: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password, "HmacSHA256"))
        val block = salt + byteArrayOf(0, 0, 0, 1)
        var u = mac.doFinal(block)
        var t = u.copyOf()
        repeat(iterations - 1) {
            u = mac.doFinal(u)
            for (i in t.indices) {
                t[i] = (t[i].toInt() xor u[i].toInt()).toByte()
            }
        }
        return t.copyOf(dkLen)
    }

    data class EncryptedPayload(val salt: String, val iv: String, val data: String)

    fun encryptJson(json: String, password: String): EncryptedPayload {
        val rng = SecureRandom()
        val salt = ByteArray(16).also { rng.nextBytes(it) }
        val iv = ByteArray(12).also { rng.nextBytes(it) }
        val key = pbkdf2Sha256(password.toByteArray(Charsets.UTF_8), salt, 150000, 32)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        val enc = cipher.doFinal(json.toByteArray(Charsets.UTF_8))
        return EncryptedPayload(b64encode(salt), b64encode(iv), b64encode(enc))
    }

    /* 密码错误时抛异常 */
    fun decryptJson(payload: EncryptedPayload, password: String): String {
        val salt = b64decode(payload.salt)
        val iv = b64decode(payload.iv)
        val key = pbkdf2Sha256(password.toByteArray(Charsets.UTF_8), salt, 150000, 32)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        val plain = cipher.doFinal(b64decode(payload.data))
        return String(plain, Charsets.UTF_8)
    }
}
