package com.zizo.zyxel

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Learn Mode (stage 2): records requests the router's own web page makes
 * while the user manually blocks a device once, so stage 3 can use the
 * real, observed endpoint instead of an invented one.
 *
 * Hard rules enforced here:
 *  - Secrets are redacted before anything is stored or shown: password /
 *    token / session / key / iv / content / auth fields in URLs, JSON
 *    bodies and form bodies are replaced with "[محجوب]".
 *  - Headers (cookies, Authorization) are never recorded at all.
 *  - This code never sends anything to the router; it only observes.
 */
data class RecordedRequest(
    val timestampMillis: Long,
    val method: String,
    val url: String,
    val body: String?,
    val contentType: String?,
    val source: String,
    /** Redacted, truncated response text when the page hook saw it. */
    val responseSnippet: String? = null
)

object LearnModeLogic {

    const val REDACTED = "[محجوب]"

    private val secretKeyPattern = Regex(
        "(?i)(pass|passwd|password|pwd|token|secret|session|auth|credential|" +
            "cookie|api[_-]?key|private|salt|iv|content|key)"
    )

    fun isSecretKey(key: String): Boolean = secretKeyPattern.containsMatchIn(key)

    /** Creates a recording entry with URL and body already redacted. */
    fun record(
        timestampMillis: Long,
        method: String,
        url: String,
        body: String?,
        contentType: String?,
        source: String,
        response: String? = null
    ): RecordedRequest = RecordedRequest(
        timestampMillis = timestampMillis,
        method = method.uppercase().ifBlank { "GET" },
        url = sanitizeUrl(url),
        body = body?.let { sanitizeBody(it, contentType) },
        contentType = contentType,
        source = source,
        responseSnippet = response?.let {
            sanitizeBody(it.take(MAX_RESPONSE_CHARS), null)
        }
    )

    const val MAX_RESPONSE_CHARS = 8000

    fun sanitizeUrl(url: String): String {
        val qIndex = url.indexOf('?')
        if (qIndex < 0) return url
        val base = url.substring(0, qIndex)
        val query = url.substring(qIndex + 1).substringBefore('#')
        if (query.isEmpty()) return base
        val parts = query.split('&').map { pair ->
            val eq = pair.indexOf('=')
            if (eq < 0) {
                pair
            } else {
                val k = pair.substring(0, eq)
                if (isSecretKey(decode(k))) "$k=$REDACTED" else pair
            }
        }
        return base + "?" + parts.joinToString("&")
    }

    fun sanitizeBody(body: String, contentType: String?): String {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return body
        // JSON body: redact recursively by key name.
        if (trimmed.startsWith("{")) {
            try {
                return redactJson(JSONObject(trimmed)).toString()
            } catch (e: Exception) {
                // fall through to generic handling
            }
        }
        if (trimmed.startsWith("[")) {
            try {
                return redactJsonArray(JSONArray(trimmed)).toString()
            } catch (e: Exception) {
                // fall through
            }
        }
        // Form-encoded body: k=v&k2=v2
        if (trimmed.contains('=') &&
            (contentType?.contains("form", ignoreCase = true) == true ||
                trimmed.matches(Regex("[^\\s{}]+=[^\\s]*(&[^\\s{}]+=[^\\s]*)*")))
        ) {
            return trimmed.split('&').joinToString("&") { pair ->
                val eq = pair.indexOf('=')
                if (eq < 0) pair
                else {
                    val k = pair.substring(0, eq)
                    if (isSecretKey(decode(k))) "$k=$REDACTED" else pair
                }
            }
        }
        // Unknown shape: redact obvious key=value / "key":"value" secrets.
        var out = body
        out = Regex(
            "(?i)\"([^\"]*(?:pass|token|secret|session|auth|key|iv|content)[^\"]*)\"" +
                "\\s*:\\s*\"[^\"]*\""
        ).replace(out) { m -> "\"${m.groupValues[1]}\":\"$REDACTED\"" }
        return out
    }

