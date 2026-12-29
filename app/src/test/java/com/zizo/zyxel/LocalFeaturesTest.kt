package com.zizo.zyxel

import org.junit.Assert.*
import org.junit.Test

class LocalFeaturesTest {

    private fun dev(
        name: String?, mac: String?, active: Boolean? = true,
        blocked: Boolean? = false, ip: String? = null,
        signal: String? = null, rssi: String? = null,
        conn: String? = null
    ) = LanDevice(
        name = name, hostName = name, deviceName = null, active = active,
        ip = ip, mac = mac, connectionType = conn, signal = signal,
        linkRate = null, internetBlocked = blocked, vendorClassId = null,
        addressSource = null, leaseTimeRemaining = null,
        layer1Interface = null, layer3Interface = null, wifiStatus = null,
        snr = null, rssi = rssi
    )

    private val phone = dev(
        "Phone", "AA:BB:CC:00:00:01", ip = "192.168.1.10",
        signal = "-52", conn = "WiFi 2.4GHz"
    )
    private val tv = dev(
        "TV", "AA:BB:CC:00:00:04", active = false, signal = "-70"
    )
    private val laptop = dev(
        "Laptop", "AA:BB:CC:00:00:02", blocked = true, conn = "Ethernet"
    )
    private val devices = listOf(tv, laptop, phone)

    @Test fun searchMatchesNameAliasIpMacAndConnection() {
        val meta = mapOf(
            "AA:BB:CC:00:00:01" to DeviceMeta("موبايل زيزو", true)
        )
        assertTrue(DeviceListLogic.matchesQuery(phone, "موبايل", meta))
        assertTrue(DeviceListLogic.matchesQuery(phone, "192.168.1.10", meta))
        assertTrue(DeviceListLogic.matchesQuery(phone, "aa:bb:cc", meta))
        assertTrue(DeviceListLogic.matchesQuery(laptop, "ethernet", meta))
        assertFalse(DeviceListLogic.matchesQuery(tv, "phone", meta))
        assertTrue(DeviceListLogic.matchesQuery(tv, "  ", meta))
    }

    @Test fun filterConnectedBlockedFavouritesScheduledLimited() {
        val meta = mapOf(
            "AA:BB:CC:00:00:01" to DeviceMeta(null, true)
        )
        fun f(filter: DeviceFilter) = DeviceListLogic.filterSort(
            devices, "", filter, DeviceSort.NAME, meta,
            setOf("AA:BB:CC:00:00:04"), setOf("AA:BB:CC:00:00:02")
        ).map { it.name }
        assertEquals(listOf("Laptop", "Phone", "TV"), f(DeviceFilter.ALL))
        assertEquals(listOf("Laptop", "Phone"), f(DeviceFilter.CONNECTED))
        assertEquals(listOf("Laptop"), f(DeviceFilter.BLOCKED))
        assertEquals(listOf("Phone"), f(DeviceFilter.FAVOURITES))
        assertEquals(listOf("TV"), f(DeviceFilter.SCHEDULED))
        assertEquals(listOf("Laptop"), f(DeviceFilter.LIMITED))
    }

    @Test fun sortConnectedFirstNameAndSignalMissingLast() {
        val meta = emptyMap<String, DeviceMeta>()
        val byConn = DeviceListLogic.filterSort(
            devices, "", DeviceFilter.ALL, DeviceSort.CONNECTED_FIRST,
            meta, emptySet(), emptySet()
        ).map { it.name }
        assertEquals(listOf("Laptop", "Phone", "TV"), byConn)
        val bySignal = DeviceListLogic.filterSort(
            devices, "", DeviceFilter.ALL, DeviceSort.SIGNAL,
            meta, emptySet(), emptySet()
        ).map { it.name }
        // -52 first, -70 next, missing signal (Laptop) last: no fake 0.
        assertEquals(listOf("Phone", "TV", "Laptop"), bySignal)
        val byName = DeviceListLogic.filterSort(
            devices, "", DeviceFilter.ALL, DeviceSort.NAME,
            meta, emptySet(), emptySet()
        ).map { it.name }
        assertEquals(listOf("Laptop", "Phone", "TV"), byName)
    }

    @Test fun signalBarsOnlyFromRealValue() {
        assertEquals(3, DeviceListLogic.signalBars(phone))
        assertEquals(2, DeviceListLogic.signalBars(tv))
        assertNull(DeviceListLogic.signalBars(laptop))
        assertEquals(
            3, DeviceListLogic.signalBars(dev("x", null, rssi = "-57"))
        )
    }

    @Test fun aliasSanitizeAndMetaRoundTrip() {
        assertEquals("موبايل زيزو", DeviceListLogic.sanitizeAlias("  موبايل   زيزو "))
        assertNull(DeviceListLogic.sanitizeAlias("   "))
        assertNull(DeviceListLogic.sanitizeAlias(null))
        assertEquals(40, DeviceListLogic.sanitizeAlias("x".repeat(60))!!.length)
        val meta = mapOf(
            "AA:BB:CC:00:00:01" to DeviceMeta("موبايل", true),
            "AA:BB:CC:00:00:02" to DeviceMeta(null, true)
        )
        assertEquals(meta, DeviceListLogic.metaFromJson(
            DeviceListLogic.metaToJson(meta)
        ))
        // Invalid MAC entries are dropped, never stored.
        assertTrue(DeviceListLogic.metaFromJson(
            """{"nope":{"alias":"x","fav":true}}"""
        ).isEmpty())
    }

