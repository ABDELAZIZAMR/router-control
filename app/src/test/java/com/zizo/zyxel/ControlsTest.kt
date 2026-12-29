package com.zizo.zyxel

import org.junit.Assert.*
import org.junit.Test
import java.util.Calendar

class ControlsTest {

    private fun cal(dayOfWeek: Int, hour: Int, minute: Int): Calendar {
        val c = Calendar.getInstance()
        c.set(2026, Calendar.DECEMBER, 27, hour, minute, 0) // Sunday
        c.set(Calendar.MILLISECOND, 0)
        c.add(Calendar.DAY_OF_YEAR, dayOfWeek - Calendar.SUNDAY)
        return c
    }

    @Test fun scheduleSameDayWindow() {
        val r = ScheduleRule("AA:BB:CC:00:00:01", "x", 22 * 60, 23 * 60, 127, true)
        assertFalse(ScheduleLogic.desiredBlockedAt(r, cal(Calendar.SUNDAY, 21, 59)))
        assertTrue(ScheduleLogic.desiredBlockedAt(r, cal(Calendar.SUNDAY, 22, 0)))
        assertTrue(ScheduleLogic.desiredBlockedAt(r, cal(Calendar.SUNDAY, 22, 59)))
        assertFalse(ScheduleLogic.desiredBlockedAt(r, cal(Calendar.SUNDAY, 23, 0)))
    }

    @Test fun scheduleOvernightBelongsToStartDay() {
        // Block Mon 22:00 -> Tue 07:00 only.
        val r = ScheduleRule(
            "AA:BB:CC:00:00:01", "x", 22 * 60, 7 * 60,
            1 shl (Calendar.MONDAY - 1), true
        )
        assertTrue(ScheduleLogic.desiredBlockedAt(r, cal(Calendar.MONDAY, 23, 0)))
        assertTrue(ScheduleLogic.desiredBlockedAt(r, cal(Calendar.TUESDAY, 6, 0)))
        assertFalse(ScheduleLogic.desiredBlockedAt(r, cal(Calendar.TUESDAY, 23, 0)))
        assertFalse(ScheduleLogic.desiredBlockedAt(r, cal(Calendar.MONDAY, 6, 0)))
    }

    @Test fun scheduleNextTransitionAndValidation() {
        val r = ScheduleRule("AA:BB:CC:00:00:01", "x", 22 * 60, 7 * 60, 127, true)
        val from = cal(Calendar.SUNDAY, 21, 0).timeInMillis
        val next = ScheduleLogic.nextTransition(r, from)!!
        assertTrue(next.second)
        assertEquals(cal(Calendar.SUNDAY, 22, 0).timeInMillis, next.first)
        assertEquals(22 * 60, ScheduleLogic.parseTime("22:00"))
        assertNull(ScheduleLogic.parseTime("25:00"))
        assertNull(ScheduleLogic.parseTime("x"))
        assertFalse(ScheduleLogic.isValid(r.copy(blockEndMin = r.blockStartMin)))
        assertFalse(ScheduleLogic.isValid(r.copy(daysMask = 0)))
        assertFalse(ScheduleLogic.desiredBlockedAt(
            r.copy(enabled = false), cal(Calendar.SUNDAY, 23, 0)))
    }

    @Test fun scheduleJsonRoundTrip() {
        val rules = listOf(
            ScheduleRule("AA:BB:CC:00:00:01", "TV", 1320, 420, 62, true)
        )
        assertEquals(rules, ScheduleLogic.fromJson(ScheduleLogic.toJson(rules)))
    }

    @Test fun quotaEvaluateRealCountersOnly() {
        val rule = QuotaRule(
            "AA:BB:CC:00:00:01", "x", QuotaLogic.gbToBytes(1.0)!!,
            true, 1000L, 0L
        )
        assertTrue(QuotaLogic.evaluate(rule, null) is QuotaState.Unavailable)
        assertTrue(QuotaLogic.evaluate(rule.copy(baselineBytes = null), 5000)
            is QuotaState.Unavailable)
        // Counter reset (router reboot) is unavailable, never guessed.
        assertTrue(QuotaLogic.evaluate(rule, 500) is QuotaState.Unavailable)
        val within = QuotaLogic.evaluate(rule, 1000 + 1024) as QuotaState.Within
        assertEquals(1024L, within.usedBytes)
        assertTrue(QuotaLogic.evaluate(rule, 1000 + rule.limitBytes)
            is QuotaState.Exceeded)
        assertNull(QuotaLogic.gbToBytes(0.0))
        assertNull(QuotaLogic.gbToBytes(-1.0))
    }