    private fun redactJson(obj: JSONObject): JSONObject {
        val out = JSONObject()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.opt(k)
            out.put(
                k, when {
                    isSecretKey(k) -> REDACTED
                    v is JSONObject -> redactJson(v)
                    v is JSONArray -> redactJsonArray(v)
                    else -> v ?: JSONObject.NULL
                }
            )
        }
        return out
    }

    private fun redactJsonArray(arr: JSONArray): JSONArray {
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            when (val v = arr.opt(i)) {
                is JSONObject -> out.put(redactJson(v))
                is JSONArray -> out.put(redactJsonArray(v))
                else -> out.put(v ?: JSONObject.NULL)
            }
        }
        return out
    }

    private fun decode(s: String): String = try {
        URLDecoder.decode(s, "UTF-8")
    } catch (e: Exception) {
        s
    }

    /**
     * Requests that could be the blocking write: non-GET requests, plus
     * GETs whose URL/body mention blocking. Read-only DAL/status GETs are
     * not candidates. This is analysis only; stage 3 decides with the user.
     */
    /**
     * Thread-safe snapshot. Recording entries arrive on WebView/JS
     * threads while the UI renders on the main thread; iterating the
     * live list caused ConcurrentModificationException on the real
     * router. Every read goes through a copy taken under the same
     * lock addDeduped writes under.
     */
    fun snapshot(requests: List<RecordedRequest>): List<RecordedRequest> =
        synchronized(requests) { requests.toList() }

    fun candidates(requests: List<RecordedRequest>): List<RecordedRequest> =
        snapshot(requests).filter { r ->
            r.method != "GET" ||
                r.url.contains("block", ignoreCase = true) ||
                (r.body?.contains("block", ignoreCase = true) == true)
        }

    fun summary(requests: List<RecordedRequest>): String {
        val snap = snapshot(requests)
        return "total=${snap.size} candidates=${candidates(snap).size}"
    }

    /**
     * Adds [entry] unless an identical method+URL was recorded within
     * [windowMillis] (WebView intercept and JS hooks can both see the
     * same fetch/XHR). The copy with a body wins.
     */
    fun addDeduped(
        list: MutableList<RecordedRequest>,
        entry: RecordedRequest,
        windowMillis: Long = 3000
    ): Boolean = synchronized(list) {
        val idx = list.indexOfLast { existing ->
            existing.method == entry.method &&
                existing.url == entry.url &&
                kotlin.math.abs(existing.timestampMillis - entry.timestampMillis) <= windowMillis
        }
        if (idx < 0) {
            list.add(entry)
            true
        } else {
            val existing = list[idx]
            var merged = existing
            if (existing.body.isNullOrEmpty() && !entry.body.isNullOrEmpty()) {
                merged = merged.copy(body = entry.body)
            }
            if (existing.responseSnippet.isNullOrEmpty() &&
                !entry.responseSnippet.isNullOrEmpty()) {
                merged = merged.copy(responseSnippet = entry.responseSnippet)
            }
            list[idx] = merged
            false
        }
    }

    fun toJson(requests: List<RecordedRequest>): String {
        val arr = JSONArray()
        for (r in snapshot(requests)) {
            arr.put(
                JSONObject()
                    .put("timestampMillis", r.timestampMillis)
                    .put("method", r.method)
                    .put("url", r.url)
                    .put("body", r.body ?: JSONObject.NULL)
                    .put("contentType", r.contentType ?: JSONObject.NULL)
                    .put("source", r.source)
                    .put("responseSnippet", r.responseSnippet ?: JSONObject.NULL)
            )
        }
        return JSONObject()
            .put("savedAt", System.currentTimeMillis())
            .put("requests", arr)
            .toString()
    }

    fun fromJson(text: String): List<RecordedRequest> {
        val root = JSONObject(text)
        val arr = root.optJSONArray("requests") ?: return emptyList()
        val out = mutableListOf<RecordedRequest>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            fun s(k: String): String? =
                if (o.isNull(k) || !o.has(k)) null else o.optString(k).ifEmpty { null }
            out.add(
                RecordedRequest(
                    timestampMillis = o.optLong("timestampMillis", 0L),
                    method = s("method") ?: "GET",
                    url = s("url") ?: "",
                    body = s("body"),
                    contentType = s("contentType"),
                    source = s("source") ?: "",
                    responseSnippet = s("responseSnippet")
                )
            )
        }
        return out
    }

    /** Encodes a form value; used only for display helpers/tests. */
    fun formEncode(s: String): String = URLEncoder.encode(s, "UTF-8")
}

/**
 * ui8: the router allows ONE admin session. The app's own login held
 * it, so the Learn Mode WebView login was rejected with "This
 * username is already in use" (real-phone finding). No logout
 * endpoint is documented in SPEC, so releasing is LOCAL ONLY: the
 * app drops its sessionkey/AES key/cookies and stops reading; the
 * router-side session may still need to expire on its own. This
 * object only classifies page text / states; it sends nothing.
 */
object LearnSessionLogic {
    enum class State { APP_SESSION, RELEASED_FOR_LEARN, ALREADY_IN_USE, RETURNED }

    fun isAlreadyInUse(pageText: String?): Boolean {
        if (pageText.isNullOrEmpty()) return false
        val t = pageText.lowercase()
        return t.contains("already in use") ||
            t.contains("already logged in") ||
            t.contains("another user is logged")
    }

    /** After a local release the app must not read until it returns. */
    fun appMayRead(state: State): Boolean =
        state == State.APP_SESSION || state == State.RETURNED

    fun nextOnPageText(state: State, pageText: String?): State =
        if (state == State.RELEASED_FOR_LEARN && isAlreadyInUse(pageText))
            State.ALREADY_IN_USE else state
}
