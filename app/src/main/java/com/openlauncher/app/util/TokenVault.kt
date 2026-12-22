package com.openlauncher.app.util

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Keeps the GitHub sign-in on the unit, encrypted with a key that never leaves the unit's
 * own key store. Its file is also left out of Android's backups (res/xml/backup_rules).
 */
object TokenVault {
    private const val ALIAS = "mmi_github"
    private const val FILE = "mmi_secret"
    private var cached: String? = null

    @Synchronized
    fun get(context: Context): String? {
        cached?.let { return it }
        // Before the vault the sign-in was stored as plain text: move it over, once.
        val old = context.getSharedPreferences("mmi_dev_upload", Context.MODE_PRIVATE)
        old.getString("token", null)?.let { t ->
            set(context, t)
            old.edit().remove("token").commit()
            return t
        }
        val saved = prefs(context).getString("token", null) ?: return null
        // Unreadable (key store wiped, or copied from another unit): sign in again.
        return runCatching { open(saved) }.getOrNull().also { cached = it }
    }

    @Synchronized
    fun set(context: Context, token: String) {
        cached = token
        // A unit whose key store doesn't work still has the app-private, never backed-up file.
        val sealed = runCatching { seal(token) }.getOrElse {
            TwBridge.log("TokenVault: key store not usable ($it)")
            "p:$token"
        }
        prefs(context).edit().putString("token", sealed).commit()
    }

    @Synchronized
    fun clear(context: Context) {
        cached = null
        prefs(context).edit().clear().commit()
        context.getSharedPreferences("mmi_dev_upload", Context.MODE_PRIVATE).edit().remove("token").commit()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
            generateKey()
        }
    }

    private fun seal(text: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
        return "k:" + b64(c.iv) + ":" + b64(c.doFinal(text.toByteArray()))
    }

    private fun open(saved: String): String {
        if (saved.startsWith("p:")) return saved.drop(2)
        val (_, iv, data) = saved.split(':')
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
        }
        return String(c.doFinal(Base64.decode(data, Base64.NO_WRAP)))
    }
}
