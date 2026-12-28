package com.tele2drive.app.vault

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.tele2drive.app.PrefsStore
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Remembers the vault password between launches. The password is encrypted with a key
 * held in Android Keystore, so the preferences file never contains it as plain text.
 */
object SecureStore {
    private const val ALIAS = "t2d_vault_pw"
    private const val PREF = "vault_pw"
    private const val TRANSFORM = "AES/GCM/NoPadding"

    private fun key(create: Boolean): SecretKey? {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        if (!create) return null
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        kg.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return kg.generateKey()
    }

    fun save(prefs: PrefsStore, password: String) {
        try {
            val c = Cipher.getInstance(TRANSFORM)
            c.init(Cipher.ENCRYPT_MODE, key(true))
            val enc = c.doFinal(password.toByteArray(Charsets.UTF_8))
            prefs.setString(PREF, Base64.encodeToString(c.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(enc, Base64.NO_WRAP))
        } catch (_: Exception) {
            prefs.setString(PREF, "")
        }
    }

    fun load(prefs: PrefsStore): String? {
        val raw = prefs.getString(PREF, "")
        if (raw.isNullOrBlank()) return null
        return try {
            val parts = raw.split(":", limit = 2)
            val k = key(false) ?: return null
            val c = Cipher.getInstance(TRANSFORM)
            c.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
            String(c.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }
}
