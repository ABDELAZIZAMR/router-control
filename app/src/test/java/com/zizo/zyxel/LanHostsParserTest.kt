package com.zizo.zyxel

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Parser tests. The JSON below is test fixture data only; it never
 * appears in the app UI (the app shows router data or «غير متاح»).
 */
class LanHostsParserTest {

    private val sample = JSONObject(
        """
        {
          "result": "ZCFG_SUCCESS",
          "lanhosts": [
            {
              "PhysAddress": "AA:BB:CC:00:00:02",
              "IPAddress": "192.168.1.20",
              "HostName": "offline-box",
              "Active": false,
              "X_ZYXEL_ConnectionType": "WiFi"
            },
            {
              "PhysAddress": "AA:BB:CC:00:00:01",
              "IPAddress": "192.168.1.10",
              "HostName": "phone",
              "Active": true,
              "X_ZYXEL_ConnectionType": "WiFi",
              "X_ZYXEL_SignalStrength": "-55",
              "X_ZYXEL_PhyRate": "866",
              "Internet_Blocking_Enable": false,
              "DeviceName": "phone-device",
              "VendorClassID": "android-dhcp",
              "AddressSource": "DHCP",
              "LeaseTimeRemaining": "3600",
              "Layer1Interface": "WLAN",
              "Layer3Interface": "br0",
              "X_ZYXEL_WiFiStatus": "Connected",
              "X_ZYXEL_SNR": "40",
              "X_ZYXEL_RSSI": "-60"
            },
            {
              "PhysAddress": "AA:BB:CC:00:00:03",
              "DeviceName": "tv",
              "Active": "true"
            }
          ]
        }
        """.trimIndent()
    )

    @Test
    fun connectedDevicesFirst() {
        val devices = LanHostsParser.parse(sample)
        assertEquals(3, devices.size)
        assertEquals("phone", devices[0].name)
        assertEquals("tv", devices[1].name)
        assertEquals("offline-box", devices[2].name)
        assertTrue(devices[0].active == true)
    }

    @Test
    fun missingFieldsAreNullNotInvented() {
        val devices = LanHostsParser.parse(sample)
        val tv = devices.first { it.name == "tv" }
        assertNull(tv.ip)
        assertNull(tv.connectionType)
        assertNull(tv.signal)
        assertNull(tv.linkRate)
        assertNull(tv.internetBlocked)
        val offline = devices.first { it.name == "offline-box" }
        assertNull(offline.signal)
        assertNull(offline.linkRate)
    }

    @Test
    fun presentFieldsParsed() {
        val phone = LanHostsParser.parse(sample).first { it.name == "phone" }
        assertEquals("192.168.1.10", phone.ip)
        assertEquals("AA:BB:CC:00:00:01", phone.mac)
        assertEquals("-55", phone.signal)
        assertEquals("866", phone.linkRate)
        assertEquals(false, phone.internetBlocked)
    }

    @Test
    fun fullStage2FieldsParsed() {
        val phone = LanHostsParser.parse(sample).first { it.name == "phone" }
        assertEquals("phone", phone.hostName)
        assertEquals("phone-device", phone.deviceName)
        assertEquals("android-dhcp", phone.vendorClassId)
        assertEquals("DHCP", phone.addressSource)
        assertEquals("3600", phone.leaseTimeRemaining)
        assertEquals("WLAN", phone.layer1Interface)
        assertEquals("br0", phone.layer3Interface)
        assertEquals("Connected", phone.wifiStatus)
        assertEquals("40", phone.snr)
        assertEquals("-60", phone.rssi)
    }

    @Test
    fun missingStage2FieldsAreNull() {
        val tv = LanHostsParser.parse(sample).first { it.name == "tv" }
        assertNull(tv.hostName)
        assertEquals("tv", tv.deviceName)
        assertNull(tv.vendorClassId)
        assertNull(tv.addressSource)
        assertNull(tv.leaseTimeRemaining)
        assertNull(tv.layer1Interface)
        assertNull(tv.layer3Interface)
        assertNull(tv.wifiStatus)
        assertNull(tv.snr)
        assertNull(tv.rssi)
    }

    @Test
    fun nonSuccessResultThrows() {
        try {
            LanHostsParser.parse(JSONObject("""{"result":"ZCFG_FAIL","lanhosts":[]}"""))
            fail("expected ZyxelException")
        } catch (e: ZyxelException) {
            assertTrue(e.message!!.contains("ZCFG_FAIL"))
        }
    }

    @Test
    fun nestedStructureFound() {
        val nested = JSONObject(
            """{"result":"ZCFG_SUCCESS","data":{"hosts":[
              {"PhysAddress":"AA:BB:CC:00:00:09","HostName":"nested","Active":true}
            ]}}"""
        )
        val devices = LanHostsParser.parse(nested)
        assertEquals(1, devices.size)
        assertEquals("nested", devices[0].name)
    }

    @Test
    fun findStringRecursive() {
        val json = JSONObject("""{"a":{"sessionkey":"abc123"}}""")
        assertEquals("abc123", LanHostsParser.findString(json, "sessionkey"))
    }
}
