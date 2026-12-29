package com.zizo.zyxel

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Calendar
import kotlin.concurrent.thread

/**
 * ui4 controls: per-device schedule, per-device GB quota, and QoS
 * speed limit for video-quality rationing. Honesty rules:
 *  - Schedule/quota blocking replays ONLY the approved Learn Mode
 *    blocking request and is verified by re-reading lanhosts.
 *  - Quota needs real per-device counters from an approved recorded
 *    counter request; without them it stays disabled "غير متاح".
 *    Nothing is estimated. This phone's own Android usage can feed
 *    a phone-only quota, labelled as such, and never blocks itself.
 *  - The app cannot force video quality inside other apps. The only
 *    real path is a router QoS/rate-limit request actually recorded
 *    in Learn Mode and approved; speed levels map to APPROXIMATE
 *    video quality, labelled approximate, never guaranteed.
 *  - Schedule execution is local (AlarmManager): the phone must be
 *    on and on the home network at the scheduled time. Failures are
 *    logged explicitly as فشل.
 */

// ---- schedule -------------------------------------------------------

data class ScheduleRule(
    val mac: String,
    val name: String?,
    /** Minutes from midnight when blocking starts. */
    val blockStartMin: Int,
    /** Minutes from midnight when blocking ends (unblock). */
    val blockEndMin: Int,
    /** Bit 0 = Sunday .. bit 6 = Saturday (days blocking starts). */
    val daysMask: Int,
    val enabled: Boolean
)

object ScheduleLogic {
    fun parseTime(text: String): Int? {
        val m = Regex("^(\\d{1,2}):(\\d{2})$").matchEntire(text.trim()) ?: return null
        val h = m.groupValues[1].toInt(); val min = m.groupValues[2].toInt()
        if (h !in 0..23 || min !in 0..59) return null
        return h * 60 + min
    }

    fun formatTime(minOfDay: Int): String =
        String.format(java.util.Locale.US, "%02d:%02d", minOfDay / 60, minOfDay % 60)

    fun isValid(rule: ScheduleRule): Boolean =
        BlockingLogic.normalizeMac(rule.mac) != null &&
            rule.blockStartMin in 0..1439 && rule.blockEndMin in 0..1439 &&
            rule.blockStartMin != rule.blockEndMin && rule.daysMask in 1..127

    /**
     * Desired blocked state at [cal]. Overnight windows (end <= start)
     * belong to the day blocking started.
     */
    fun desiredBlockedAt(rule: ScheduleRule, cal: Calendar): Boolean {
        if (!rule.enabled || !isValid(rule)) return false
        val minute = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val dayBit = 1 shl (cal.get(Calendar.DAY_OF_WEEK) - 1)
        val prevBit = 1 shl ((cal.get(Calendar.DAY_OF_WEEK) + 5) % 7)
        return if (rule.blockEndMin > rule.blockStartMin) {
            (rule.daysMask and dayBit) != 0 &&
                minute >= rule.blockStartMin && minute < rule.blockEndMin
        } else {
            ((rule.daysMask and dayBit) != 0 && minute >= rule.blockStartMin) ||
                ((rule.daysMask and prevBit) != 0 && minute < rule.blockEndMin)
        }
    }

    /** Next transition strictly after [fromMillis], or null. */
    fun nextTransition(rule: ScheduleRule, fromMillis: Long): Pair<Long, Boolean>? {
        if (!rule.enabled || !isValid(rule)) return null
        val cal = Calendar.getInstance().apply { timeInMillis = fromMillis }
        val current = desiredBlockedAt(rule, cal)
        // Scan minute boundaries up to 8 days ahead.
        val probe = Calendar.getInstance().apply {
            timeInMillis = fromMillis
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            add(Calendar.MINUTE, 1)
        }
        repeat(8 * 24 * 60) {
            val state = desiredBlockedAt(rule, probe)
            if (state != current) return probe.timeInMillis to state
            probe.add(Calendar.MINUTE, 1)
        }
        return null
    }

    fun toJson(rules: List<ScheduleRule>): String {
        val arr = JSONArray()
        for (r in rules) arr.put(JSONObject()
            .put("mac", r.mac).put("name", r.name ?: JSONObject.NULL)
            .put("start", r.blockStartMin).put("end", r.blockEndMin)
            .put("days", r.daysMask).put("enabled", r.enabled))
        return arr.toString()
    }

