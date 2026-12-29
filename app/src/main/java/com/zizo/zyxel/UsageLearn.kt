package com.zizo.zyxel

import org.json.JSONArray
import org.json.JSONObject

/**
 * Router usage-counter discovery via Learn Mode + this phone's own
 * usage. Hard rules:
 *  - A router counter request can ONLY be a request actually recorded
 *    in Learn Mode on the user's router whose recorded RESPONSE
 *    actually contained parseable counters, explicitly approved by
 *    the user. No endpoint is invented; keyword-only matches stay
 *    locked. Only GET (read) requests are approvable — a POST could
 *    be a write, and the only permitted router write is blocking.
 *  - The only substitution at replay is the current sessionkey for a
 *    redacted session field. Any other redacted secret locks it.
 *  - Phone usage comes from Android TrafficStats (this device only,
 *    since boot). Unsupported (-1) stays "غير متاح"; nothing is
 *    estimated or generalised to other devices.
 */

data class CounterReading(val label: String, val value: Long)

data class ApprovedUsageTemplate(
    val method: String,
    val url: String,
    val body: String?,
    val contentType: String?,
    val approvedAtMillis: Long
)

sealed class UsageTemplateValidation {
    data class Ok(val template: ApprovedUsageTemplate) : UsageTemplateValidation()
    data class Locked(val reasonAr: String, val reasonEn: String) : UsageTemplateValidation()
}

object UsageLogic {

    private val statsKeyword = Regex(
        "(?i)(stat|traffic|usage|counter|octet|bandwidth|throughput|bytes|packets)"
    )
    private val counterKey = Regex(
        "(?i)(byte|octet|packet|pkt)"
    )

    /** Candidate for display: stats-looking request or counter response. */
    fun isStatsCandidate(r: RecordedRequest): Boolean =
        statsKeyword.containsMatchIn(r.url) ||
            (r.body?.let { statsKeyword.containsMatchIn(it) } == true) ||
            countersIn(r.responseSnippet).isNotEmpty()

    fun statsCandidates(requests: List<RecordedRequest>): List<RecordedRequest> =
        LearnModeLogic.snapshot(requests).filter { isStatsCandidate(it) }

    /**
     * Parses counter readings from a JSON response text (recorded
     * snippet or live replay). Only numeric fields whose key clearly
     * names bytes/octets/packets count; anything else is ignored,
     * never guessed. Labels keep the router's own field path.
     */
    fun countersIn(jsonText: String?): List<CounterReading> {
        if (jsonText.isNullOrBlank()) return emptyList()
        val trimmed = jsonText.trim()
        val out = mutableListOf<CounterReading>()
        try {
            when {
                trimmed.startsWith("{") -> collect(JSONObject(trimmed), "", out)
                trimmed.startsWith("[") -> collectArray(JSONArray(trimmed), "", out)
                else -> return emptyList()
            }
        } catch (e: Exception) {
            return emptyList()
        }
        return out.distinctBy { it.label }
    }

