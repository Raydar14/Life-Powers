package com.lifepowers.app.connectors

import com.lifepowers.core.Metrics
import com.lifepowers.core.Sample
import com.lifepowers.core.SourcePriority
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneId

/*
 * Withings Public API response shapes, limited to the fields the app reads. Every reply is an
 * envelope of {status, body}; status 0 is success. Unknown keys are ignored.
 */

@Serializable
data class WithingsEnvelope(val status: Int = -1, val body: JsonElement? = null, val error: String? = null)

@Serializable
data class WithingsTokenBody(
    @SerialName("access_token") val accessToken: String? = null,
    @SerialName("refresh_token") val refreshToken: String? = null,
    @SerialName("expires_in") val expiresIn: Long? = null,
)

@Serializable
data class WithingsMeasureBody(
    val updatetime: Long? = null,
    val timezone: String? = null,
    val measuregrps: List<WithingsGroup> = emptyList(),
    val more: JsonElement? = null,
    val offset: Long? = null,
)

@Serializable
data class WithingsGroup(
    val date: Long? = null,
    val attrib: Int? = null,
    val category: Int? = null,
    val measures: List<WithingsMeasure> = emptyList(),
)

@Serializable
data class WithingsMeasure(val value: Long? = null, val type: Int? = null, val unit: Int? = null)

/** A non zero Withings status. [authFailed] means the token was refused and a refresh may help. */
class WithingsApiException(val status: Int, message: String) : IOException(message) {
    val authFailed: Boolean get() = status in WithingsMapper.AUTH_STATUSES
}

/** Pure mapping between the app and the Withings API: sign in URLs, tokens, and measure pages. */
object WithingsMapper {
    const val SOURCE = SourcePriority.WITHINGS_API
    const val AUTHORIZE_URL = "https://account.withings.com/oauth2_user/authorize2"
    const val TOKEN_URL = "https://wbsapi.withings.net/v2/oauth2"
    const val MEASURE_URL = "https://wbsapi.withings.net/measure"
    const val SCOPE = "user.metrics"
    const val DEFAULT_CALLBACK = "https://localhost/bodypowers"

    /** Weight, fat ratio, fat mass, diastolic, systolic, pulse, muscle, water, bone, pulse wave velocity, visceral fat. */
    val MEAS_TYPES: List<Int> = listOf(1, 6, 8, 9, 10, 11, 76, 77, 88, 91, 170)

    /** Statuses Withings uses for a missing, expired, or refused token. */
    val AUTH_STATUSES: Set<Int> = setOf(100, 101, 102, 200, 401)

    /** Status for too many requests. */
    const val RATE_LIMITED = 601