    fun fromJson(text: String): List<ScheduleRule> = try {
        val arr = JSONArray(text)
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            ScheduleRule(
                mac = o.optString("mac"),
                name = if (o.isNull("name")) null else o.optString("name").ifEmpty { null },
                blockStartMin = o.optInt("start", -1),
                blockEndMin = o.optInt("end", -1),
                daysMask = o.optInt("days", 0),
                enabled = o.optBoolean("enabled", false)
            ).takeIf { isValid(it) }
        }
    } catch (e: Exception) { emptyList() }
}

// ---- quota ----------------------------------------------------------

data class QuotaRule(
    val mac: String,
    val name: String?,
    val limitBytes: Long,
    val enabled: Boolean,
    /** Counter value when the quota was set/last reset (real read). */
    val baselineBytes: Long?,
    val baselineAtMillis: Long
)

sealed class QuotaState {
    object Unavailable : QuotaState()
    data class Within(val usedBytes: Long, val remainingBytes: Long) : QuotaState()
    data class Exceeded(val usedBytes: Long) : QuotaState()
}

object QuotaLogic {
    fun gbToBytes(gb: Double): Long? =
        if (gb <= 0 || gb.isNaN() || gb.isInfinite()) null
        else (gb * 1024.0 * 1024.0 * 1024.0).toLong().takeIf { it > 0 }

    /**
     * Used = current real counter − baseline real counter. Counter
     * going backwards (router reboot/reset) is Unavailable, never a
     * guessed negative or zero.
     */
    fun evaluate(rule: QuotaRule, currentBytes: Long?): QuotaState {
        val base = rule.baselineBytes ?: return QuotaState.Unavailable
        val cur = currentBytes ?: return QuotaState.Unavailable
        if (cur < base) return QuotaState.Unavailable
        val used = cur - base
        return if (used >= rule.limitBytes) QuotaState.Exceeded(used)
        else QuotaState.Within(used, rule.limitBytes - used)
    }

    /**
     * Per-device byte counters from a JSON response: objects that
     * contain a MAC and byte-counter fields. Returns mac -> rx+tx
     * (or the single byte field present). Objects without a MAC or
     * without byte fields contribute nothing — never guessed.
     */
    fun perDeviceCountersIn(jsonText: String?): Map<String, Long> {
        if (jsonText.isNullOrBlank()) return emptyMap()
        val out = mutableMapOf<String, Long>()
        try {
            val t = jsonText.trim()
            when {
                t.startsWith("{") -> collect(JSONObject(t), out)
                t.startsWith("[") -> collectArray(JSONArray(t), out)
            }
        } catch (e: Exception) {
            return emptyMap()
        }
        return out
    }

    private val macKey = Regex("(?i)(mac|physaddress|physical)")
    private val byteKey = Regex("(?i)(byte|octet)")

    private fun collect(obj: JSONObject, out: MutableMap<String, Long>) {
        var mac: String? = null
        var bytes = 0L
        var hasBytes = false
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            when (val v = obj.opt(k)) {
                is JSONObject -> collect(v, out)
                is JSONArray -> collectArray(v, out)
                is String -> {
                    if (macKey.containsMatchIn(k)) {
                        BlockingLogic.normalizeMac(v)?.let { mac = it }
                    } else if (byteKey.containsMatchIn(k)) {
                        v.trim().toLongOrNull()?.let { bytes += it; hasBytes = true }
                    }
                }
                is Number -> if (byteKey.containsMatchIn(k)) {
                    bytes += v.toLong(); hasBytes = true
                }
            }
        }
        val m = mac
        if (m != null && hasBytes) out[m] = (out[m] ?: 0L) + bytes
    }

    private fun collectArray(arr: JSONArray, out: MutableMap<String, Long>) {
        for (i in 0 until arr.length()) {
            when (val v = arr.opt(i)) {
                is JSONObject -> collect(v, out)
                is JSONArray -> collectArray(v, out)
            }
        }
    }

    fun toJson(rules: List<QuotaRule>): String {
        val arr = JSONArray()
        for (r in rules) arr.put(JSONObject()
            .put("mac", r.mac).put("name", r.name ?: JSONObject.NULL)
            .put("limit", r.limitBytes).put("enabled", r.enabled)
            .put("baseline", r.baselineBytes ?: JSONObject.NULL)
            .put("baselineAt", r.baselineAtMillis))
        return arr.toString()
    }

    fun fromJson(text: String): List<QuotaRule> = try {
        val arr = JSONArray(text)
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val mac = BlockingLogic.normalizeMac(o.optString("mac"))
                ?: return@mapNotNull null
            val limit = o.optLong("limit", 0L)
            if (limit <= 0) return@mapNotNull null
            QuotaRule(
                mac = mac,
                name = if (o.isNull("name")) null else o.optString("name").ifEmpty { null },
                limitBytes = limit,
                enabled = o.optBoolean("enabled", false),
                baselineBytes = if (o.isNull("baseline")) null else o.optLong("baseline"),
                baselineAtMillis = o.optLong("baselineAt", 0L)
            )
        }
    } catch (e: Exception) { emptyList() }
}

