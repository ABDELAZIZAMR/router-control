package com.zizo.zyxel

import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Stage 3 blocking preparation.
 *
 * Hard rule: blocking can ONLY replay a request that was actually
 * recorded in Learn Mode on the user's own router and explicitly
 * approved by the user. No endpoint, path or body shape is invented
 * here. The only substitutions allowed in the recorded template are:
 *   1. the target device MAC, replacing the single MAC that appears
 *      in the recorded request (same separator/case style);
 *   2. the current login sessionkey, replacing a redacted
 *      session field (redacted secrets are never restored/guessed);
 *   3. flipping the single clearly-named blocking boolean field
 *      (e.g. Internet_Blocking_Enable) when the opposite state is
 *      requested, and only when exactly one such field exists.
 * Any other redacted secret (password/token/key/iv/content/...) or
 * ambiguity keeps blocking locked with an explanation.
 *
 * Success is never claimed from the write response: after executing,
 * lanhosts is re-read and the target's Internet_Blocking_Enable must
 * equal the requested state, with no other device changed.
 */

data class ApprovedBlockTemplate(
    val method: String,
    val url: String,
    val body: String?,
    val contentType: String?,
    val recordedMac: String,
    val recordedBlockedState: Boolean?,
    val approvedAtMillis: Long
)

sealed class TemplateValidation {
    data class Ok(val template: ApprovedBlockTemplate) : TemplateValidation()
    data class Locked(val reasonAr: String, val reasonEn: String) : TemplateValidation()
}

data class PreparedBlockRequest(
    val method: String,
    val url: String,
    val body: String?,
    val contentType: String?
)

object BlockingLogic {

    // AA:BB:CC:DD:EE:FF or AA-BB-... (also URL-encoded %3A separators)
    private val macRegex = Regex(
        "(?i)\\b[0-9A-F]{2}(?:(?::|-|%3A|%3a)[0-9A-F]{2}){5}\\b"
    )

    fun normalizeMac(mac: String?): String? {
        if (mac.isNullOrBlank()) return null
        val hex = mac.replace(Regex("(?i)%3a"), "")
            .replace(":", "").replace("-", "").replace(".", "")
            .trim().uppercase()
        if (!hex.matches(Regex("[0-9A-F]{12}"))) return null
        return hex.chunked(2).joinToString(":")
    }

    /** Distinct normalized MACs appearing in text (URL or body). */
    fun macsIn(text: String?): List<String> {
        if (text.isNullOrEmpty()) return emptyList()
        return macRegex.findAll(text)
            .mapNotNull { normalizeMac(it.value) }
            .distinct().toList()
    }

    /**
     * Validates a recorded candidate for approval. Locked (with a
     * user-facing reason) unless the template is unambiguous and
     * replayable without inventing anything.
     */
    fun validateCandidate(r: RecordedRequest): TemplateValidation {
        if (r.method.equals("GET", true) && !r.body.isNullOrEmpty()) {
            return TemplateValidation.Locked(
                "الحظر مقفل: الطلب المسجل GET بجسم، ولا يمكن إعادة تشغيله حرفيًا بأمان.",
                "Blocking locked: the recorded request is a GET with a body and cannot be replayed literally safely."
            )
        }
        val macs = (macsIn(r.url) + macsIn(r.body)).distinct()
        if (macs.isEmpty()) return TemplateValidation.Locked(
            "الحظر مقفل: الطلب المسجل لا يحتوي MAC جهاز ظاهر، فلا يمكن استبدال الجهاز المستهدف بأمان. أعد وضع التعلّم وحظر جهازًا يدويًا مرة واحدة.",
            "Blocking locked: the recorded request contains no visible device MAC, so the target cannot be substituted safely. Repeat Learn Mode and block one device manually."
        )
        if (macs.size > 1) return TemplateValidation.Locked(
            "الحظر مقفل: الطلب المسجل يحتوي أكثر من MAC واحد، والقالب غير واضح. أعد وضع التعلّم بحظر جهاز واحد فقط.",
            "Blocking locked: the recorded request contains more than one MAC; the template is ambiguous. Repeat Learn Mode blocking exactly one device."
        )
        unrecoverableSecretField(r)?.let { field ->
            return TemplateValidation.Locked(
                "الحظر مقفل: الطلب المسجل يحتوي حقلًا سريًا محجوبًا ($field) لا يمكن استعادته أو تخمينه. لا يمكن إعادة تشغيل هذا الطلب بأمان.",
                "Blocking locked: the recorded request contains a redacted secret field ($field) that cannot be restored or guessed. This request cannot be replayed safely."
            )
        }
        val state = recordedBlockedState(r)
        if (state == null) return TemplateValidation.Locked(
            "الحظر مقفل: لا يوجد في الطلب المسجل حقل حالة حظر واضح واحد (مثل Internet_Blocking_Enable)، فلا نعرف اتجاه الطلب ولا يمكن عكسه لفك الحظر.",
            "Blocking locked: the recorded request has no single clear blocking-state field (e.g. Internet_Blocking_Enable), so its direction is unknown and it cannot be reversed to unblock."
        )
        return TemplateValidation.Ok(
            ApprovedBlockTemplate(
                method = r.method.uppercase(),
                url = r.url,
                body = r.body,
                contentType = r.contentType,
                recordedMac = macs[0],
                recordedBlockedState = state,
                approvedAtMillis = System.currentTimeMillis()
            )
        )
    }

