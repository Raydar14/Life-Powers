package com.lifepowers.app.data

import com.lifepowers.app.connectors.WithingsApiException
import com.lifepowers.app.connectors.WithingsMapper
import com.lifepowers.core.Metrics
import com.lifepowers.core.SourcePriority
import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WithingsMapperTest {

    private val scaleAndCuff = """
        {"status":0,"body":{"updatetime":1760600000,"timezone":"America/Los_Angeles","more":0,"offset":0,"measuregrps":[
          {"grpid":1,"attrib":0,"date":1760541000,"category":1,"measures":[
            {"value":64215,"type":1,"unit":-3},{"value":2710,"type":6,"unit":-2},{"value":1740,"type":8,"unit":-2},
            {"value":4450,"type":76,"unit":-2},{"value":3290,"type":77,"unit":-2},{"value":245,"type":88,"unit":-2},
            {"value":62,"type":11,"unit":0},{"value":71,"type":91,"unit":-1},{"value":6,"type":170,"unit":0}]},
          {"grpid":2,"attrib":0,"date":1760544600,"category":1,"measures":[
            {"value":118,"type":10,"unit":0},{"value":76,"type":9,"unit":0},{"value":64,"type":11,"unit":0}]},
          {"grpid":3,"attrib":1,"date":1760548200,"category":1,"measures":[{"value":82000,"type":1,"unit":-3}]},
          {"grpid":4,"attrib":4,"date":1700000000,"category":1,"measures":[{"value":70000,"type":1,"unit":-3}]},
          {"grpid":5,"attrib":0,"date":1760551800,"category":2,"measures":[{"value":60000,"type":1,"unit":-3}]}
        ]}}
    """.trimIndent()

    @Test
    fun scaleReadingBecomesExactBodySamples() {
        val page = WithingsMapper.measures(scaleAndCuff, fallbackOffsetMin = 0)
        val scale = page.samples.filter { it.startUtcMs == 1_760_541_000_000L }.associate { it.metric to it.value }
        assertEquals(64.215, scale[Metrics.WEIGHT])
        assertEquals(27.1, scale[Metrics.BODY_FAT_PCT])
        assertEquals(17.4, scale[Metrics.BODY_FAT_KG])
        assertEquals(44.5, scale[Metrics.BODY_MUSCLE_KG])
        assertEquals(32.9, scale[Metrics.BODY_WATER_KG])
        assertEquals(2.45, scale[Metrics.BODY_BONE_KG])
        assertEquals(7.1, scale[Metrics.VASCULAR_PWV])
        assertEquals(6.0, scale[Metrics.BODY_VISCERAL_FAT])
        // A scale's standing pulse is not a blood pressure pulse.
        assertNull(scale[Metrics.BP_PULSE])
        assertTrue(page.samples.all { it.source == SourcePriority.WITHINGS_API })
    }

    @Test
    fun cuffReadingKeepsPulseAndUsesThePagesTimeZone() {
        val page = WithingsMapper.measures(scaleAndCuff, fallbackOffsetMin = 0)
        val cuff = page.samples.filter { it.startUtcMs == 1_760_544_600_000L }
        assertEquals(mapOf(Metrics.BP_SYSTOLIC to 118.0, Metrics.BP_DIASTOLIC to 76.0, Metrics.BP_PULSE to 64.0), cuff.associate { it.metric to it.value })
        // October 2025 in Los Angeles is daylight time, UTC minus 7.
        assertTrue(cuff.all { it.zoneOffsetMin == -420 })
    }

    @Test
    fun ambiguousSetupAndGoalReadingsAreSkipped() {
        val page = WithingsMapper.measures(scaleAndCuff, fallbackOffsetMin = 0)
        val weights = page.samples.filter { it.metric == Metrics.WEIGHT }
        assertEquals(listOf(64.215), weights.map { it.value })
        assertEquals(1_760_600_000L, page.updateTime)
        assertFalse(page.more)
    }

    @Test
    fun pagingFollowsMoreAndOffset() {
        val body = """{"status":0,"body":{"updatetime":5,"measuregrps":[],"more":1,"offset":250}}"""
        val page = WithingsMapper.measures(body, fallbackOffsetMin = 60)
        assertTrue(page.more)
        assertEquals(250L, page.offset)
    }

    @Test
    fun unknownZoneFallsBackToThePhonesOffset() {
        val body = """{"status":0,"body":{"timezone":"Not/AZone","measuregrps":[{"attrib":0,"date":1760541000,"category":1,"measures":[{"value":70,"type":1,"unit":0}]}]}}"""
        val s = WithingsMapper.measures(body, fallbackOffsetMin = 120).samples.single()
        assertEquals(120, s.zoneOffsetMin)
        assertEquals(70.0, s.value)
    }

    @Test
    fun refusedTokenIsAnAuthFailure() {
        val e = assertFailsWith<WithingsApiException> { WithingsMapper.measures("""{"status":401,"body":{},"error":"invalid_token"}""", 0) }
        assertTrue(e.authFailed)
        val slow = assertFailsWith<WithingsApiException> { WithingsMapper.measures("""{"status":601,"body":{}}""", 0) }
        assertFalse(slow.authFailed)
    }

    @Test
    fun tokenReplyGivesBothTokensAndExpiry() {
        val body = """{"status":0,"body":{"userid":"363","access_token":"a1","refresh_token":"r1","expires_in":10800,"scope":"user.metrics","token_type":"Bearer"}}"""
        val t = WithingsMapper.token(body, nowMs = 1_000L)
        assertEquals("a1", t.accessToken)
        assertEquals("r1", t.refreshToken)
        assertEquals(1_000L + 10_800_000L, t.expiresAtMs)
    }

    @Test
    fun tokenReplyWithoutRefreshTokenFails() {
        assertFailsWith<WithingsApiException> { WithingsMapper.token("""{"status":0,"body":{"access_token":"a1"}}""", 0L) }
    }

    @Test
    fun authorizeUrlCarriesEveryParameter() {
        val url = WithingsMapper.authorizeUrl("client 1", "https://localhost/bodypowers", "abc").toHttpUrl()
        assertEquals("account.withings.com", url.host)
        assertEquals("code", url.queryParameter("response_type"))
        assertEquals("client 1", url.queryParameter("client_id"))
        assertEquals("user.metrics", url.queryParameter("scope"))
        assertEquals("https://localhost/bodypowers", url.queryParameter("redirect_uri"))
        assertEquals("abc", url.queryParameter("state"))
    }

    @Test
    fun callbackIsCaughtOnlyAtTheRegisteredAddress() {
        val cb = "https://localhost/bodypowers"
        assertNull(WithingsMapper.callback("https://account.withings.com/oauth2_user/login?x=1", cb, "s1"))
        assertNull(WithingsMapper.callback("https://localhost/other?code=c&state=s1", cb, "s1"))
        assertEquals(WithingsMapper.Callback.Code("c9"), WithingsMapper.callback("https://localhost/bodypowers/?code=c9&state=s1", cb, "s1"))
        assertEquals(WithingsMapper.Callback.StateMismatch, WithingsMapper.callback("https://localhost/bodypowers?code=c9&state=zz", cb, "s1"))
        assertEquals(WithingsMapper.Callback.Denied("access_denied"), WithingsMapper.callback("https://localhost/bodypowers?error=access_denied&state=s1", cb, "s1"))
    }

    @Test
    fun callbackMustBeAFullAddress() {
        assertTrue(WithingsMapper.isValidCallback("https://example.org/withings"))
        assertFalse(WithingsMapper.isValidCallback("localhost/bodypowers"))
    }
}