// ---- QoS / speed limit ----------------------------------------------

data class ApprovedQosTemplate(
    val method: String,
    val url: String,
    val body: String?,
    val contentType: String?,
    val recordedMac: String,
    /** Recorded rate field name and its unit multiplier to Mbps. */
    val rateField: String,
    val recordedRateRaw: Long,
    val approvedAtMillis: Long
)

sealed class QosValidation {
    data class Ok(val template: ApprovedQosTemplate) : QosValidation()
    data class Locked(val reasonAr: String, val reasonEn: String) : QosValidation()
}

data class SpeedLevel(val mbps: Double, val labelAr: String, val labelEn: String)

object QosLogic {
    /** Approximate only — labelled as such wherever shown. */
    val levels = listOf(
        SpeedLevel(0.5, "0.5 Mbps — فيديو تقريبًا 144p–240p", "0.5 Mbps — video approx. 144p–240p"),
        SpeedLevel(1.5, "1.5 Mbps — فيديو تقريبًا 360p", "1.5 Mbps — video approx. 360p"),
        SpeedLevel(3.0, "3 Mbps — فيديو تقريبًا 480p", "3 Mbps — video approx. 480p"),
        SpeedLevel(5.0, "5 Mbps — فيديو تقريبًا 720p", "5 Mbps — video approx. 720p")
    )

    private val qosKeyword = Regex(
        "(?i)(qos|bandwidth|rate.?limit|speed.?limit|throttl|parental|traffic.?control|shaping)"
    )
    private val rateFieldRe = Regex(
        "(?i)\"?([A-Za-z0-9_\\-.]*(?:rate|bandwidth|speed|limit)[A-Za-z0-9_\\-.]*)\"?\\s*[:=]\\s*\"?(\\d+)\"?"
    )

    fun isQosCandidate(r: RecordedRequest): Boolean =
        qosKeyword.containsMatchIn(r.url) ||
            (r.body?.let { qosKeyword.containsMatchIn(it) } == true) ||
            rateFields(r).isNotEmpty()

    fun qosCandidates(requests: List<RecordedRequest>): List<RecordedRequest> =
        LearnModeLogic.snapshot(requests).filter { isQosCandidate(it) }

    /** (fieldName, rawValue) pairs that clearly name a rate/limit. */
    fun rateFields(r: RecordedRequest): List<Pair<String, Long>> {
        val out = mutableListOf<Pair<String, Long>>()
        for (text in listOfNotNull(r.url, r.body)) {
            for (m in rateFieldRe.findAll(text)) {
                val field = m.groupValues[1]
                // Blocking booleans and session fields are not rates.
                if (field.contains("block", true) ||
                    field.contains("session", true)) continue
                m.groupValues[2].toLongOrNull()?.let { out.add(field to it) }
            }
        }
        return out.distinct()
    }

    /** Multiplier: raw recorded value = Mbps × this. */
    fun unitMultiplier(field: String): Double = when {
        field.contains("kbps", true) || field.contains("kbit", true) -> 1000.0
        field.contains("bps", true) -> 1_000_000.0
        field.contains("mbps", true) || field.contains("mbit", true) -> 1.0
        // Unknown unit: assume the recorded magnitude tells us at
        // approval time only if it matches a known scale; handled
        // by caller comparing recorded raw to levels. Default kbps
        // is the common router unit, but we refuse ambiguity below.
        else -> 0.0
    }