    private fun collect(obj: JSONObject, prefix: String, out: MutableList<CounterReading>) {
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val path = if (prefix.isEmpty()) k else "$prefix.$k"
            when (val v = obj.opt(k)) {
                is JSONObject -> collect(v, path, out)
                is JSONArray -> collectArray(v, path, out)
                is Number -> if (counterKey.containsMatchIn(k)) {
                    out.add(CounterReading(path, v.toLong()))
                }
                is String -> if (counterKey.containsMatchIn(k)) {
                    v.trim().toLongOrNull()?.let { out.add(CounterReading(path, it)) }
                }
            }
        }
    }

    private fun collectArray(arr: JSONArray, prefix: String, out: MutableList<CounterReading>) {
        for (i in 0 until arr.length()) {
            when (val v = arr.opt(i)) {
                is JSONObject -> collect(v, "$prefix[$i]", out)
                is JSONArray -> collectArray(v, "$prefix[$i]", out)
            }
        }
    }

    fun validateCandidate(r: RecordedRequest): UsageTemplateValidation {
        if (!r.method.equals("GET", true)) return UsageTemplateValidation.Locked(
            "مقفل: طلبات الاستهلاك القابلة للاعتماد هي قراءات GET فقط؛ طلب ${r.method} قد يكون كتابة، والكتابة الوحيدة المسموحة للراوتر هي الحظر.",
            "Locked: only GET reads can be approved for usage; a ${r.method} could be a write, and blocking is the only permitted router write."
        )
        if (!r.body.isNullOrEmpty()) return UsageTemplateValidation.Locked(
            "مقفل: الطلب المسجل GET بجسم، ولا يمكن إعادة تشغيله حرفيًا بأمان.",
            "Locked: the recorded request is a GET with a body and cannot be replayed literally safely."
        )
        BlockingLogic.unrecoverableSecretField(r)?.let { field ->
            return UsageTemplateValidation.Locked(
                "مقفل: الطلب المسجل يحتوي حقلًا سريًا محجوبًا ($field) لا يمكن استعادته أو تخمينه.",
                "Locked: the recorded request contains a redacted secret field ($field) that cannot be restored or guessed."
            )
        }
        if (countersIn(r.responseSnippet).isEmpty()) return UsageTemplateValidation.Locked(
            "مقفل: رد هذا الطلب المسجل لا يحتوي عدّادات بايتات/حزم قابلة للقراءة، فلا دليل أنه طلب استهلاك. افتح صفحة إحصائيات/حركة مرور حقيقية أثناء التسجيل.",
            "Locked: this recorded response contains no parseable byte/packet counters, so there is no proof it is a usage request. Open a real statistics/traffic page while recording."
        )
        return UsageTemplateValidation.Ok(
            ApprovedUsageTemplate(
                method = "GET",
                url = r.url,
                body = null,
                contentType = r.contentType,
                approvedAtMillis = System.currentTimeMillis()
            )
        )
    }

    /** Exact replay URL: recorded path/query, current authority+session. */
    fun prepareUrl(
        template: ApprovedUsageTemplate,
        sessionKey: String?,
        baseUrl: String
    ): String {
        var url = BlockingLogic.rewriteAuthority(template.url, baseUrl)
        if (url.contains(LearnModeLogic.REDACTED)) {
            val sk = sessionKey?.takeIf { it.isNotEmpty() }
                ?: throw ZyxelException(
                    "الطلب المعتمد يحتاج sessionkey ولا توجد جلسة دخول حالية. سجّل الدخول أولًا."
                )
            url = BlockingLogic.substituteSession(url, sk)
            if (url.contains(LearnModeLogic.REDACTED)) throw ZyxelException(
                "مقفل: بقي حقل سري محجوب لا يمكن استعادته."
            )
        }
        return url
    }

    fun templateToJson(t: ApprovedUsageTemplate): String = JSONObject()
        .put("method", t.method)
        .put("url", t.url)
        .put("body", t.body ?: JSONObject.NULL)
        .put("contentType", t.contentType ?: JSONObject.NULL)
        .put("approvedAtMillis", t.approvedAtMillis)
        .toString()

    fun templateFromJson(text: String): ApprovedUsageTemplate? {
        return try {
        val o = JSONObject(text)
        fun s(k: String): String? =
            if (o.isNull(k) || !o.has(k)) null else o.optString(k).ifEmpty { null }
        val method = s("method") ?: return null
        val url = s("url") ?: return null
        if (!method.equals("GET", true)) null else ApprovedUsageTemplate(
            method = "GET", url = url, body = s("body"),
            contentType = s("contentType"),
            approvedAtMillis = o.optLong("approvedAtMillis", 0L)
        )
        } catch (e: Exception) {
            null
        }
    }

    /** Human size keeping the exact byte count visible elsewhere. */
    fun formatBytes(bytes: Long): String {
        if (bytes < 0) return "غير متاح"
        val units = listOf("B", "KB", "MB", "GB", "TB")
        var v = bytes.toDouble()
        var i = 0
        while (v >= 1024 && i < units.lastIndex) { v /= 1024; i++ }
        return if (i == 0) "$bytes B"
        else String.format(java.util.Locale.US, "%.2f %s", v, units[i])
    }
}

/** This phone only, from Android TrafficStats. Null = system refused. */
data class PhoneUsage(
    val totalRxBytes: Long?,
    val totalTxBytes: Long?,
    val mobileRxBytes: Long?,
    val mobileTxBytes: Long?,
    val periodStartMillis: Long,
    val measuredAtMillis: Long
) {
    val hasAny: Boolean get() =
        totalRxBytes != null || totalTxBytes != null ||
            mobileRxBytes != null || mobileTxBytes != null
}

object PhoneUsageLogic {
    /** TrafficStats.UNSUPPORTED is -1; any negative means unavailable. */
    fun fromStats(
        totalRx: Long, totalTx: Long,
        mobileRx: Long, mobileTx: Long,
        bootAtMillis: Long, measuredAtMillis: Long
    ): PhoneUsage = PhoneUsage(
        totalRxBytes = totalRx.takeIf { it >= 0 },
        totalTxBytes = totalTx.takeIf { it >= 0 },
        mobileRxBytes = mobileRx.takeIf { it >= 0 },
        mobileTxBytes = mobileTx.takeIf { it >= 0 },
        periodStartMillis = bootAtMillis,
        measuredAtMillis = measuredAtMillis
    )
}