    /**
     * Returns the name of a redacted secret field that is NOT a
     * session field (session fields are filled from the current
     * login session at execution time). Null if none.
     */
    fun unrecoverableSecretField(r: RecordedRequest): String? {
        val texts = listOfNotNull(r.url, r.body)
        for (text in texts) {
            // JSON-style "key":"[محجوب]" and form/query key=[محجوب]
            val patterns = listOf(
                Regex("\"([^\"]+)\"\\s*:\\s*\"${Regex.escape(LearnModeLogic.REDACTED)}\""),
                Regex("(?:^|[?&\\s])([A-Za-z0-9_\\-.]+)=${Regex.escape(LearnModeLogic.REDACTED)}")
            )
            for (p in patterns) {
                for (m in p.findAll(text)) {
                    val key = m.groupValues[1]
                    if (!key.contains("session", ignoreCase = true)) return key
                }
            }
            // A redacted value with no identifiable key is also unsafe,
            // unless every occurrence was a session field handled above.
            if (text.contains(LearnModeLogic.REDACTED)) {
                val withoutSession = text
                    .replace(
                        Regex("(?i)\"[^\"]*session[^\"]*\"\\s*:\\s*\"${Regex.escape(LearnModeLogic.REDACTED)}\""),
                        ""
                    )
                    .replace(
                        Regex("(?i)(?:^|[?&\\s])[A-Za-z0-9_\\-.]*session[A-Za-z0-9_\\-.]*=${Regex.escape(LearnModeLogic.REDACTED)}"),
                        ""
                    )
                if (withoutSession.contains(LearnModeLogic.REDACTED)) return "unknown"
            }
        }
        return null
    }

    /** The single blocking-boolean value in the template, or null if absent/ambiguous. */
    fun recordedBlockedState(r: RecordedRequest): Boolean? =
        blockingStateValues(r.url, r.body).distinct().singleOrNull()

    private fun blockingStateValues(url: String, body: String?): List<Boolean> {
        val out = mutableListOf<Boolean>()
        val texts = listOfNotNull(url, body)
        // JSON: "Some_Blocking_Field": true/false/1/0/"true"
        val jsonRe = Regex(
            "(?i)\"([^\"]*block[^\"]*)\"\\s*:\\s*\"?(true|false|1|0)\"?"
        )
        // form/query: Some_Blocking_Field=true
        val formRe = Regex(
            "(?i)(?:^|[?&\\s])([A-Za-z0-9_\\-.]*block[A-Za-z0-9_\\-.]*)\\s*=\\s*(true|false|1|0)\\b"
        )
        for (text in texts) {
            for (m in jsonRe.findAll(text)) out.add(parseBool(m.groupValues[2]))
            for (m in formRe.findAll(text)) out.add(parseBool(m.groupValues[2]))
        }
        return out
    }

    private fun parseBool(s: String): Boolean =
        s.equals("true", true) || s == "1"