    fun validateCandidate(r: RecordedRequest): QosValidation {
        val macs = (BlockingLogic.macsIn(r.url) + BlockingLogic.macsIn(r.body)).distinct()
        if (macs.size != 1) return QosValidation.Locked(
            "مقفل: طلب تحديد السرعة المسجل لازم يحتوي MAC جهاز واحد ظاهر بالضبط (وجد ${macs.size}). أعد وضع التعلّم وحدّد سرعة جهاز واحد يدويًا من صفحة QoS/تحديد سرعة.",
            "Locked: the recorded speed-limit request must contain exactly one visible device MAC (found ${macs.size}). Repeat Learn Mode and set one device's speed manually on a QoS/rate-limit page."
        )
        BlockingLogic.unrecoverableSecretField(r)?.let { field ->
            return QosValidation.Locked(
                "مقفل: الطلب المسجل يحتوي حقلًا سريًا محجوبًا ($field) لا يمكن استعادته أو تخمينه.",
                "Locked: the recorded request contains a redacted secret field ($field) that cannot be restored or guessed."
            )
        }
        val rates = rateFields(r)
        if (rates.size != 1) return QosValidation.Locked(
            "مقفل: لا يوجد حقل سرعة/حد واحد واضح في الطلب المسجل (وجد ${rates.size}). لا نخمّن أي حقل هو السرعة.",
            "Locked: no single clear rate/limit field in the recorded request (found ${rates.size}). We do not guess which field is the speed."
        )
        val (field, raw) = rates[0]
        if (unitMultiplier(field) == 0.0) return QosValidation.Locked(
            "مقفل: وحدة حقل السرعة ($field) غير واضحة من اسمه (kbps/mbps/bps)، فلا نحوّل القيم بالتخمين.",
            "Locked: the rate field unit ($field) is not clear from its name (kbps/mbps/bps), so values are not converted by guessing."
        )
        if (raw <= 0) return QosValidation.Locked(
            "مقفل: قيمة السرعة المسجلة صفر أو غير صالحة.",
            "Locked: the recorded rate value is zero or invalid."
        )
        return QosValidation.Ok(ApprovedQosTemplate(
            method = r.method.uppercase(), url = r.url, body = r.body,
            contentType = r.contentType, recordedMac = macs[0],
            rateField = field, recordedRateRaw = raw,
            approvedAtMillis = System.currentTimeMillis()
        ))
    }

    /**
     * Builds the exact recorded request with target MAC, current
     * session, and the rate field set to [mbps] in the recorded unit.
     */
    fun prepare(
        template: ApprovedQosTemplate,
        targetMac: String,
        mbps: Double,
        sessionKey: String?,
        baseUrl: String
    ): PreparedBlockRequest {
        val target = BlockingLogic.normalizeMac(targetMac)
            ?: throw ZyxelException("Target device has no valid MAC")
        val mult = unitMultiplier(template.rateField)
        if (mult == 0.0) throw ZyxelException("Rate unit unknown")
        val raw = Math.round(mbps * mult)
        var url = BlockingLogic.rewriteAuthority(template.url, baseUrl)
        var body = template.body
        // MAC substitution via the blocking template machinery.
        val asBlock = ApprovedBlockTemplate(
            template.method, url, body, template.contentType,
            template.recordedMac, true, template.approvedAtMillis
        )
        val macDone = BlockingLogic.prepare(asBlock, target, true, sessionKey, baseUrl)
        url = macDone.url; body = macDone.body
        var replaced = 0
        fun replaceRate(text: String): String =
            rateFieldRe.replace(text) { m ->
                if (m.groupValues[1] == template.rateField) {
                    replaced++
                    m.value.replace(m.groupValues[2], raw.toString())
                } else m.value
            }
        url = replaceRate(url)
        body = body?.let { replaceRate(it) }
        if (replaced != 1) throw ZyxelException(
            "مقفل: تعذّر استبدال حقل السرعة في القالب المسجل بأمان."
        )
        return PreparedBlockRequest(template.method, url, body, template.contentType)
    }

