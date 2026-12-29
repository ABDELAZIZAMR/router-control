package com.zizo.zyxel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExportTest {

    private fun device(name: String?, active: Boolean?) = LanDevice(
        name = name, hostName = name, deviceName = null, active = active,
        ip = "192.168.1.10", mac = "AA:BB:CC:00:00:01",
        connectionType = "WiFi 2.4GHz", signal = null, linkRate = "433",
        internetBlocked = false, vendorClassId = null, addressSource = "DHCP",
        leaseTimeRemaining = null, layer1Interface = "WLAN0",
        layer3Interface = null, wifiStatus = null, snr = null, rssi = null
    )

    private fun card() = CardPageStatus(
        line = LineInfo(
            status = "Up", pppStatus = "Connected",
            downstreamRate = "21503", upstreamRate = "1969",
            connectionDuration = null, wanIp = "203.0.113.7",
            dns = null, snrMargin = null, attenuation = null,
            crcErrors = null, fecErrors = null, dslUptime = null
        ),
        wifi = emptyList(),
        router = RouterInfo(null, null, null, null, emptyList(), null, null, null)
    )

    @Test
    fun csvHasTimestampDevicesLineAndUnavailable() {
        val csv = ExportLogic.buildCsv(
            listOf(device("TEST-Phone", true)), card(), 1700000000000L, true
        )
        assertTrue(csv.contains(ExportLogic.timestamp(1700000000000L)))
        assertTrue(csv.contains("TEST-Phone"))
        assertTrue(csv.contains("21503"))
        assertTrue(csv.contains("غير متاح")) // signal/dns/etc missing
        assertFalse(csv.lowercase().contains("password"))
        assertFalse(csv.lowercase().contains("sessionkey"))
    }

    @Test
    fun csvEscapesCommasAndQuotes() {
        val csv = ExportLogic.buildCsv(
            listOf(device("a,\"b\"", true)), null, 1700000000000L, false
        )
        assertTrue(csv.contains("\"a,\"\"b\"\"\""))
        assertTrue(csv.contains("Unavailable")) // no card at all
    }

    @Test
    fun pdfLinesMirrorDataAndUnavailable() {
        val lines = ExportLogic.buildPdfLines(
            listOf(device("TEST-Phone", true)), card(), 1700000000000L, true
        )
        val text = lines.joinToString("\n")
        assertTrue(text.contains("TEST-Phone"))
        assertTrue(text.contains("21503"))
        assertTrue(text.contains("غير متاح"))
        assertFalse(text.lowercase().contains("password"))
    }

    @Test
    fun historyEntryCountsAndRoundTrip() {
        val entry = HistoryLogic.entryFrom(
            listOf(device("A", true), device("B", false), device(null, true)),
            card(), 1700000000000L
        )
        assertEquals(3, entry.deviceCount)
        assertEquals(2, entry.connectedCount)
        assertEquals(listOf("A", "B"), entry.deviceNames)
        assertEquals("21503", entry.downstreamRate)
        val back = HistoryLogic.fromJson(HistoryLogic.toJson(listOf(entry)))
        assertEquals(listOf(entry), back)
    }

    @Test
    fun historyAppendNewestFirstAndCapped() {
        var entries = emptyList<HistoryEntry>()
        for (i in 1..60) {
            entries = HistoryLogic.append(
                entries,
                HistoryLogic.entryFrom(emptyList(), null, i.toLong())
            )
        }
        assertEquals(HistoryLogic.MAX_ENTRIES, entries.size)
        assertEquals(60L, entries.first().atMillis)
    }
}