    /**
     * Builds the exact request to send for [targetMac] -> [blocked],
     * or throws ZyxelException with the lock reason. [baseUrl] is the
     * router the user is logged in to; only scheme+authority are taken
     * from it, path/query/body stay as recorded.
     */
    fun prepare(
        template: ApprovedBlockTemplate,
        targetMac: String,
        blocked: Boolean,
        sessionKey: String?,
        baseUrl: String
    ): PreparedBlockRequest {
        val target = normalizeMac(targetMac)
            ?: throw ZyxelException("Target device has no valid MAC")
        val recordedState = template.recordedBlockedState
            ?: throw ZyxelException("Approved template has no clear blocking state")

        var url = rewriteAuthority(template.url, baseUrl)
        var body = template.body

        // 1) MAC substitution (exact recorded occurrences, incl. %3A form).
        url = substituteMac(url, template.recordedMac, target)
        body = body?.let { substituteMac(it, template.recordedMac, target) }

        // 2) Session substitution for redacted session fields only.
        val needsSession = listOfNotNull(url, body).any {
            it.contains(LearnModeLogic.REDACTED)
        }
        if (needsSession) {
            val sk = sessionKey?.takeIf { it.isNotEmpty() }
                ?: throw ZyxelException(
                    "الطلب المسجل يحتاج sessionkey ولا توجد جلسة دخول حالية. سجّل الدخول أولًا."
                )
            url = substituteSession(url, sk)
            body = body?.let { substituteSession(it, sk) }
            if (listOfNotNull(url, body).any { it.contains(LearnModeLogic.REDACTED) }) {
                throw ZyxelException(
                    "الحظر مقفل: بقي حقل سري محجوب لا يمكن استعادته."
                )
            }
        }

        // 3) Flip the single blocking boolean if opposite state requested.
        if (blocked != recordedState) {
            val flippedUrl = flipBlockingState(url)
            val flippedBody = body?.let { flipBlockingState(it) }
            val flips = (if (flippedUrl != url) 1 else 0) +
                (if (flippedBody != null && flippedBody != body) 1 else 0)
            if (flips != 1) throw ZyxelException(
                "الحظر مقفل: تعذّر عكس حقل حالة الحظر في القالب المسجل بأمان."
            )
            url = flippedUrl
            body = flippedBody
        }
        return PreparedBlockRequest(template.method, url, body, template.contentType)
    }

    internal fun rewriteAuthority(recordedUrl: String, baseUrl: String): String {
        val base = baseUrl.trimEnd('/')
        val schemeEnd = recordedUrl.indexOf("://")
        if (schemeEnd < 0) {
            // Relative recorded URL: resolve against current router base.
            return base + if (recordedUrl.startsWith("/")) recordedUrl else "/$recordedUrl"
        }
        val pathStart = recordedUrl.indexOf('/', schemeEnd + 3)
        val path = if (pathStart < 0) "/" else recordedUrl.substring(pathStart)
        return base + path
    }

    private fun substituteMac(text: String, recordedMac: String, targetMac: String): String {
        var out = text
        for (m in macRegex.findAll(text).toList()) {
            if (normalizeMac(m.value) != recordedMac) continue
            val style = m.value
            val replacement = when {
                style.contains("%3A", true) ->
                    targetMac.replace(":", "%3A")
                        .let { if (style.contains("%3a")) it.replace("%3A", "%3a") else it }
                style.contains("-") -> targetMac.replace(":", "-")
                else -> targetMac
            }.let { if (style == style.lowercase()) it.lowercase() else it }
            out = out.replace(style, replacement)
        }
        return out
    }

    internal fun substituteSession(text: String, sessionKey: String): String {
        var out = text
        out = Regex(
            "(?i)(\"([^\"]*session[^\"]*)\"\\s*:\\s*)\"${Regex.escape(LearnModeLogic.REDACTED)}\""
        ).replace(out) { m ->
            m.groupValues[1] + JSONObject.quote(sessionKey)
        }
        out = Regex(
            "(?i)((?:^|[?&\\s])[A-Za-z0-9_\\-.]*session[A-Za-z0-9_\\-.]*=)" +
                Regex.escape(LearnModeLogic.REDACTED)
        ).replace(out) { m ->
            m.groupValues[1] + URLEncoder.encode(sessionKey, "UTF-8")
        }
        return out
    }

    private fun flipBlockingState(text: String): String {
        var out = text
        out = Regex(
            "(?i)(\"([^\"]*block[^\"]*)\"\\s*:\\s*)\"?(true|false|1|0)\"?"
        ).replace(out) { m ->
            val v = m.groupValues[3]
            val flipped = when {
                v.equals("true", true) -> "false"
                v.equals("false", true) -> "true"
                v == "1" -> "0"
                else -> "1"
            }
            // Preserve quoting if the recorded value was quoted.
            val quoted = m.value.substringAfter(':').trim().startsWith("\"")
            m.groupValues[1] + if (quoted) "\"$flipped\"" else flipped
        }
        if (out != text) return out
        return Regex(
            "(?i)((?:^|[?&\\s])[A-Za-z0-9_\\-.]*block[A-Za-z0-9_\\-.]*)\\s*=\\s*(true|false|1|0)\\b"
        ).replace(text) { m ->
            val v = m.groupValues[2]
            val flipped = when {
                v.equals("true", true) -> "false"
                v.equals("false", true) -> "true"
                v == "1" -> "0"
                else -> "1"
            }
            m.groupValues[1] + "=" + flipped
        }
    }

    // ---- safety ---------------------------------------------------------

    enum class SelfCheck { SELF, NOT_SELF, UNKNOWN }