    /**
     * Verification from the replay response: it must echo the rate
     * field at the requested raw value. Anything else is failure —
     * success is never claimed from a bare HTTP 200.
     */
    fun verifyResponse(
        template: ApprovedQosTemplate,
        mbps: Double,
        responseText: String
    ): Boolean {
        val expected = Math.round(mbps * unitMultiplier(template.rateField))
        val probe = RecordedRequest(
            0L, template.method, "", responseText, null, "verify", null
        )
        return rateFields(probe).any {
            it.first == template.rateField && it.second == expected
        }
    }

    fun templateToJson(t: ApprovedQosTemplate): String = JSONObject()
        .put("method", t.method).put("url", t.url)
        .put("body", t.body ?: JSONObject.NULL)
        .put("contentType", t.contentType ?: JSONObject.NULL)
        .put("recordedMac", t.recordedMac).put("rateField", t.rateField)
        .put("recordedRateRaw", t.recordedRateRaw)
        .put("approvedAtMillis", t.approvedAtMillis).toString()

    fun templateFromJson(text: String): ApprovedQosTemplate? {
        return try {
            val o = JSONObject(text)
            fun s(k: String): String? =
                if (o.isNull(k) || !o.has(k)) null else o.optString(k).ifEmpty { null }
            ApprovedQosTemplate(
                method = s("method") ?: return null,
                url = s("url") ?: return null,
                body = s("body"), contentType = s("contentType"),
                recordedMac = s("recordedMac") ?: return null,
                rateField = s("rateField") ?: return null,
                recordedRateRaw = o.optLong("recordedRateRaw", 0L),
                approvedAtMillis = o.optLong("approvedAtMillis", 0L)
            )
        } catch (e: Exception) { null }
    }
}

// ---- local store + execution log ------------------------------------

data class ControlLogEntry(val atMillis: Long, val text: String, val ok: Boolean)

class ControlsStore(context: Context) {
    private val dir = context.filesDir

    private fun read(name: String): String? =
        File(dir, name).takeIf { it.exists() }?.let {
            try { it.readText() } catch (e: Exception) { null }
        }

    private fun write(name: String, text: String) {
        try { File(dir, name).writeText(text) } catch (e: Exception) { /* local only */ }
    }

    fun schedules(): List<ScheduleRule> =
        read("schedules.json")?.let { ScheduleLogic.fromJson(it) } ?: emptyList()

    fun saveSchedules(rules: List<ScheduleRule>) =
        write("schedules.json", ScheduleLogic.toJson(rules))

    fun quotas(): List<QuotaRule> =
        read("quotas.json")?.let { QuotaLogic.fromJson(it) } ?: emptyList()

    fun saveQuotas(rules: List<QuotaRule>) =
        write("quotas.json", QuotaLogic.toJson(rules))

    fun qosTemplate(): ApprovedQosTemplate? =
        read("approved_qos_template.json")?.let { QosLogic.templateFromJson(it) }

    fun saveQosTemplate(t: ApprovedQosTemplate) =
        write("approved_qos_template.json", QosLogic.templateToJson(t))

    fun clearQosTemplate() {
        File(dir, "approved_qos_template.json").delete()
    }

    /** Last real per-device counter read (mac -> bytes) with time. */
    fun saveDeviceCounters(counters: Map<String, Long>, atMillis: Long) {
        val o = JSONObject().put("at", atMillis)
        val m = JSONObject()
        for ((k, v) in counters) m.put(k, v)
        o.put("counters", m)
        write("device_counters.json", o.toString())
    }

    fun deviceCounters(): Pair<Long, Map<String, Long>>? {
        val text = read("device_counters.json") ?: return null
        return try {
            val o = JSONObject(text)
            val m = o.optJSONObject("counters") ?: return null
            val out = mutableMapOf<String, Long>()
            val keys = m.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                out[k] = m.optLong(k)
            }
            o.optLong("at", 0L) to out
        } catch (e: Exception) { null }
    }

    fun log(): List<ControlLogEntry> {
        val text = read("controls_log.json") ?: return emptyList()
        return try {
            val arr = JSONArray(text)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                ControlLogEntry(
                    o.optLong("at", 0L), o.optString("text"),
                    o.optBoolean("ok", false)
                )
            }
        } catch (e: Exception) { emptyList() }
    }

    fun addLog(text: String, ok: Boolean) {
        val entries = (listOf(
            ControlLogEntry(System.currentTimeMillis(), text, ok)
        ) + log()).take(50)
        val arr = JSONArray()
        for (e in entries) arr.put(JSONObject()
            .put("at", e.atMillis).put("text", e.text).put("ok", e.ok))
        write("controls_log.json", arr.toString())
    }
}