    @Test fun displayNamePrefersLocalAlias() {
        val meta = mapOf(
            "AA:BB:CC:00:00:01" to DeviceMeta("موبايل زيزو", false)
        )
        assertEquals("موبايل زيزو", DeviceListLogic.displayName(phone, meta))
        assertEquals("TV", DeviceListLogic.displayName(tv, meta))
    }

    @Test fun scheduleProfilesAreValidRules() {
        for (p in ProfileLogic.scheduleProfiles) {
            val rule = ProfileLogic.scheduleRuleFor(
                p, "AA:BB:CC:00:00:01", "Phone"
            )
            assertNotNull(p.id, rule)
            assertTrue(ScheduleLogic.isValid(rule!!))
        }
        assertNull(ProfileLogic.scheduleRuleFor(
            ProfileLogic.scheduleProfiles[0], "bad", null
        ))
    }

    @Test fun speedProfilesMapToApproximateLevelsOnly() {
        assertEquals(
            QosLogic.levels.size, ProfileLogic.speedProfiles.size
        )
        for (p in ProfileLogic.speedProfiles) {
            assertNotNull(ProfileLogic.speedLevelFor(p))
        }
        assertEquals(
            0.5, ProfileLogic.speedLevelFor(
                ProfileLogic.speedProfiles[0]
            )!!.mbps, 0.0
        )
    }

    @Test fun controlLogCsvHasResultAndNoSecrets() {
        val csv = ControlLogLogic.buildCsv(
            listOf(
                ControlLogEntry(1_700_000_000_000L, "حظر Phone وتأكد", true),
                ControlLogEntry(1_700_000_060_000L, "فشل جدولة TV, لا رد", false)
            ), arabic = true
        )
        assertTrue(csv.contains("تم وتأكد"))
        assertTrue(csv.contains("فشل"))
        assertTrue(csv.contains("\"فشل جدولة TV, لا رد\""))
        assertFalse(csv.lowercase().contains("password"))
        assertFalse(csv.lowercase().contains("sessionkey"))
    }

    @Test fun newDeviceDetectionNeedsBaseline() {
        // First read: no baseline, no false alarm.
        assertTrue(KnownDevicesLogic.newDevices(emptySet(), devices).isEmpty())
        val known = KnownDevicesLogic.macSet(listOf(phone, tv))
        val fresh = KnownDevicesLogic.newDevices(known, devices)
        assertEquals(listOf("Laptop"), fresh.map { it.name })
        // Device without MAC is never reported as new (cannot identify).
        assertTrue(KnownDevicesLogic.newDevices(
            known, listOf(dev("Ghost", null))
        ).isEmpty())
    }

    @Test fun backupRoundTripLocalSettingsOnly() {
        val meta = mapOf(
            "AA:BB:CC:00:00:01" to DeviceMeta("موبايل", true)
        )
        val schedules = listOf(
            ScheduleRule("AA:BB:CC:00:00:01", "Phone", 1320, 420, 31, true)
        )
        val quotas = listOf(
            QuotaRule("AA:BB:CC:00:00:01", "Phone", 10_737_418_240L, true, 100L, 5L)
        )
        val text = BackupLogic.build(true, meta, schedules, quotas, 123L)
        assertFalse(text.lowercase().contains("password\""))
        val parsed = BackupLogic.parse(text)
        assertTrue(parsed is BackupLogic.ParseResult.Ok)
        val b = (parsed as BackupLogic.ParseResult.Ok).backup
        assertTrue(b.arabic)
        assertEquals(meta, b.meta)
        assertEquals(schedules, b.schedules)
        assertEquals(quotas, b.quotas)
    }

    @Test fun backupRejectsSecretsAndForeignFiles() {
        val withSecret = """{"app":"zyxel-controller","version":1,
            "arabic":true,"password":"x"}"""
        assertTrue(
            BackupLogic.parse(withSecret) is BackupLogic.ParseResult.Rejected
        )
        val nested = """{"app":"zyxel-controller","version":1,
            "deviceMeta":{"AA:BB:CC:00:00:01":{"alias":"x","sessionkey":"y"}}}"""
        assertTrue(
            BackupLogic.parse(nested) is BackupLogic.ParseResult.Rejected
        )
        assertTrue(
            BackupLogic.parse("""{"app":"other","version":1}""")
                is BackupLogic.ParseResult.Rejected
        )
        assertTrue(
            BackupLogic.parse("not json") is BackupLogic.ParseResult.Rejected
        )
    }

    @Test fun backupDropsInvalidRulesInsteadOfGuessing() {
        val text = """{"app":"zyxel-controller","version":1,"arabic":false,
            "schedules":[{"mac":"bad","start":1,"end":2,"days":1,"enabled":true}],
            "quotas":[{"mac":"AA:BB:CC:00:00:01","limit":0,"enabled":true}]}"""
        val parsed = BackupLogic.parse(text)
        assertTrue(parsed is BackupLogic.ParseResult.Ok)
        val b = (parsed as BackupLogic.ParseResult.Ok).backup
        assertFalse(b.arabic)
        assertTrue(b.schedules.isEmpty())
        assertTrue(b.quotas.isEmpty())
    }
}