    val json: Json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        isLenient = true
    }

    fun authorizeUrl(clientId: String, redirectUri: String, state: String): String =
        AUTHORIZE_URL.toHttpUrl().newBuilder()
            .addQueryParameter("response_type", "code")
            .addQueryParameter("client_id", clientId)
            .addQueryParameter("scope", SCOPE)
            .addQueryParameter("redirect_uri", redirectUri)
            .addQueryParameter("state", state)
            .build()
            .toString()

    /** A callback URL is usable when it is a full http or https address. */
    fun isValidCallback(url: String): Boolean = url.trim().toHttpUrlOrNull() != null

    sealed interface Callback {
        data class Code(val code: String) : Callback
        data class Denied(val reason: String) : Callback
        data object StateMismatch : Callback
    }

    /**
     * Reads a page address the sign in page is about to open. Null when it is not the callback, so
     * the page should load normally. The code only counts when the state matches the one sent.
     */
    fun callback(url: String, redirectUri: String, expectedState: String): Callback? {
        val u = url.toHttpUrlOrNull() ?: return null
        val r = redirectUri.trim().toHttpUrlOrNull() ?: return null
        val samePlace = u.scheme == r.scheme && u.host == r.host && u.port == r.port &&
            u.encodedPath.trimEnd('/') == r.encodedPath.trimEnd('/')
        if (!samePlace) return null
        val code = u.queryParameter("code")
        if (code.isNullOrBlank()) return Callback.Denied(u.queryParameter("error") ?: "no code")
        if (u.queryParameter("state") != expectedState) return Callback.StateMismatch
        return Callback.Code(code)
    }

    data class TokenSet(val accessToken: String, val refreshToken: String, val expiresAtMs: Long)

    /** Parses a requesttoken reply. Throws [WithingsApiException] for a non zero status. */
    fun token(body: String, nowMs: Long): TokenSet {
        val env = envelope(body)
        val t = json.decodeFromJsonElement(WithingsTokenBody.serializer(), env.body ?: throw WithingsApiException(-1, "Withings sent an empty reply"))
        val access = t.accessToken?.takeIf { it.isNotBlank() } ?: throw WithingsApiException(-1, "Withings sent no access token")
        val refresh = t.refreshToken?.takeIf { it.isNotBlank() } ?: throw WithingsApiException(-1, "Withings sent no refresh token")
        val seconds = (t.expiresIn ?: DEFAULT_EXPIRES_S).coerceAtLeast(60)
        return TokenSet(access, refresh, nowMs + seconds * 1000)
    }

    data class MeasurePage(val samples: List<Sample>, val more: Boolean, val offset: Long?, val updateTime: Long?)

    /**
     * Turns one getmeas page into samples at each reading's own time. Readings Withings could not
     * tie to this person (attrib 1) and the one entered when the account was made (attrib 4) are
     * skipped, as are goals and anything outside category 1. The page's own time zone gives each
     * reading its local offset; [fallbackOffsetMin] is used when the zone is missing or unknown.
     */
    fun measures(body: String, fallbackOffsetMin: Int): MeasurePage {
        val env = envelope(body)
        val b = env.body?.let { json.decodeFromJsonElement(WithingsMeasureBody.serializer(), it) } ?: WithingsMeasureBody()
        val zone = b.timezone?.let { runCatching { ZoneId.of(it) }.getOrNull() }
        val out = ArrayList<Sample>()
        for (g in b.measuregrps) {
            if (g.attrib == 1 || g.attrib == 4) continue
            if (g.category != null && g.category != 1) continue
            val seconds = g.date ?: continue
            val offsetMin = zone?.rules?.getOffset(Instant.ofEpochSecond(seconds))?.totalSeconds?.div(60) ?: fallbackOffsetMin
            val pressure = g.measures.any { it.type == 9 || it.type == 10 }
            for (m in g.measures) {
                val raw = m.value ?: continue
                val metric = metricFor(m.type ?: continue, pressure) ?: continue
                val value = BigDecimal.valueOf(raw).scaleByPowerOfTen(m.unit ?: 0).toDouble()
                if (!value.isFinite()) continue
                out += Sample(metric, value, seconds * 1000, null, offsetMin, SOURCE)
            }
        }
        return MeasurePage(out, isMore(b.more), b.offset, b.updatetime)
    }

    /** Pulse counts only beside a pressure reading; a scale's standing pulse is left out. */
    fun metricFor(type: Int, pressureGroup: Boolean): String? = when (type) {
        1 -> Metrics.WEIGHT
        6 -> Metrics.BODY_FAT_PCT
        8 -> Metrics.BODY_FAT_KG
        76 -> Metrics.BODY_MUSCLE_KG
        77 -> Metrics.BODY_WATER_KG
        88 -> Metrics.BODY_BONE_KG
        170 -> Metrics.BODY_VISCERAL_FAT
        91 -> Metrics.VASCULAR_PWV
        9 -> Metrics.BP_DIASTOLIC
        10 -> Metrics.BP_SYSTOLIC
        11 -> if (pressureGroup) Metrics.BP_PULSE else null
        else -> null
    }

    private fun envelope(body: String): WithingsEnvelope {
        val env = runCatching { json.decodeFromString(WithingsEnvelope.serializer(), body) }
            .getOrElse { throw WithingsApiException(-1, "Withings sent a reply the app could not read") }
        if (env.status != 0) throw WithingsApiException(env.status, describe(env.status, env.error))
        return env
    }

    private fun describe(status: Int, error: String?): String = when {
        status in AUTH_STATUSES -> "Withings refused the sign in (status $status)"
        status == RATE_LIMITED -> "Withings asked the app to slow down. It will try again later."
        error.isNullOrBlank() -> "Withings error, status $status"
        else -> "Withings error, status $status: $error"
    }

    private fun isMore(more: JsonElement?): Boolean {
        val p = more as? JsonPrimitive ?: return false
        return p.booleanOrNull ?: p.longOrNull?.let { it != 0L } ?: false
    }

    private const val DEFAULT_EXPIRES_S = 10_800L
}