// ---- scheduled execution --------------------------------------------

object ScheduleAlarms {
    private const val REQUEST = 4401

    fun reschedule(context: Context) {
        val store = ControlsStore(context)
        val next = store.schedules()
            .mapNotNull { ScheduleLogic.nextTransition(it, System.currentTimeMillis()) }
            .minByOrNull { it.first }
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = pendingIntent(context)
        am.cancel(pi)
        if (next != null) {
            // Inexact while-idle alarm: no exact-alarm permission, no
            // polling. May fire a few minutes late under Doze — the
            // UI says so honestly.
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.first, pi)
        }
    }

    private fun pendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, ScheduleReceiver::class.java)
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= 23) flags = flags or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(context, REQUEST, intent, flags)
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        ScheduleAlarms.reschedule(context)
    }
}

/**
 * Fires at schedule transitions: logs in with saved credentials,
 * applies each due schedule's desired state via the approved
 * blocking template, verifies by re-reading lanhosts, logs the
 * outcome (فشل explicitly on any failure), then re-arms the alarm.
 * Never blocks the phone running the app.
 */
class ScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val pending = goAsync()
        thread {
            try {
                runDue(context.applicationContext)
            } catch (e: Exception) {
                ControlsStore(context).addLog(
                    "فشل تنفيذ الجدولة: ${e.message ?: e.javaClass.simpleName}", false
                )
            } finally {
                ScheduleAlarms.reschedule(context)
                pending.finish()
            }
        }
    }

    private fun runDue(context: Context) {
        val store = ControlsStore(context)
        val rules = store.schedules().filter { it.enabled }
        if (rules.isEmpty()) return
        val creds = CredentialStore(context).load()
        if (creds == null) {
            store.addLog(
                "فشل تنفيذ الجدولة: لا بيانات دخول محفوظة، فلا يمكن الاتصال بالراوتر.", false
            )
            return
        }
        val template = BlockTemplateStore(context).load()
        if (template == null) {
            store.addLog(
                "فشل تنفيذ الجدولة: الحظر غير مفعّل (لا طلب معتمد من وضع التعلّم).", false
            )
            return
        }
        val client = ZyxelClient(creds.host)
        client.login(creds.username, creds.password)
        val now = Calendar.getInstance()
        var devices = client.readLanHosts()
        for (rule in rules) {
            val desired = ScheduleLogic.desiredBlockedAt(rule, now)
            val dev = devices.firstOrNull {
                BlockingLogic.normalizeMac(it.mac) ==
                    BlockingLogic.normalizeMac(rule.mac)
            }
            val label = rule.name ?: rule.mac
            if (dev == null) {
                store.addLog("فشل جدولة $label: الجهاز غير ظاهر في قراءة الراوتر.", false)
                continue
            }
            if (dev.internetBlocked == desired) continue
            // Never block this phone: match by own IPs.
            val ownIps = try {
                java.net.NetworkInterface.getNetworkInterfaces().toList()
                    .flatMap { it.inetAddresses.toList() }
                    .filter { !it.isLoopbackAddress }
                    .mapNotNull { it.hostAddress?.substringBefore('%') }
            } catch (e: Exception) { emptyList() }
            if (desired && dev.ip != null && dev.ip in ownIps) {
                store.addLog(
                    "فشل جدولة $label: ممنوع حظر الهاتف الذي يعمل عليه التطبيق.", false
                )
                continue
            }
            try {
                client.executeApprovedBlock(template, rule.mac, desired)
                val fresh = client.readLanHosts()
                when (val v = BlockingLogic.verify(devices, fresh, rule.mac, desired)) {
                    is BlockingLogic.Verification.Verified -> store.addLog(
                        "جدولة: $label صار " +
                            (if (desired) "محجوبًا" else "غير محجوب") +
                            " وتأكد من الراوتر.", true
                    )
                    is BlockingLogic.Verification.Failed ->
                        store.addLog("فشل جدولة $label: ${v.reasonAr}", false)
                }
                devices = fresh
            } catch (e: Exception) {
                store.addLog(
                    "فشل جدولة $label: ${e.message ?: e.javaClass.simpleName}", false
                )
            }
        }
    }
}