    @Test fun perDeviceCountersRequireMacAndBytes() {
        val json = """{"result":"ZCFG_SUCCESS","devices":[
            {"PhysAddress":"AA:BB:CC:00:00:01","BytesReceived":100,"BytesSent":50},
            {"PhysAddress":"AA:BB:CC:00:00:02","PacketsReceived":9},
            {"BytesReceived":999}]}"""
        val map = QuotaLogic.perDeviceCountersIn(json)
        assertEquals(150L, map["AA:BB:CC:00:00:01"])
        assertFalse(map.containsKey("AA:BB:CC:00:00:02"))
        assertEquals(1, map.size)
        assertTrue(QuotaLogic.perDeviceCountersIn(null).isEmpty())
        assertTrue(QuotaLogic.perDeviceCountersIn("not json").isEmpty())
    }

    @Test fun quotaJsonRoundTrip() {
        val rules = listOf(QuotaRule(
            "AA:BB:CC:00:00:01", "TV", 10737418240L, true, 123L, 456L
        ))
        assertEquals(rules, QuotaLogic.fromJson(QuotaLogic.toJson(rules)))
    }

    private fun qosRecorded(body: String, url: String = "http://192.168.1.1/mock-qos") =
        RecordedRequest(0L, "POST", url, body, "application/json", "js", null)

    @Test fun qosValidateOkAndLocks() {
        val ok = QosLogic.validateCandidate(qosRecorded(
            """{"PhysAddress":"AA:BB:CC:00:00:01","RateLimitKbps":1500,"sessionkey":"${LearnModeLogic.REDACTED}"}"""
        ))
        assertTrue(ok is QosValidation.Ok)
        val t = (ok as QosValidation.Ok).template
        assertEquals("RateLimitKbps", t.rateField)
        assertEquals(1500L, t.recordedRateRaw)
        // No MAC, two MACs, unknown unit, secret, ambiguous rates: locked.
        assertTrue(QosLogic.validateCandidate(qosRecorded(
            """{"RateLimitKbps":1500}""")) is QosValidation.Locked)
        assertTrue(QosLogic.validateCandidate(qosRecorded(
            """{"PhysAddress":"AA:BB:CC:00:00:01","Other":"AA:BB:CC:00:00:02","RateLimitKbps":1500}"""))
            is QosValidation.Locked)
        assertTrue(QosLogic.validateCandidate(qosRecorded(
            """{"PhysAddress":"AA:BB:CC:00:00:01","RateLimit":1500}"""))
            is QosValidation.Locked)
        assertTrue(QosLogic.validateCandidate(qosRecorded(
            """{"PhysAddress":"AA:BB:CC:00:00:01","RateLimitKbps":1500,"password":"${LearnModeLogic.REDACTED}"}"""))
            is QosValidation.Locked)
        assertTrue(QosLogic.validateCandidate(qosRecorded(
            """{"PhysAddress":"AA:BB:CC:00:00:01","RateLimitKbps":1500,"SpeedLimitKbps":3000}"""))
            is QosValidation.Locked)
    }

    @Test fun qosPrepareSubstitutesMacSessionAndRate() {
        val t = (QosLogic.validateCandidate(qosRecorded(
            """{"PhysAddress":"AA:BB:CC:00:00:01","RateLimitKbps":1500,"sessionkey":"${LearnModeLogic.REDACTED}"}"""
        )) as QosValidation.Ok).template
        val prepared = QosLogic.prepare(
            t, "AA:BB:CC:00:00:09", 3.0, "live-session", "http://192.168.1.1"
        )
        assertTrue(prepared.body!!.contains("AA:BB:CC:00:00:09"))
        assertTrue(prepared.body!!.contains("\"RateLimitKbps\":3000"))
        assertTrue(prepared.body!!.contains("live-session"))
        assertFalse(prepared.body!!.contains(LearnModeLogic.REDACTED))
    }

    @Test fun qosVerifyResponseEchoOnly() {
        val t = (QosLogic.validateCandidate(qosRecorded(
            """{"PhysAddress":"AA:BB:CC:00:00:01","RateLimitKbps":1500}"""
        )) as QosValidation.Ok).template
        assertTrue(QosLogic.verifyResponse(t, 1.5, """{"RateLimitKbps":1500}"""))
        assertFalse(QosLogic.verifyResponse(t, 1.5, """{"result":"ok"}"""))
        assertFalse(QosLogic.verifyResponse(t, 3.0, """{"RateLimitKbps":1500}"""))
    }

    @Test fun qosTemplateJsonRoundTripAndLevelsApproximate() {
        val t = (QosLogic.validateCandidate(qosRecorded(
            """{"PhysAddress":"AA:BB:CC:00:00:01","RateLimitKbps":1500}"""
        )) as QosValidation.Ok).template
        assertEquals(t, QosLogic.templateFromJson(QosLogic.templateToJson(t)))
        assertTrue(QosLogic.levels.all { it.labelAr.contains("تقريبًا") })
    }
}
