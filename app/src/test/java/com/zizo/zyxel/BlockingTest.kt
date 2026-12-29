package com.zizo.zyxel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Stage 3 blocking-safety tests. Fixtures only, never shipped data. */
class BlockingTest {

    private fun recorded(
        body: String?,
        url: String = "http://192.168.1.1/mock-block",
        method: String = "POST"
    ) = LearnModeLogic.record(1L, method, url, body, "application/json", "js")

    private fun okTemplate(body: String?): ApprovedBlockTemplate {
        val v = BlockingLogic.validateCandidate(recorded(body))
        assertTrue("expected Ok, got $v", v is TemplateValidation.Ok)
        return (v as TemplateValidation.Ok).template
    }

    private fun device(
        mac: String?, ip: String? = null, blocked: Boolean? = null,
        name: String? = "dev"
    ) = LanDevice(
        name = name, hostName = name, deviceName = null, active = true,
        ip = ip, mac = mac, connectionType = null, signal = null,
        linkRate = null, internetBlocked = blocked, vendorClassId = null,
        addressSource = null, leaseTimeRemaining = null,
        layer1Interface = null, layer3Interface = null, wifiStatus = null,
        snr = null, rssi = null
    )

    @Test
    fun lockedWithoutMacInTemplate() {
        val v = BlockingLogic.validateCandidate(
            recorded("""{"Internet_Blocking_Enable":true}""")
        )
        assertTrue(v is TemplateValidation.Locked)
    }

    @Test
    fun lockedWithMultipleMacs() {
        val v = BlockingLogic.validateCandidate(
            recorded(
                """{"PhysAddress":"AA:BB:CC:00:00:01","other":"AA:BB:CC:00:00:02","Internet_Blocking_Enable":true}"""
            )
        )
        assertTrue(v is TemplateValidation.Locked)
    }

    @Test
    fun lockedWithUnrecoverableSecret() {
        // content/key/iv redacted: cannot be restored or guessed.
        val v = BlockingLogic.validateCandidate(
            recorded(
                """{"PhysAddress":"AA:BB:CC:00:00:01","Internet_Blocking_Enable":true,"content":"cipher","key":"k","iv":"i"}"""
            )
        )
        assertTrue(v is TemplateValidation.Locked)
        assertTrue(
            (v as TemplateValidation.Locked).reasonAr.contains("محجوب")
        )
    }

    @Test
    fun lockedWithoutBlockingStateField() {
        val v = BlockingLogic.validateCandidate(
            recorded("""{"PhysAddress":"AA:BB:CC:00:00:01","enable":true}""")
        )
        assertTrue(v is TemplateValidation.Locked)
    }

    @Test
    fun macSubstitutionAndSessionFromCurrentLogin() {
        val template = okTemplate(
            """{"PhysAddress":"AA:BB:CC:00:00:01","Internet_Blocking_Enable":true,"sessionkey":"old-secret"}"""
        )
        // Recorded body was redacted at record time.
        assertFalse(template.body!!.contains("old-secret"))
        val prepared = BlockingLogic.prepare(
            template, "aa:bb:cc:00:00:02", blocked = true,
            sessionKey = "current-session", baseUrl = "http://10.0.2.2:18080"
        )
        assertEquals("http://10.0.2.2:18080/mock-block", prepared.url)
        assertTrue(prepared.body!!.contains("AA:BB:CC:00:00:02"))
        assertFalse(prepared.body!!.contains("AA:BB:CC:00:00:01"))
        assertTrue(prepared.body!!.contains("current-session"))
        assertFalse(prepared.body!!.contains(LearnModeLogic.REDACTED))
        assertTrue(prepared.body!!.contains("\"Internet_Blocking_Enable\":true"))
    }

