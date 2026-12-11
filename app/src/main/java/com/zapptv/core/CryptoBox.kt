package com.zapptv.core

import android.content.Context
import android.os.Build
import android.security.KeyPairGeneratorSpec
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.util.Calendar
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import javax.security.auth.x500.X500Principal

/**
 * Encrypts secrets (server URLs, usernames, passwords) with a key that lives inside the
 * Android Keystore. The key never leaves the secure hardware/TEE and cannot be exported,
 * so a copied database or settings file is useless on any other device.
 *
 * API 23+: AES-256-GCM key generated directly inside the Keystore.
 * API 21-22: an AES key is generated in software, wrapped with an RSA key-pair that lives
 * in the Keystore, and only the wrapped form is stored.
 */
object CryptoBox {
    private const val ALIAS = "zapp_master_v1"
    private const val ANDROID_KS = "AndroidKeyStore"
    private const val PREF = "zapp_kw"
    @Volatile private var cached: SecretKey? = null
    private lateinit var app: Context

    fun init(ctx: Context) { app = ctx.applicationContext }

    private fun key(): SecretKey {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val k = if (Build.VERSION.SDK_INT >= 23) keyM() else keyLegacy()
            cached = k
            return k
        }
    }

    private fun keyM(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KS).apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KS)
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    @Suppress("DEPRECATION")
    private fun keyLegacy(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KS).apply { load(null) }
        if (!ks.containsAlias(ALIAS)) {
            val start = Calendar.getInstance()
            val end = Calendar.getInstance().apply { add(Calendar.YEAR, 30) }
            val spec = KeyPairGeneratorSpec.Builder(app)
                .setAlias(ALIAS)
                .setSubject(X500Principal("CN=$ALIAS"))
                .setSerialNumber(BigInteger.ONE)
                .setStartDate(start.time).setEndDate(end.time)
                .build()
            val kpg = KeyPairGenerator.getInstance("RSA", ANDROID_KS)
            kpg.initialize(spec)
            kpg.generateKeyPair()
        }
        val sp = app.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val wrapped = sp.getString("w", null)
        val priv = ks.getKey(ALIAS, null) as PrivateKey
        if (wrapped != null) {
            val c = Cipher.getInstance("RSA/ECB/PKCS1Padding")
            c.init(Cipher.DECRYPT_MODE, priv)
            return SecretKeySpec(c.doFinal(Base64.decode(wrapped, Base64.NO_WRAP)), "AES")
        }
        val raw = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val pub: PublicKey = ks.getCertificate(ALIAS).publicKey
        val c = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        c.init(Cipher.ENCRYPT_MODE, pub)
        sp.edit().putString("w", Base64.encodeToString(c.doFinal(raw), Base64.NO_WRAP)).apply()
        return SecretKeySpec(raw, "AES")
    }

    fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        if (Build.VERSION.SDK_INT >= 23) {
            c.init(Cipher.ENCRYPT_MODE, key())
        } else {
            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            c.init(Cipher.ENCRYPT_MODE, key(), GCMParameterSpec(128, iv))
        }
        val iv = c.iv
        val ct = c.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(iv + ct, Base64.NO_WRAP)
    }

    fun decrypt(enc: String): String {
        if (enc.isEmpty()) return ""
        return try {
            val all = Base64.decode(enc, Base64.NO_WRAP)
            val iv = all.copyOfRange(0, 12)
            val ct = all.copyOfRange(12, all.size)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            String(c.doFinal(ct), Charsets.UTF_8)
        } catch (e: Exception) {
            ""
        }
    }

    // ---------- password based (backup files) ----------
    private val MAGIC = "ZTV1".toByteArray()

    private fun pbk(password: String, salt: ByteArray): SecretKey {
        val f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1")
        val spec = PBEKeySpec(password.toCharArray(), salt, 20000, 256)
        return SecretKeySpec(f.generateSecret(spec).encoded, "AES")
    }

    fun encryptWithPassword(data: ByteArray, password: String): ByteArray {
        val rnd = SecureRandom()
        val salt = ByteArray(16).also { rnd.nextBytes(it) }
        val iv = ByteArray(12).also { rnd.nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, pbk(password, salt), GCMParameterSpec(128, iv))
        return MAGIC + salt + iv + c.doFinal(data)
    }

    /** returns null when password is wrong or file is corrupt */
    fun decryptWithPassword(blob: ByteArray, password: String): ByteArray? {
        return try {
            if (blob.size < 33 || !blob.copyOfRange(0, 4).contentEquals(MAGIC)) return null
            val salt = blob.copyOfRange(4, 20)
            val iv = blob.copyOfRange(20, 32)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, pbk(password, salt), GCMParameterSpec(128, iv))
            c.doFinal(blob.copyOfRange(32, blob.size))
        } catch (e: Exception) {
            null
        }
    }
}
