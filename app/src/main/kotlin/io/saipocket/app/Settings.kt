package io.saipocket.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import io.saipocket.core.Connection
import io.saipocket.core.decodeConnections
import io.saipocket.core.encodeConnections
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class ModelOptions(val temperature: Double, val maxTokens: Int, val maxSteps: Int, val prompt: String)

/** Settings in SharedPreferences. API keys are stored encrypted with a key that never leaves the Android Keystore. */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var connections: List<Connection>
        get() = decodeConnections(prefs.getString("connections", "[]").orEmpty())
        private set(value) = prefs.edit { putString("connections", encodeConnections(value)) }

    var currentId: String
        get() = prefs.getString("current", "").orEmpty()
        set(value) = prefs.edit { putString("current", value) }

    val current: Connection? get() = connections.let { all -> all.firstOrNull { it.id == currentId } ?: all.firstOrNull() }

    var options: ModelOptions
        get() = ModelOptions(
            prefs.getString("temperature", null)?.toDoubleOrNull() ?: 0.5, prefs.getInt("max_tokens", DEFAULT_MAX_TOKENS),
            prefs.getInt("max_steps", 50), prefs.getString("prompt", "").orEmpty(),
        )
        set(o) = prefs.edit {
            putString("temperature", o.temperature.toString())
            putInt("max_tokens", o.maxTokens)
            putInt("max_steps", o.maxSteps)
            putString("prompt", o.prompt)
        }

    init {
        // 0.1-0.3 offered 4096 and cut long replies; a value nobody chose moves up once
        if (prefs.getInt("options_version", 1) < 2) prefs.edit {
            if (prefs.getInt("max_tokens", 0) == 4096) remove("max_tokens")
            putInt("options_version", 2)
        }
    }

    /** [key] null leaves the stored key as it is, an empty one removes it. */
    fun save(connection: Connection, key: String?) {
        if (key != null) saveKey(connection.id, key)
        val all = connections
        connections = if (all.any { it.id == connection.id }) all.map { if (it.id == connection.id) connection else it } else all + connection
    }

    fun delete(id: String) {
        connections = connections.filter { it.id != id }
        prefs.edit { remove("key_$id") }
    }

    var voiceLanguage: String
        get() = prefs.getString("voice_language", null) ?: "ru-RU"
        set(value) = prefs.edit { putString("voice_language", value) }

    var voiceName: String
        get() = prefs.getString("voice_name", "").orEmpty()
        set(value) = prefs.edit { putString("voice_name", value) }

    var searchUrl: String
        get() = prefs.getString("search_url", "").orEmpty()
        set(value) = prefs.edit { putString("search_url", value) }

    /** An empty [key] removes the stored one. */
    fun saveKey(id: String, key: String) = prefs.edit {
        if (key.isBlank()) remove("key_$id") else putString("key_$id", encrypt(key.trim()))
    }

    fun hasKey(id: String) = prefs.contains("key_$id")

    /** Empty when there is no key, or the Keystore no longer opens it (then it has to be typed again). */
    fun key(id: String): String = prefs.getString("key_$id", null)?.let { runCatching { decrypt(it) }.getOrNull() }.orEmpty()

    private fun secret(): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).apply {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build()
            )
        }.generateKey()
    }

    private fun encrypt(text: String): String {
        val cipher = Cipher.getInstance(CIPHER).apply { init(Cipher.ENCRYPT_MODE, secret()) }
        return Base64.encodeToString(cipher.iv + cipher.doFinal(text.toByteArray()), Base64.NO_WRAP)
    }

    private fun decrypt(text: String): String {
        val raw = Base64.decode(text, Base64.NO_WRAP)
        val cipher = Cipher.getInstance(CIPHER).apply { init(Cipher.DECRYPT_MODE, secret(), GCMParameterSpec(128, raw, 0, IV_BYTES)) }
        return String(cipher.doFinal(raw, IV_BYTES, raw.size - IV_BYTES))
    }

    companion object {
        /** The Cloudflare Access token of the search, stored like the API keys. */
        const val DEFAULT_MAX_TOKENS = 16384
        const val SEARCH_ID = "search-id"
        const val SEARCH_SECRET = "search-secret"
        private const val KEYSTORE = "AndroidKeyStore"
        private const val ALIAS = "saipocket"
        private const val CIPHER = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
    }
}
