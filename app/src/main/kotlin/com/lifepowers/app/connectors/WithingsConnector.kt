package com.lifepowers.app.connectors

import com.lifepowers.app.domain.Connector
import com.lifepowers.app.domain.ConnectorResult
import com.lifepowers.core.Sample
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Talks to the Withings Public API with the person's own developer app. Tokens last three hours;
 * each refresh returns a new refresh token and retires the old one, so the new pair is saved before
 * anything else uses it, and refreshes are serialized so two syncs cannot spend the same one.
 */
@Singleton
class WithingsApi @Inject constructor(
    private val http: OkHttpClient,
    private val secrets: WithingsSecrets,
) {
    private val lock = Mutex()

    /** Trades the code from the sign in page for tokens. The code is valid for 30 seconds. */
    suspend fun exchangeCode(code: String) = withContext(Dispatchers.IO) {
        val setup = secrets.setup()
        val clientId = setup.clientId ?: throw IOException("Add the Withings client ID first.")
        val clientSecret = setup.clientSecret ?: throw IOException("Add the Withings client secret first.")
        val callback = setup.callbackUrl ?: throw IOException("Add the callback URL first.")
        val body = post(
            WithingsMapper.TOKEN_URL,
            mapOf(
                "action" to "requesttoken",
                "grant_type" to "authorization_code",
                "client_id" to clientId,
                "client_secret" to clientSecret,
                "code" to code,
                "redirect_uri" to callback,
            ),
        )
        val set = WithingsMapper.token(body, System.currentTimeMillis())
        if (!secrets.saveTokens(set)) throw IOException("This phone's keystore would not save the Withings sign in.")
    }

    /**
     * A usable access token. Refreshes when the saved one is within a minute of expiring, or when
     * [refused] is the token Withings just turned down and nothing newer has been saved since.
     */
    suspend fun accessToken(refused: String? = null): String = lock.withLock {
        withContext(Dispatchers.IO) {
            val saved = secrets.tokens() ?: throw IOException(NOT_CONNECTED)
            val stale = refused != null && saved.accessToken == refused
            if (!stale && saved.expiresAtMs - 60_000 > System.currentTimeMillis()) return@withContext saved.accessToken
            refresh(saved)
        }
    }

    private fun refresh(saved: WithingsSecrets.Tokens): String {
        val setup = secrets.setup()
        val clientId = setup.clientId ?: throw IOException(NOT_CONNECTED)
        val clientSecret = setup.clientSecret ?: throw IOException(NOT_CONNECTED)
        val body = post(
            WithingsMapper.TOKEN_URL,
            mapOf(
                "action" to "requesttoken",
                "grant_type" to "refresh_token",
                "client_id" to clientId,
                "client_secret" to clientSecret,
                "refresh_token" to saved.refreshToken,
            ),
        )
        val set = try {
            WithingsMapper.token(body, System.currentTimeMillis())
        } catch (e: WithingsApiException) {
            // 503 is how Withings reports a refresh token it no longer accepts.
            if (e.authFailed || e.status == 503) throw IOException(EXPIRED, e)
            throw e
        }
        if (!secrets.saveTokens(set)) throw IOException("This phone's keystore would not save the Withings sign in.")
        return set.accessToken
    }

    /** One getmeas page as raw JSON. Readings changed since [lastUpdateS], real measures only. */
    suspend fun measurePage(accessToken: String, lastUpdateS: Long, offset: Long?): String = withContext(Dispatchers.IO) {
        val form = buildMap {
            put("action", "getmeas")
            put("meastypes", WithingsMapper.MEAS_TYPES.joinToString(","))
            put("category", "1")
            put("lastupdate", lastUpdateS.toString())
            if (offset != null) put("offset", offset.toString())
        }
        post(WithingsMapper.MEASURE_URL, form, accessToken)
    }

    private fun post(url: String, form: Map<String, String>, bearer: String? = null): String {
        val body = FormBody.Builder().apply { form.forEach { (k, v) -> add(k, v) } }.build()
        val request = Request.Builder().url(url).post(body).apply {
            if (bearer != null) header("Authorization", "Bearer $bearer")
        }.build()
        return http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Withings HTTP ${response.code}")
            response.body?.string() ?: throw IOException("Withings sent an empty reply")
        }
    }

    companion object {
        const val NOT_CONNECTED = "Withings is not connected."
        const val EXPIRED = "The Withings sign in has ended. Open Settings, then Withings, and connect again."
    }
}

/**
 * Withings scale and blood pressure cuff readings through the Public API. The cursor is the
 * server's own update time from the last full sync, so readings that were added or edited since
 * are fetched again; a first sync goes back a year. A token Withings refuses is refreshed once.
 */
@Singleton
class WithingsConnector @Inject constructor(
    private val api: WithingsApi,
    private val secrets: WithingsSecrets,
) : Connector {

    override val id: String = ID
    override val displayName: String = "Withings"

    override suspend fun isAvailable(): Boolean = withContext(Dispatchers.IO) {
        secrets.setup().complete && secrets.tokens() != null
    }

    override suspend fun sync(cursor: String?, zoneOffsetMin: Int): ConnectorResult {
        val nowS = System.currentTimeMillis() / 1000
        val since = cursor?.toLongOrNull()?.takeIf { it in 1..nowS } ?: (nowS - FIRST_SYNC_DAYS * 86_400L)
        var token = api.accessToken()

        suspend fun page(offset: Long?): WithingsMapper.MeasurePage = try {
            WithingsMapper.measures(api.measurePage(token, since, offset), zoneOffsetMin)
        } catch (e: WithingsApiException) {
            if (!e.authFailed) throw e
            token = api.accessToken(refused = token)
            WithingsMapper.measures(api.measurePage(token, since, offset), zoneOffsetMin)
        }

        val samples = ArrayList<Sample>()
        var updateTime: Long? = null
        var offset: Long? = null
        var pages = 0
        var more: Boolean
        do {
            val p = page(offset)
            if (updateTime == null) updateTime = p.updateTime
            samples += p.samples
            offset = p.offset
            more = p.more && offset != null
            pages++
        } while (more && pages < MAX_PAGES)

        // A cut short history keeps the old cursor so the rest is fetched next time.
        val next = if (more) cursor else (updateTime ?: nowS).toString()
        return ConnectorResult(samples, emptyList(), next)
    }

    companion object {
        const val ID = "withings"
        private const val FIRST_SYNC_DAYS = 365L
        private const val MAX_PAGES = 200
    }
}
