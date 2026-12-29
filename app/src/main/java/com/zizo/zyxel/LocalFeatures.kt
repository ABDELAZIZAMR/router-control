package com.zizo.zyxel

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * ui5 local-only features. Everything here lives on this phone and is
 * labelled local in the UI; nothing here invents router data, sends a
 * router write, or stores a secret:
 *  - search / filter / sort over the last real lanhosts read;
 *  - local aliases + favourites (phone only, never from the router);
 *  - ready schedule / speed profiles (a speed profile still executes
 *    only through the approved recorded QoS request);
 *  - control-log CSV export (outcomes already verified/logged);
 *  - new-device detection by comparing one manual read with the
 *    previous known set (no polling);
 *  - backup/restore of local settings with secrets structurally
 *    excluded and rejected on import.
 */

// ---- search / filter / sort ------------------------------------------

enum class DeviceFilter { ALL, CONNECTED, BLOCKED, FAVOURITES, SCHEDULED, LIMITED }
enum class DeviceSort { CONNECTED_FIRST, NAME, SIGNAL }

data class DeviceMeta(val alias: String?, val favourite: Boolean)

object DeviceListLogic {

    fun displayName(d: LanDevice, meta: Map<String, DeviceMeta>): String? {
        val mac = BlockingLogic.normalizeMac(d.mac)
        val alias = mac?.let { meta[it]?.alias }
        return alias ?: d.name
    }

    fun isFavourite(d: LanDevice, meta: Map<String, DeviceMeta>): Boolean {
        val mac = BlockingLogic.normalizeMac(d.mac) ?: return false
        return meta[mac]?.favourite == true
    }

    /** Signal strength as a number for sorting/bars; null if absent. */
    fun signalValue(d: LanDevice): Int? {
        for (raw in listOf(d.signal, d.rssi)) {
            val v = raw?.trim()?.toIntOrNull()
                ?: raw?.trim()?.toDoubleOrNull()?.toInt()
            if (v != null) return v
        }
        return null
    }

    /**
     * 0..4 bars from a real dBm-like value; null when the router
     * returned no signal (UI then shows «غير متاح», never fake bars).
     */
    fun signalBars(d: LanDevice): Int? {
        val v = signalValue(d) ?: return null
        return when {
            v >= -50 -> 4
            v >= -60 -> 3
            v >= -70 -> 2
            v >= -80 -> 1
            else -> 0
        }
    }

    fun matchesQuery(
        d: LanDevice, query: String, meta: Map<String, DeviceMeta>
    ): Boolean {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return true
        val mac = BlockingLogic.normalizeMac(d.mac)
        val hay = listOfNotNull(
            d.name, d.hostName, d.deviceName, d.ip, d.mac,
            mac, d.connectionType, mac?.let { meta[it]?.alias }
        ).joinToString(" ").lowercase()
        return q.split(Regex("\\s+")).all { it in hay }
    }

    fun filterSort(
        devices: List<LanDevice>,
        query: String,
        filter: DeviceFilter,
        sort: DeviceSort,
        meta: Map<String, DeviceMeta>,
        scheduledMacs: Set<String>,
        limitedMacs: Set<String>
    ): List<LanDevice> {
        val filtered = devices.filter { d ->
            val mac = BlockingLogic.normalizeMac(d.mac)
            val pass = when (filter) {
                DeviceFilter.ALL -> true
                DeviceFilter.CONNECTED -> d.active == true
                DeviceFilter.BLOCKED -> d.internetBlocked == true
                DeviceFilter.FAVOURITES -> isFavourite(d, meta)
                DeviceFilter.SCHEDULED -> mac != null && mac in scheduledMacs
                DeviceFilter.LIMITED -> mac != null && mac in limitedMacs
            }
            pass && matchesQuery(d, query, meta)
        }
        fun nameKey(d: LanDevice) =
            (displayName(d, meta) ?: "￿").lowercase()
        return when (sort) {
            DeviceSort.CONNECTED_FIRST -> filtered.sortedWith(
                compareByDescending<LanDevice> { it.active == true }
                    .thenByDescending { isFavourite(it, meta) }
                    .thenBy { nameKey(it) }
            )
            DeviceSort.NAME -> filtered.sortedBy { nameKey(it) }
            DeviceSort.SIGNAL -> filtered.sortedWith(
                compareByDescending<LanDevice> { signalValue(it) ?: Int.MIN_VALUE }
                    .thenBy { nameKey(it) }
            )
        }
    }

