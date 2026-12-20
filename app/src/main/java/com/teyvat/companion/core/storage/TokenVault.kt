package com.teyvat.companion.core.storage

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.teyvat.companion.core.crypto.SaltConfig
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

@Serializable
data class AccountTokens(
    val aid: String = "",
    val mid: String = "",
    val stoken: String = "",
    val ltokenV2: String = "",
    val cookieTokenV2: String = "",
    val ltoken: String = "",
    val cookieToken: String = ""
) {
    fun hasStoken(): Boolean = stoken.isNotBlank() && (mid.isNotBlank() || aid.isNotBlank())
    fun hasWebCookie(): Boolean =
        ltokenV2.isNotBlank() || cookieTokenV2.isNotBlank() || ltoken.isNotBlank() || cookieToken.isNotBlank()
}

/**
 * Encrypted local credential store backed by Android Keystore (AES256_GCM).
 * Never logs raw credentials. Falls back gracefully to private SharedPreferences
 * only if Keystore is unavailable on a broken custom ROM.
 */
class TokenVault(context: Context, private val json: Json) {

    private val prefs: SharedPreferences = createPreferences(context.applicationContext)

    var isUsingEncryption: Boolean = false
        private set

    private fun createPreferences(context: Context): SharedPreferences {
        return try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            val encrypted = EncryptedSharedPreferences.create(
                context,
                ENCRYPTED_PREF_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
            isUsingEncryption = true
            encrypted
        } catch (_: Throwable) {
            isUsingEncryption = false
            context.getSharedPreferences(FALLBACK_PREF_NAME, Context.MODE_PRIVATE)
        }
    }

    fun getOrCreateDeviceId(): String {
        val existing = prefs.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val created = UUID.randomUUID().toString().lowercase()
        prefs.edit().putString(KEY_DEVICE_ID, created).apply()
        return created
    }

    fun getDeviceFp(): String = prefs.getString(KEY_DEVICE_FP, null).orEmpty()

    fun saveDeviceFp(fp: String) {
        if (fp.isNotBlank()) {
            prefs.edit().putString(KEY_DEVICE_FP, fp).apply()
        }
    }

    fun getSaltConfig(): SaltConfig {
        val raw = prefs.getString(KEY_SALT_CONFIG, null) ?: return SaltConfig()
        return runCatching { json.decodeFromString<SaltConfig>(raw) }.getOrDefault(SaltConfig())
    }

    fun saveSaltConfig(config: SaltConfig) {
        prefs.edit().putString(KEY_SALT_CONFIG, json.encodeToString(config)).apply()
    }

    fun saveTokens(uid: String, tokens: AccountTokens) {
        prefs.edit().putString(tokenKey(uid), json.encodeToString(tokens)).apply()
    }

    fun getTokens(uid: String): AccountTokens? {
        val raw = prefs.getString(tokenKey(uid), null) ?: return null
        return runCatching { json.decodeFromString<AccountTokens>(raw) }.getOrNull()
    }

    fun deleteTokens(uid: String) {
        prefs.edit().remove(tokenKey(uid)).apply()
    }

    fun clearAll() {
        val deviceId = getOrCreateDeviceId()
        prefs.edit().clear().putString(KEY_DEVICE_ID, deviceId).apply()
    }

    private fun tokenKey(uid: String): String = "tokens_$uid"

    companion object {
        private const val ENCRYPTED_PREF_NAME = "teyvat_token_vault_enc"
        private const val FALLBACK_PREF_NAME = "teyvat_token_vault_fallback"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_DEVICE_FP = "device_fp"
        private const val KEY_SALT_CONFIG = "salt_config"

        fun buildStokenCookie(tokens: AccountTokens): String {
            val parts = mutableListOf<String>()
            if (tokens.stoken.isNotBlank()) parts += "stoken=${tokens.stoken}"
            if (tokens.mid.isNotBlank()) parts += "mid=${tokens.mid}"
            if (tokens.aid.isNotBlank()) {
                parts += "stuid=${tokens.aid}"
                parts += "account_id=${tokens.aid}"
            }
            return parts.joinToString("; ")
        }

        fun buildWebCookie(tokens: AccountTokens): String {
            val parts = mutableListOf<String>()
            if (tokens.aid.isNotBlank()) {
                parts += "ltuid_v2=${tokens.aid}"
                parts += "account_id_v2=${tokens.aid}"
                parts += "ltuid=${tokens.aid}"
                parts += "account_id=${tokens.aid}"
            }
            if (tokens.mid.isNotBlank()) {
                parts += "ltmid_v2=${tokens.mid}"
                parts += "account_mid_v2=${tokens.mid}"
            }
            if (tokens.ltokenV2.isNotBlank()) parts += "ltoken_v2=${tokens.ltokenV2}"
            if (tokens.cookieTokenV2.isNotBlank()) parts += "cookie_token_v2=${tokens.cookieTokenV2}"
            if (tokens.ltoken.isNotBlank()) parts += "ltoken=${tokens.ltoken}"
            if (tokens.cookieToken.isNotBlank()) parts += "cookie_token=${tokens.cookieToken}"
            return parts.joinToString("; ")
        }
    }
}