    @Test
    fun unblockFlipsSingleBlockingBoolean() {
        val template = okTemplate(
            """{"PhysAddress":"AA:BB:CC:00:00:01","Internet_Blocking_Enable":true}"""
        )
        val prepared = BlockingLogic.prepare(
            template, "AA:BB:CC:00:00:01", blocked = false,
            sessionKey = null, baseUrl = "http://192.168.1.1"
        )
        assertTrue(prepared.body!!.contains("\"Internet_Blocking_Enable\":false"))
    }

    @Test
    fun prepareFailsWithoutSessionWhenTemplateNeedsIt() {
        val template = okTemplate(
            """{"PhysAddress":"AA:BB:CC:00:00:01","Internet_Blocking_Enable":true,"sessionkey":"x"}"""
        )
        try {
            BlockingLogic.prepare(
                template, "AA:BB:CC:00:00:02", blocked = true,
                sessionKey = null, baseUrl = "http://192.168.1.1"
            )
            fail("expected ZyxelException")
        } catch (e: ZyxelException) {
            assertTrue(e.message!!.contains("sessionkey"))
        }
    }

    @Test
    fun selfBlockDetectedByMacAndIp() {
        val d = device("AA:BB:CC:00:00:01", ip = "192.168.1.10")
        assertEquals(
            BlockingLogic.SelfCheck.SELF,
            BlockingLogic.selfCheck(d, listOf("aa-bb-cc-00-00-01"), emptyList())
        )
        assertEquals(
            BlockingLogic.SelfCheck.SELF,
            BlockingLogic.selfCheck(d, emptyList(), listOf("192.168.1.10"))
        )
        assertEquals(
            BlockingLogic.SelfCheck.NOT_SELF,
            BlockingLogic.selfCheck(
                d, listOf("AA:BB:CC:00:00:99"), listOf("192.168.1.99")
            )
        )
        assertEquals(
            BlockingLogic.SelfCheck.UNKNOWN,
            BlockingLogic.selfCheck(d, emptyList(), emptyList())
        )
    }

    @Test
    fun verifySucceedsOnlyWhenTargetChanged() {
        val before = listOf(
            device("AA:BB:CC:00:00:01", blocked = false),
            device("AA:BB:CC:00:00:02", blocked = false)
        )
        val after = listOf(
            device("AA:BB:CC:00:00:01", blocked = true),
            device("AA:BB:CC:00:00:02", blocked = false)
        )
        assertTrue(
            BlockingLogic.verify(before, after, "AA:BB:CC:00:00:01", true)
                is BlockingLogic.Verification.Verified
        )
    }

    @Test
    fun verifyFailsWhenStateUnchanged() {
        val before = listOf(device("AA:BB:CC:00:00:01", blocked = false))
        val after = listOf(device("AA:BB:CC:00:00:01", blocked = false))
        val v = BlockingLogic.verify(before, after, "AA:BB:CC:00:00:01", true)
        assertTrue(v is BlockingLogic.Verification.Failed)
        assertTrue(
            (v as BlockingLogic.Verification.Failed).reasonAr.startsWith("فشل")
        )
    }

    @Test
    fun verifyFailsWhenAnotherDeviceChanged() {
        val before = listOf(
            device("AA:BB:CC:00:00:01", blocked = false),
            device("AA:BB:CC:00:00:02", blocked = false)
        )
        val after = listOf(
            device("AA:BB:CC:00:00:01", blocked = true),
            device("AA:BB:CC:00:00:02", blocked = true)
        )
        assertTrue(
            BlockingLogic.verify(before, after, "AA:BB:CC:00:00:01", true)
                is BlockingLogic.Verification.Failed
        )
    }

    @Test
    fun templateJsonRoundTripKeepsRedaction() {
        val template = okTemplate(
            """{"PhysAddress":"AA:BB:CC:00:00:01","Internet_Blocking_Enable":true,"sessionkey":"topsecret"}"""
        )
        val json = BlockingLogic.templateToJson(template)
        assertFalse(json.contains("topsecret"))
        val back = BlockingLogic.templateFromJson(json)
        assertEquals(template.recordedMac, back!!.recordedMac)
        assertEquals(true, back.recordedBlockedState)
    }
}