    /** Alias hygiene: trimmed, capped, blank clears it. */
    fun sanitizeAlias(raw: String?): String? {
        val s = raw?.trim()?.replace(Regex("\\s+"), " ") ?: return null
        if (s.isEmpty()) return null
        return s.take(40)
    }

    fun metaToJson(meta: Map<String, DeviceMeta>): String {
        val o = JSONObject()
        for ((mac, m) in meta) {
            o.put(mac, JSONObject()
                .put("alias", m.alias ?: JSONObject.NULL)
                .put("fav", m.favourite))
        }
        return o.toString()
    }

    fun metaFromJson(text: String): Map<String, DeviceMeta> = try {
        val o = JSONObject(text)
        val out = mutableMapOf<String, DeviceMeta>()
        val keys = o.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val mac = BlockingLogic.normalizeMac(k) ?: continue
            val v = o.optJSONObject(k) ?: continue
            val alias = sanitizeAlias(
                if (v.isNull("alias")) null else v.optString("alias")
            )
            val fav = v.optBoolean("fav", false)
            if (alias != null || fav) out[mac] = DeviceMeta(alias, fav)
        }
        out
    } catch (e: Exception) { emptyMap() }
}

// ---- ready profiles ---------------------------------------------------

data class ScheduleProfile(
    val id: String, val labelAr: String, val labelEn: String,
    val startMin: Int, val endMin: Int, val daysMask: Int
)

data class SpeedProfile(
    val id: String, val labelAr: String, val labelEn: String,
    /** Index into QosLogic.levels (approximate quality, labelled). */
    val levelIndex: Int
)

object ProfileLogic {
    // Bit 0 = Sunday .. bit 6 = Saturday. Sun–Thu = 31, every day = 127.
    val scheduleProfiles = listOf(
        ScheduleProfile(
            "school-nights", "ليالي الدراسة 22:00–07:00 (الأحد–الخميس)",
            "School nights 22:00–07:00 (Sun–Thu)", 22 * 60, 7 * 60, 31
        ),
        ScheduleProfile(
            "every-night", "وقت النوم كل يوم 23:00–07:00",
            "Bedtime every day 23:00–07:00", 23 * 60, 7 * 60, 127
        ),
        ScheduleProfile(
            "focus-hours", "ساعات تركيز 09:00–17:00 (الأحد–الخميس)",
            "Focus hours 09:00–17:00 (Sun–Thu)", 9 * 60, 17 * 60, 31
        ),
        ScheduleProfile(
            "weekend-late", "ويك إند متأخر 00:30–09:00 (الجمعة–السبت)",
            "Weekend late 00:30–09:00 (Fri–Sat)", 30, 9 * 60, 96
        )
    )

    val speedProfiles = listOf(
        SpeedProfile("save-hard", "ترشيد قوي", "Strong saving", 0),
        SpeedProfile("balanced", "متوازن", "Balanced", 1),
        SpeedProfile("light-video", "فيديو خفيف", "Light video", 2),
        SpeedProfile("higher", "جودة أعلى", "Higher quality", 3)
    )

    fun scheduleRuleFor(
        profile: ScheduleProfile, mac: String, name: String?
    ): ScheduleRule? {
        val norm = BlockingLogic.normalizeMac(mac) ?: return null
        val rule = ScheduleRule(
            norm, name, profile.startMin, profile.endMin,
            profile.daysMask, true
        )
        return rule.takeIf { ScheduleLogic.isValid(it) }
    }

    fun speedLevelFor(profile: SpeedProfile): SpeedLevel? =
        QosLogic.levels.getOrNull(profile.levelIndex)
}

