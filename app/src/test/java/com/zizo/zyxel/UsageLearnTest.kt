package com.zizo.zyxel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UsageLearnTest {

    private fun req(
        method: String = "GET",
        url: String = "http://192.168.1.1/cgi-bin/DAL?oid=wan_stats&sessionkey=[محجوب]",
        body: String? = null,
        response: String? = null
    ) = RecordedRequest(1000L, method, url, body, null, "js", response)

    @Test
    fun countersParsedFromNestedResponse() {
        val counters = UsageLogic.countersIn(
            """{"result":"ZCFG_SUCCESS","Stats":{"BytesSent":123456,"BytesReceived":"7890","PacketsSent":42,"UpTime":99}}"""
        )
        assertEquals(3, counters.size)
        assertTrue(counters.any { it.label == "Stats.BytesSent" && it.value == 123456L })
        assertTrue(counters.any { it.label == "Stats.BytesReceived" && it.value == 7890L })
    }

    @Test
    fun noCountersInPlainResponse() {
        assertTrue(UsageLogic.countersIn("""{"result":"ZCFG_SUCCESS"}""").isEmpty())
        assertTrue(UsageLogic.countersIn(null).isEmpty())
        assertTrue(UsageLogic.countersIn("not json").isEmpty())
    }

    @Test
    fun candidateWithCounterResponseApproves() {
        val v = UsageLogic.validateCandidate(
            req(response = """{"BytesSent":10,"BytesReceived":20}""")
        )
        assertTrue(v is UsageTemplateValidation.Ok)
    }

    @Test
    fun keywordOnlyWithoutCountersStaysLocked() {
        val v = UsageLogic.validateCandidate(req(response = """{"ok":true}"""))
        assertTrue(v is UsageTemplateValidation.Locked)
        assertTrue(UsageLogic.isStatsCandidate(req()))
    }

    @Test
    fun postStaysLockedEvenWithCounters() {
        val v = UsageLogic.validateCandidate(
            req(method = "POST", response = """{"BytesSent":10}""")
        )
        assertTrue(v is UsageTemplateValidation.Locked)
    }

    @Test
    fun unrecoverableSecretStaysLocked() {
        val v = UsageLogic.validateCandidate(
            req(
                url = "http://192.168.1.1/stats?token=[محجوب]",
                response = """{"BytesSent":10}"""
            )
        )
        assertTrue(v is UsageTemplateValidation.Locked)
    }

    @Test
    fun prepareUrlSubstitutesSessionAndAuthority() {
        val template = ApprovedUsageTemplate(
            "GET",
            "http://192.168.1.1/cgi-bin/DAL?oid=wan_stats&sessionkey=[محجوب]",
            null, null, 5L
        )
        val url = UsageLogic.prepareUrl(template, "abc123", "http://10.0.0.1")
        assertEquals(
            "http://10.0.0.1/cgi-bin/DAL?oid=wan_stats&sessionkey=abc123", url
        )
    }

    @Test
    fun templateRoundTripAndPostRejected() {
        val t = ApprovedUsageTemplate("GET", "http://192.168.1.1/s", null, null, 7L)
        assertEquals(t, UsageLogic.templateFromJson(UsageLogic.templateToJson(t)))
        assertNull(
            UsageLogic.templateFromJson(
                """{"method":"POST","url":"http://x/s","approvedAtMillis":1}"""
            )
        )
    }

    @Test
    fun phoneUsageUnsupportedStaysNull() {
        val u = PhoneUsageLogic.fromStats(-1, -1, -1, -1, 100L, 200L)
        assertNull(u.totalRxBytes)
        assertTrue(!u.hasAny)
        val ok = PhoneUsageLogic.fromStats(1024, 2048, -1, -1, 100L, 200L)
        assertEquals(1024L, ok.totalRxBytes)
        assertNull(ok.mobileRxBytes)
        assertTrue(ok.hasAny)
    }

    @Test
    fun formatBytesExact() {
        assertEquals("512 B", UsageLogic.formatBytes(512))
        assertEquals("1.00 KB", UsageLogic.formatBytes(1024))
        assertEquals("غير متاح", UsageLogic.formatBytes(-1))
    }

    @Test
    fun recordingRedactsResponseSecretsAndMerges() {
        val entry = LearnModeLogic.record(
            1000L, "GET", "http://192.168.1.1/stats", null, null, "js",
            """{"sessionkey":"topsecret","BytesSent":55}"""
        )
        assertTrue(entry.responseSnippet!!.contains("[محجوب]"))
        assertTrue(!entry.responseSnippet!!.contains("topsecret"))
        val list = mutableListOf(
            RecordedRequest(1000L, "GET", "http://192.168.1.1/stats", null, null, "intercept")
        )
        LearnModeLogic.addDeduped(list, entry)
        assertEquals(1, list.size)
        assertTrue(list[0].responseSnippet!!.contains("BytesSent"))
        val restored = LearnModeLogic.fromJson(LearnModeLogic.toJson(list))
        assertEquals(list[0].responseSnippet, restored[0].responseSnippet)
    }
}
