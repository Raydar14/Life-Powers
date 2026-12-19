package com.lifepowers.app.connectors

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The Withings developer app details and sign in tokens, kept in EncryptedSharedPreferences
 * ("withings_secrets") under an AES256_GCM master key in the Android keystore. Nothing here goes
 * into backups, and delete everything clears it. Call these off the main thread.
 */
@Singleton
class WithingsSecrets @Inject constructor(@ApplicationContext private val context: Context) {

    data class Setup(val clientId: String?, val clientSecret: String?, val callbackUrl: String?) {
        val complete: Boolean get() = !clientId.isNullOrBlank() && !clientSecret.isNullOrBlank() && !callbackUrl.isNullOrBlank()
    }

    data class Tokens(val accessToken: String, val refreshToken: String, val expiresAtMs: Long)

    /** What the screens may show. Never holds the secret or a token. */
    data class Status(
        val loaded: Boolean = false,
        val clientId: String? = null,
        val callbackUrl: String? = null,
        val hasSecret: Boolean = false,
        val connected: Boolean = false,
    )

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    @Volatile private var prefs: SharedPreferences? = null

    private fun prefs(): SharedPreferences {
        prefs?.let { return it }
        synchronized(this) {
            prefs?.let { return it }
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            val created = EncryptedSharedPreferences.create(
                context,
                FILE,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
            prefs = created
            return created
        }
    }

    private fun get(key: String): String? = runCatching { prefs().getString(key, null) }.getOrNull()?.takeIf { it.isNotBlank() }

    fun setup(): Setup = Setup(get(CLIENT_ID), get(CLIENT_SECRET), get(CALLBACK))

    fun tokens(): Tokens? {
        val access = get(ACCESS) ?: return null
        val refresh = get(REFRESH) ?: return null
        val expires = runCatching { prefs().getLong(EXPIRES, 0L) }.getOrDefault(0L)
        return Tokens(access, refresh, expires)
    }

    /**
     * Saves the developer app details. A blank [clientSecret] keeps the saved one. Changing the
     * client ID signs out, since tokens belong to the app that issued them.
     */
    fun saveSetup(clientId: String, clientSecret: String, callbackUrl: String): Boolean {
        val id = clientId.trim()
        val secret = clientSecret.trim()
        val callback = callbackUrl.trim()
        val ok = runCatching {
            val p = prefs()
            val editor = p.edit()
            if (id != p.getString(CLIENT_ID, null).orEmpty()) editor.remove(ACCESS).remove(REFRESH).remove(EXPIRES)
            if (id.isEmpty()) editor.remove(CLIENT_ID) else editor.putString(CLIENT_ID, id)
            if (secret.isNotEmpty()) editor.putString(CLIENT_SECRET, secret)
            if (callback.isEmpty()) editor.remove(CALLBACK) else editor.putString(CALLBACK, callback)
            editor.commit()
        }.getOrDefault(false)
        refreshStatus()
        return ok
    }

    /** Stores a fresh token pair at once. Withings retires the old refresh token, so this must not be skipped. */
    fun saveTokens(set: WithingsMapper.TokenSet): Boolean {
        val ok = runCatching {
            prefs().edit()
                .putString(ACCESS, set.accessToken)
                .putString(REFRESH, set.refreshToken)
                .putLong(EXPIRES, set.expiresAtMs)
                .commit()
        }.getOrDefault(false)
        refreshStatus()
        return ok
    }

    fun clearTokens(): Boolean {
        val ok = runCatching { prefs().edit().remove(ACCESS).remove(REFRESH).remove(EXPIRES).commit() }.getOrDefault(false)
        refreshStatus()
        return ok
    }

    /** Reads the store again and publishes what the screens may show. */
    fun refreshStatus() {
        val setup = setup()
        _status.value = Status(
            loaded = true,
            clientId = setup.clientId,
            callbackUrl = setup.callbackUrl,
            hasSecret = !setup.clientSecret.isNullOrBlank(),
            connected = tokens() != null,
        )
    }

    companion object {
        const val FILE = "withings_secrets"
        private const val CLIENT_ID = "client_id"
        private const val CLIENT_SECRET = "client_secret"
        private const val CALLBACK = "callback_url"
        private const val ACCESS = "access_token"
        private const val REFRESH = "refresh_token"
        private const val EXPIRES = "expires_at_ms"
    }
}