// ---- control log export ------------------------------------------------

object ControlLogLogic {
    private fun csvCell(s: String): String =
        if (s.contains(',') || s.contains('"') || s.contains('\n')) {
            "\"" + s.replace("\"", "\"\"") + "\""
        } else s

    /**
     * CSV of the local control log (block/unblock/schedule/quota/QoS
     * outcomes with time and explicit success/failure). Contains no
     * password, token or session value by construction.
     */
    fun buildCsv(entries: List<ControlLogEntry>, arabic: Boolean): String {
        val sb = StringBuilder()
        sb.appendLine(
            if (arabic) "سجل تحكم محلي — تطبيق Zyxel (محلي على الهاتف فقط)"
            else "Local control log — Zyxel app (on this phone only)"
        )
        sb.appendLine(
            if (arabic) "الوقت,النتيجة,التفاصيل" else "Time,Result,Details"
        )
        for (e in entries) {
            val result = if (arabic) {
                if (e.ok) "تم وتأكد" else "فشل"
            } else {
                if (e.ok) "Verified" else "Failed"
            }
            sb.appendLine(
                listOf(ExportLogic.timestamp(e.atMillis), result, e.text)
                    .joinToString(",") { csvCell(it) }
            )
        }
        return sb.toString()
    }
}

// ---- new-device detection (manual reads only, no polling) --------------

object KnownDevicesLogic {
    fun macSet(devices: List<LanDevice>): Set<String> =
        devices.mapNotNull { BlockingLogic.normalizeMac(it.mac) }.toSet()

    /**
     * Devices in [devices] whose MAC was not in [knownMacs]. An empty
     * known set means "no baseline yet" and reports nothing, so the
     * first ever read never raises a false alarm.
     */
    fun newDevices(
        knownMacs: Set<String>, devices: List<LanDevice>
    ): List<LanDevice> {
        if (knownMacs.isEmpty()) return emptyList()
        return devices.filter { d ->
            val mac = BlockingLogic.normalizeMac(d.mac)
            mac != null && mac !in knownMacs
        }
    }
}

// ---- backup / restore of local settings (no secrets) -------------------

data class LocalSettingsBackup(
    val arabic: Boolean,
    val meta: Map<String, DeviceMeta>,
    val schedules: List<ScheduleRule>,
    val quotas: List<QuotaRule>
)

object BackupLogic {
    const val VERSION = 1

    private val secretKey = Regex(
        "(?i)(password|passwd|secret|token|session|credential|api[_-]?key|private)"
    )

    fun build(
        arabic: Boolean,
        meta: Map<String, DeviceMeta>,
        schedules: List<ScheduleRule>,
        quotas: List<QuotaRule>,
        exportedAtMillis: Long
    ): String = JSONObject()
        .put("app", "zyxel-controller")
        .put("version", VERSION)
        .put("exportedAt", exportedAtMillis)
        .put("note", "Local settings only. No password, token, session or approved router request is included.")
        .put("arabic", arabic)
        .put("deviceMeta", JSONObject(DeviceListLogic.metaToJson(meta)))
        .put("schedules", JSONArray(ScheduleLogic.toJson(schedules)))
        .put("quotas", JSONArray(QuotaLogic.toJson(quotas)))
        .toString(2)

    /** True if any object key anywhere looks like a secret field. */
    fun containsSecretKey(node: Any?): Boolean = when (node) {
        is JSONObject -> {
            val keys = node.keys()
            var found = false
            while (keys.hasNext() && !found) {
                val k = keys.next()
                if (secretKey.containsMatchIn(k)) found = true
                else if (containsSecretKey(node.opt(k))) found = true
            }
            found
        }
        is JSONArray -> (0 until node.length()).any {
            containsSecretKey(node.opt(it))
        }
        else -> false
    }

    sealed class ParseResult {
        data class Ok(val backup: LocalSettingsBackup) : ParseResult()
        data class Rejected(val reasonAr: String, val reasonEn: String) : ParseResult()
    }

