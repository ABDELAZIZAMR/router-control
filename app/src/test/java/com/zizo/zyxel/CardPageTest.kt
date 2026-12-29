package com.zizo.zyxel

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CardPageTest {

    private fun sample(): JSONObject = JSONObject(
        """
        {"result":"ZCFG_SUCCESS","cardpage_status":{
          "DeviceInfo":{"ModelName":"VMG3625-T50B","SoftwareVersion":"V550ABTL0b2z",
            "SerialNumber":"TESTSERIAL1","UpTime":"123456"},
          "WanLanInfo":[
            {"Status":"Down","pppConnectionStatus":"Disconnected",
             "X_ZYXEL_DefaultGatewayIface":true,"IPAddress":"10.0.0.9"},
            {"Status":"Up","pppConnectionStatus":"Connected",
             "X_ZYXEL_DefaultGatewayIface":false,"IPAddress":"203.0.113.7",
             "DNSServers":"8.8.8.8,8.8.4.4","ConnectionDuration":"3600"},
            {"Status":"Up","pppConnectionStatus":"Connecting",
             "X_ZYXEL_DefaultGatewayIface":true,"IPAddress":"10.0.0.10"}
          ],
          "DslChannelInfo":{"DownstreamCurrRate":"21503","UpstreamCurrRate":"1969",
            "DSLUpTime":""},
          "WiFiInfo":[
            {"SSID":"zizo","Enable":true,"OperatingFrequencyBand":"2.4GHz",
             "Channel":"6","X_ZYXEL_Rate":"300","ModeEnabled":"802.11n"},
            {"SSID":"zizo-5G","Enable":false,"OperatingFrequencyBand":"5GHz"}
          ],
          "Dhcp4SerPoolInfo":{"MinAddress":"192.168.1.2",
            "MaxAddress":"192.168.1.254","LeaseTime":"86400"},
          "LanInfo":[
            {"Name":"LAN1","Status":"Up"},{"Name":"LAN2","Status":"Down"},
            {"Name":"LAN3","Status":"Down"},{"Name":"LAN4","Status":"Down"}
          ]
        }}
        """.trimIndent()
    )

    @Test
    fun activeWanIsUpAndConnectedNotDefaultGateway() {
        val s = CardPageParser.parse(sample())
        assertEquals("Up", s.line.status)
        assertEquals("Connected", s.line.pppStatus)
        assertEquals("203.0.113.7", s.line.wanIp)
        assertEquals("8.8.8.8,8.8.4.4", s.line.dns)
        assertEquals("3600", s.line.connectionDuration)
        assertEquals("21503", s.line.downstreamRate)
        assertEquals("1969", s.line.upstreamRate)
    }

    @Test
    fun unavailableLineFieldsAreNull() {
        val s = CardPageParser.parse(sample())
        assertNull(s.line.snrMargin)
        assertNull(s.line.attenuation)
        assertNull(s.line.crcErrors)
        assertNull(s.line.fecErrors)
        assertNull(s.line.dslUptime) // empty in router data -> unavailable
    }

    @Test
    fun wifiAndRouterParsedWithMissingAsNull() {
        val s = CardPageParser.parse(sample())
        assertEquals(2, s.wifi.size)
        assertEquals("zizo", s.wifi[0].ssid)
        assertEquals(true, s.wifi[0].enabled)
        assertEquals("6", s.wifi[0].channel)
        assertEquals(false, s.wifi[1].enabled)
        assertNull(s.wifi[1].channel)
        assertNull(s.wifi[1].rate)
        assertEquals("VMG3625-T50B", s.router.model)
        assertEquals("V550ABTL0b2z", s.router.firmware)
        assertEquals("192.168.1.2", s.router.dhcpStart)
        assertEquals("192.168.1.254", s.router.dhcpEnd)
        assertEquals("86400", s.router.dhcpLease)
        assertEquals(4, s.router.lanPorts.size)
        assertTrue(s.router.lanPorts[3].isWanConfigured)
        assertTrue(!s.router.lanPorts[0].isWanConfigured)
    }

    @Test
    fun noActiveWanMeansLineFieldsNull() {
        val root = JSONObject(
            """{"result":"ZCFG_SUCCESS","WanLanInfo":[
              {"Status":"Down","pppConnectionStatus":"Disconnected",
               "IPAddress":"10.0.0.9"}]}"""
        )
        val s = CardPageParser.parse(root)
        assertNull(s.line.status)
        assertNull(s.line.wanIp)
        assertTrue(s.wifi.isEmpty())
        assertNull(s.router.model)
    }

    @Test
    fun rejectsNonSuccessResult() {
        try {
            CardPageParser.parse(JSONObject("""{"result":"ZCFG_FAIL"}"""))
            fail("expected ZyxelException")
        } catch (e: ZyxelException) {
            assertTrue(e.message!!.contains("ZCFG_FAIL"))
        }
    }

    @Test
    fun cacheRoundTripKeepsNulls() {
        val s = CardPageParser.parse(sample())
        val (at, back) = CardPageParser.fromJson(
            CardPageParser.toJson(s, 1700000000000L)
        )!!
        assertEquals(1700000000000L, at)
        assertEquals(s, back)
        assertNull(back.line.snrMargin)
    }

    @Test
    fun usageCountersAbsentAreNullNotInvented() {
        val st = CardPageParser.parse(sample())
        assertFalse(st.usage.hasAnyCounter)
        assertEquals(null, st.usage.wanBytesSent)
        assertEquals(null, st.usage.wanBytesReceived)
    }

    @Test
    fun usageCountersParsedOnlyWhenRouterReturnsThem() {
        val root = JSONObject(
            """{"result":"ZCFG_SUCCESS","cardpage_status":{
              "WanLanInfo":[{"Status":"Up","pppConnectionStatus":"Connected",
                "BytesSent":"12345","BytesReceived":67890,
                "PacketsSent":"100","PacketsReceived":"200"}]}}"""
        )
        val st = CardPageParser.parse(root)
        assertTrue(st.usage.hasAnyCounter)
        assertEquals("12345", st.usage.wanBytesSent)
        assertEquals("67890", st.usage.wanBytesReceived)
        // Cache round-trip keeps counters and nulls exactly.
        val back = CardPageParser.fromJson(
            CardPageParser.toJson(st, 42L)
        )!!.second
        assertEquals("12345", back.usage.wanBytesSent)
        assertEquals("200", back.usage.wanPacketsReceived)
    }
}