    /**
     * Is [device] the device this app runs on? Matched by own MAC or
     * own IP when known. UNKNOWN when neither own identifier is known
     * or the device lacks both fields — caller must then demand an
     * extra explicit confirmation explaining the risk.
     */
    fun selfCheck(
        device: LanDevice,
        ownMacs: Collection<String>,
        ownIps: Collection<String>
    ): SelfCheck {
        val devMac = normalizeMac(device.mac)
        val ownMacNorm = ownMacs.mapNotNull { normalizeMac(it) }
        if (devMac != null && devMac in ownMacNorm) return SelfCheck.SELF
        if (!device.ip.isNullOrBlank() && device.ip.trim() in ownIps.map { it.trim() }) {
            return SelfCheck.SELF
        }
        val canTell = (devMac != null && ownMacNorm.isNotEmpty()) ||
            (!device.ip.isNullOrBlank() && ownIps.isNotEmpty())
        return if (canTell) SelfCheck.NOT_SELF else SelfCheck.UNKNOWN
    }

    // ---- verification ---------------------------------------------------

    sealed class Verification {
        object Verified : Verification()
        data class Failed(val reasonAr: String, val reasonEn: String) : Verification()
    }

    /**
     * After executing, [after] is a fresh lanhosts read. Success only
     * if the target's Internet_Blocking_Enable equals [blocked] and no
     * other device's known blocking state changed vs [before].
     */
    fun verify(
        before: List<LanDevice>,
        after: List<LanDevice>,
        targetMac: String,
        blocked: Boolean
    ): Verification {
        val target = normalizeMac(targetMac)
            ?: return Verification.Failed(
                "فشل: الجهاز المستهدف بلا MAC صالح.",
                "Failed: target device has no valid MAC."
            )
        val afterTarget = after.firstOrNull { normalizeMac(it.mac) == target }
            ?: return Verification.Failed(
                "فشل: الجهاز المستهدف لم يظهر في إعادة القراءة من الراوتر.",
                "Failed: target device did not appear in the re-read from the router."
            )
        if (afterTarget.internetBlocked != blocked) {
            return Verification.Failed(
                "فشل: حالة الحظر في الراوتر لم تتغير كما طُلبت (المعروض الآن: " +
                    when (afterTarget.internetBlocked) {
                        true -> "محجوب"
                        false -> "غير محجوب"
                        null -> "غير متاح"
                    } + "). لم يتم تأكيد أي نجاح.",
                "Failed: blocking state on the router did not change as requested. No success is claimed."
            )
        }
        val beforeByMac = before.mapNotNull { d ->
            normalizeMac(d.mac)?.let { it to d.internetBlocked }
        }.toMap()
        for (d in after) {
            val mac = normalizeMac(d.mac) ?: continue
            if (mac == target) continue
            val was = beforeByMac[mac] ?: continue
            if (d.internetBlocked != null && was != d.internetBlocked) {
                return Verification.Failed(
                    "فشل: تغيرت حالة حظر جهاز آخر أيضًا (${d.name ?: mac}). راجع الأجهزة قبل أي خطوة تالية.",
                    "Failed: another device's blocking state also changed (${d.name ?: mac}). Review devices before any next step."
                )
            }
        }
        return Verification.Verified
    }

    // ---- persistence ----------------------------------------------------

    fun templateToJson(t: ApprovedBlockTemplate): String = JSONObject()
        .put("method", t.method)
        .put("url", t.url)
        .put("body", t.body ?: JSONObject.NULL)
        .put("contentType", t.contentType ?: JSONObject.NULL)
        .put("recordedMac", t.recordedMac)
        .put("recordedBlockedState", t.recordedBlockedState ?: JSONObject.NULL)
        .put("approvedAtMillis", t.approvedAtMillis)
        .toString()

    fun templateFromJson(text: String): ApprovedBlockTemplate? {
        return try {
        val o = JSONObject(text)
        fun s(k: String): String? =
            if (o.isNull(k) || !o.has(k)) null else o.optString(k).ifEmpty { null }
        ApprovedBlockTemplate(
            method = s("method") ?: return null,
            url = s("url") ?: return null,
            body = s("body"),
            contentType = s("contentType"),
            recordedMac = s("recordedMac") ?: return null,
            recordedBlockedState =
                if (o.isNull("recordedBlockedState")) null
                else o.optBoolean("recordedBlockedState"),
            approvedAtMillis = o.optLong("approvedAtMillis", 0L)
        )
        } catch (e: Exception) {
            null
        }
    }

    /** Decodes a form value; used by tests/helpers. */
    fun formDecode(s: String): String = try {
        URLDecoder.decode(s, "UTF-8")
    } catch (e: Exception) {
        s
    }
}
