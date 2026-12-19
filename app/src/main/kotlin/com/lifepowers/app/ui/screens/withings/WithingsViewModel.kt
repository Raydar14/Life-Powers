package com.lifepowers.app.ui.screens.withings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lifepowers.app.connectors.WithingsApi
import com.lifepowers.app.connectors.WithingsMapper
import com.lifepowers.app.connectors.WithingsSecrets
import com.lifepowers.app.domain.SyncManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.SecureRandom
import javax.inject.Inject

/** Withings setup: the developer app details, the sign in page, and disconnecting. */
@HiltViewModel
class WithingsViewModel @Inject constructor(
    private val secrets: WithingsSecrets,
    private val api: WithingsApi,
    private val syncManager: SyncManager,
) : ViewModel() {

    data class Progress(
        val busy: Boolean = false,
        val note: String? = null,
        val noteOk: Boolean = true,
        /** The sign in page to show, or null when it is closed. */
        val signInUrl: String? = null,
    )

    val status: StateFlow<WithingsSecrets.Status> = secrets.status

    private val _progress = MutableStateFlow(Progress())
    val progress: StateFlow<Progress> = _progress.asStateFlow()

    /** Kept only while the sign in page is open. Read on the main thread. */
    private var pendingState: String? = null
    private var pendingCallback: String? = null
    private var handled = false

    init {
        viewModelScope.launch(Dispatchers.IO) { secrets.refreshStatus() }
    }

    fun save(clientId: String, clientSecret: String, callbackUrl: String) {
        val callback = callbackUrl.trim()
        if (clientId.isBlank()) return note("Add the client ID from your Withings developer app.", ok = false)
        if (!WithingsMapper.isValidCallback(callback)) return note("The callback URL needs to be a full address that starts with https://", ok = false)
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { secrets.saveSetup(clientId, clientSecret, callback) }
            note(if (ok) "Saved." else "This phone's keystore would not save these details.", ok)
        }
    }

    /** Opens the Withings sign in page with a fresh state value. */
    fun connect() {
        val s = status.value
        val clientId = s.clientId
        val callback = s.callbackUrl
        if (clientId.isNullOrBlank() || callback.isNullOrBlank() || !s.hasSecret) {
            return note("Save the client ID, client secret, and callback URL first.", ok = false)
        }
        val state = randomState()
        pendingState = state
        pendingCallback = callback
        handled = false
        _progress.value = Progress(signInUrl = WithingsMapper.authorizeUrl(clientId, callback, state))
    }

    /**
     * Called for every address the sign in page is about to open. Returns true when it was the
     * callback, so the page does not try to load it.
     */
    fun onPageAddress(url: String): Boolean {
        val state = pendingState ?: return false
        val callback = pendingCallback ?: return false
        val result = WithingsMapper.callback(url, callback, state) ?: return false
        if (handled) return true
        handled = true
        pendingState = null
        when (result) {
            is WithingsMapper.Callback.Code -> finish(result.code)
            is WithingsMapper.Callback.Denied -> close("Withings did not connect: ${result.reason.replace('_', ' ')}.", ok = false)
            WithingsMapper.Callback.StateMismatch -> close("That sign in did not match this request, so it was ignored. Try again.", ok = false)
        }
        return true
    }

    fun cancel() {
        pendingState = null
        _progress.value = Progress()
    }

    fun disconnect() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { secrets.clearTokens() }
            note("Disconnected. Readings already saved stay on this phone.", ok = true)
        }
    }

    fun dismissNote() {
        _progress.value = _progress.value.copy(note = null)
    }

    private fun finish(code: String) {
        _progress.value = Progress(busy = true)
        viewModelScope.launch {
            try {
                api.exchangeCode(code)
                close("Connected. Pulling the last year of readings now.", ok = true)
                runCatching { syncManager.syncNow() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                close(e.message ?: "Withings did not connect. Try again.", ok = false)
            }
        }
    }

    private fun close(message: String, ok: Boolean) {
        _progress.value = Progress(note = message, noteOk = ok)
    }

    private fun note(message: String, ok: Boolean) {
        _progress.value = _progress.value.copy(note = message, noteOk = ok)
    }

    private fun randomState(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