    fun parse(text: String): ParseResult {
        val root = try {
            JSONObject(text)
        } catch (e: Exception) {
            return ParseResult.Rejected(
                "الملف ليس نسخة احتياطية صالحة (JSON غير مقروء). لم يتغير أي إعداد.",
                "Not a valid backup file (unreadable JSON). No setting was changed."
            )
        }
        if (root.optString("app") != "zyxel-controller" ||
            root.optInt("version", -1) != VERSION
        ) {
            return ParseResult.Rejected(
                "الملف ليس نسخة احتياطية من هذا التطبيق أو إصدارها غير مدعوم. لم يتغير أي إعداد.",
                "This file is not a backup from this app, or its version is unsupported. No setting was changed."
            )
        }
        if (containsSecretKey(root)) {
            return ParseResult.Rejected(
                "مرفوض: الملف يحتوي حقولًا تبدو أسرارًا (كلمة مرور/توكن/جلسة). النسخة الاحتياطية هنا للإعدادات المحلية فقط وبلا أي سر. لم يتغير أي إعداد.",
                "Rejected: the file contains fields that look like secrets (password/token/session). This backup is local settings only, with no secret. No setting was changed."
            )
        }
        val meta = root.optJSONObject("deviceMeta")?.let {
            DeviceListLogic.metaFromJson(it.toString())
        } ?: emptyMap()
        val schedules = root.optJSONArray("schedules")?.let {
            ScheduleLogic.fromJson(it.toString())
        } ?: emptyList()
        val quotas = root.optJSONArray("quotas")?.let {
            QuotaLogic.fromJson(it.toString())
        } ?: emptyList()
        return ParseResult.Ok(
            LocalSettingsBackup(
                arabic = root.optBoolean("arabic", true),
                meta = meta, schedules = schedules, quotas = quotas
            )
        )
    }
}

// ---- local store --------------------------------------------------------

class LocalFeaturesStore(context: Context) {
    private val dir = context.filesDir

    private fun read(name: String): String? =
        File(dir, name).takeIf { it.exists() }?.let {
            try { it.readText() } catch (e: Exception) { null }
        }

    private fun write(name: String, text: String) {
        try { File(dir, name).writeText(text) } catch (e: Exception) { }
    }

    fun meta(): Map<String, DeviceMeta> =
        read("local_device_meta.json")?.let { DeviceListLogic.metaFromJson(it) }
            ?: emptyMap()

    fun saveMeta(meta: Map<String, DeviceMeta>) =
        write("local_device_meta.json", DeviceListLogic.metaToJson(meta))

    fun setAlias(mac: String, alias: String?) {
        val norm = BlockingLogic.normalizeMac(mac) ?: return
        val m = meta().toMutableMap()
        val cur = m[norm] ?: DeviceMeta(null, false)
        val next = cur.copy(alias = DeviceListLogic.sanitizeAlias(alias))
        if (next.alias == null && !next.favourite) m.remove(norm)
        else m[norm] = next
        saveMeta(m)
    }

    fun setFavourite(mac: String, favourite: Boolean) {
        val norm = BlockingLogic.normalizeMac(mac) ?: return
        val m = meta().toMutableMap()
        val cur = m[norm] ?: DeviceMeta(null, false)
        val next = cur.copy(favourite = favourite)
        if (next.alias == null && !next.favourite) m.remove(norm)
        else m[norm] = next
        saveMeta(m)
    }

    /** MACs seen in previous manual reads (baseline for new-device alert). */
    fun knownMacs(): Set<String> {
        val text = read("known_device_macs.json") ?: return emptySet()
        return try {
            val arr = JSONArray(text)
            (0 until arr.length())
                .mapNotNull { BlockingLogic.normalizeMac(arr.optString(it)) }
                .toSet()
        } catch (e: Exception) { emptySet() }
    }

    fun saveKnownMacs(macs: Set<String>) {
        write("known_device_macs.json", JSONArray(macs.sorted()).toString())
    }

    fun clearKnownMacs() {
        File(dir, "known_device_macs.json").delete()
    }
}
