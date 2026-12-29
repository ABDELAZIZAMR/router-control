package com.zizo.zyxel

import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Client for the Zyxel VMG3625-T50B web API (stage 1: login + reads only).
 *
 * Protocol (per spec):
 *  1. GET  /getRSAPublickKey            -> RSAPublicKey PEM
 *  2. POST /UserLogin {content,key,iv}  -> encrypted response with sessionkey
 *  3. GET  /cgi-bin/DAL?oid=...&sessionkey=...
 *
 * Fixes applied: IV is exactly 16 bytes; sessionkey is sent with every
 * DAL read. Cookies are preserved. No credential, key or sessionkey is
 * ever logged. No writes to the router happen in this stage.
 *
 * All methods block; call from a background thread.
 */
class ZyxelClient(hostInput: String) {

    private val base: String = normalizeBase(hostInput)
    private val cookies = linkedMapOf<String, String>()

    private var aesKey: ByteArray? = null
    private var sessionKey: String? = null

    val isLoggedIn: Boolean get() = sessionKey != null

    /** Router base URL as entered by the user (for Learn Mode WebView). */
    val baseUrl: String get() = base

    fun login(username: String, password: String) {
        // 1) Router RSA public key.
        val keyResp = httpGet("$base/getRSAPublickKey")
        val pem = extractPublicKeyPem(keyResp)
            ?: throw ZyxelException("RSAPublicKey not found in router response")
        val publicKey = try {
            Crypto.parseRsaPublicKey(pem)
        } catch (e: Exception) {
            throw ZyxelException(
                "Could not parse router public key: " +
                    "${e.javaClass.simpleName}: ${e.message ?: ""}".trim(), e
            )
        }

        // 2) Fresh AES-256 key + exactly-16-byte IV.
        val key = Crypto.newAesKey()
        val iv = Crypto.newIv()

        // 3) Login payload, AES/CBC/PKCS5 encrypted.
        val loginJson = JSONObject()
            .put("Input_Account", username)
            .put("Input_Passwd", Crypto.b64(password.toByteArray(Charsets.UTF_8)))
            .put("RememberPassword", 0)
            .put("SHA512_password", false)
            .toString()
        val content = Crypto.b64(
            Crypto.aesCbcEncrypt(key, iv, loginJson.toByteArray(Charsets.UTF_8))
        )
        // AES key in base64 form, RSA/PKCS1 encrypted (known Zyxel protocol).
        val encryptedKey = Crypto.b64(
            Crypto.rsaEncrypt(publicKey, Crypto.b64(key).toByteArray(Charsets.UTF_8))
        )
        val body = JSONObject()
            .put("content", content)
            .put("key", encryptedKey)
            .put("iv", Crypto.b64(iv))
            .toString()

        val respText = httpPostJson("$base/UserLogin", body)
        val respJson = parseJson(respText, "login")
        val plain = decryptIfNeeded(respJson, key)
        val result = LanHostsParser.findString(plain, "result")
        if (result != null && result != "ZCFG_SUCCESS") {
            throw ZyxelException("Login result: $result")
        }
        val sk = LanHostsParser.findString(plain, "sessionkey")
            ?: throw ZyxelException("sessionkey not found in login response")
        aesKey = key
        sessionKey = sk
    }

    /** Reads lanhosts and returns devices, connected first. */
    fun readLanHosts(): List<LanDevice> {
        val sk = sessionKey ?: throw ZyxelException("Not logged in")
        val key = aesKey ?: throw ZyxelException("Not logged in")
        val url = "$base/cgi-bin/DAL?oid=lanhosts&sessionkey=" +
            URLEncoder.encode(sk, "UTF-8")
        val respText = httpGet(url)
        val respJson = parseJson(respText, "lanhosts")
        val plain = decryptIfNeeded(respJson, key)
        return LanHostsParser.parse(plain)
    }

    /** Reads cardpage_status (line / Wi-Fi / router info). */
    fun readCardPageStatus(): CardPageStatus {
        val sk = sessionKey ?: throw ZyxelException("Not logged in")
        val key = aesKey ?: throw ZyxelException("Not logged in")
        val url = "$base/cgi-bin/DAL?oid=cardpage_status&sessionkey=" +
            URLEncoder.encode(sk, "UTF-8")
        val respText = httpGet(url)
        val respJson = parseJson(respText, "cardpage_status")
        val plain = decryptIfNeeded(respJson, key)
        return CardPageParser.parse(plain)
    }

    /**
     * Stage 3: executes ONLY the user-approved Learn Mode template
     * (see BlockingLogic). No endpoint is invented here; the recorded
     * method/path/body are replayed with target-MAC, current-session
     * and blocking-state substitutions only. Caller MUST re-read
     * lanhosts and verify before claiming success.
     */
    fun executeApprovedBlock(
        template: ApprovedBlockTemplate,
        targetMac: String,
        blocked: Boolean
    ) {
        if (sessionKey == null) throw ZyxelException("Not logged in")
        val prepared = BlockingLogic.prepare(
            template, targetMac, blocked, sessionKey, base
        )
        http(prepared.url, prepared.method, prepared.body, prepared.contentType)
    }

    /**
     * Replays ONLY the user-approved recorded usage-counter GET (see
     * UsageLogic) and parses counters from the actual response.
     * Throws with an explicit message when the response carries no
     * parseable counters — success is never claimed without them.
     */
    fun readApprovedUsageCounters(
        template: ApprovedUsageTemplate
    ): List<CounterReading> = readApprovedUsage(template).first

    /**
     * Same approved replay, also returning per-device counters
     * (mac -> bytes) when the real response contains them. Empty map
     * means the router did not provide per-device counters.
     */
    fun readApprovedUsage(
        template: ApprovedUsageTemplate
    ): Pair<List<CounterReading>, Map<String, Long>> {
        val key = aesKey ?: throw ZyxelException("Not logged in")
        if (sessionKey == null) throw ZyxelException("Not logged in")
        val url = UsageLogic.prepareUrl(template, sessionKey, base)
        val respText = httpGet(url)
        val plainText = try {
            decryptIfNeeded(parseJson(respText, "usage counters"), key).toString()
        } catch (e: ZyxelException) {
            respText
        }
        val counters = UsageLogic.countersIn(plainText)
        if (counters.isEmpty()) throw ZyxelException(
            "رد الراوتر لا يحتوي عدّادات بايتات/حزم قابلة للقراءة. الاستهلاك غير متاح من هذا الطلب."
        )
        return counters to QuotaLogic.perDeviceCountersIn(plainText)
    }

    /**
     * Executes ONLY the user-approved recorded QoS/rate-limit request
     * (see QosLogic) and returns the router response text. Caller
     * MUST verify the response echoes the requested rate before
     * claiming success.
     */
    fun executeApprovedQos(
        template: ApprovedQosTemplate,
        targetMac: String,
        mbps: Double
    ): String {
        if (sessionKey == null) throw ZyxelException("Not logged in")
        val prepared = QosLogic.prepare(
            template, targetMac, mbps, sessionKey, base
        )
        return http(prepared.url, prepared.method, prepared.body, prepared.contentType)
    }

    /**
     * Best-effort decrypt of a Learn Mode recorded response using the
     * app login session AES key (DAL responses are {content,iv}).
     * Returns null when not logged in or decryption fails — the
     * recorded snippet then stays encrypted and cannot be approved
     * as a counter request. Never logs key or plaintext secrets;
     * caller redacts before storing.
     */
    fun decryptRecordedResponse(text: String): String? {
        val key = aesKey ?: return null
        return try {
            val json = JSONObject(text.trim())
            if (json.optString("content").isEmpty() ||
                json.optString("iv").isEmpty()) null
            else decryptIfNeeded(json, key).toString()
        } catch (e: Exception) {
            null
        }
    }

    fun logout() {
        sessionKey = null
        aesKey = null
        cookies.clear()
    }

    // ---- helpers -------------------------------------------------------

    private fun decryptIfNeeded(json: JSONObject, key: ByteArray): JSONObject {
        val content = json.optString("content", "")
        val ivB64 = json.optString("iv", "")
        if (content.isEmpty() || ivB64.isEmpty()) return json
        val plainBytes = try {
            Crypto.aesCbcDecrypt(key, Crypto.unb64(ivB64), Crypto.unb64(content))
        } catch (e: Exception) {
            throw ZyxelException("Could not decrypt router response", e)
        }
        return parseJson(String(plainBytes, Charsets.UTF_8), "decrypted response")
    }

    fun extractPublicKeyPem(text: String): String? {
        val trimmed = text.trim()
        // Router returns JSON {"RSAPublicKey": "-----BEGIN..."}; parse JSON
        // first, otherwise the PEM markers inside the JSON string would
        // make the whole JSON body look like a raw PEM (emulator-found bug).
        val json = try {
            JSONObject(trimmed)
        } catch (e: Exception) {
            null
        }
        if (json != null) {
            LanHostsParser.findString(json, "RSAPublicKey")?.let { return it }
        }
        if (trimmed.contains("BEGIN") && trimmed.contains("PUBLIC KEY")) return trimmed
        return null
    }

    private fun parseJson(text: String, what: String): JSONObject {
        return try {
            JSONObject(text.trim())
        } catch (e: Exception) {
            throw ZyxelException("Invalid JSON in $what response", e)
        }
    }

    private fun httpGet(url: String): String = http(url, "GET", null)

    private fun httpPostJson(url: String, body: String): String = http(url, "POST", body)

    private fun http(
        url: String, method: String, body: String?,
        contentType: String? = null
    ): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("Accept", "application/json")
            if (cookies.isNotEmpty()) {
                conn.setRequestProperty(
                    "Cookie",
                    cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
                )
            }
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty(
                    "Content-Type", contentType ?: "application/json"
                )
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            captureCookies(conn)
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use {
                BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText()
            } ?: ""
            if (code !in 200..299) {
                throw ZyxelException("HTTP $code from router")
            }
            return text
        } catch (e: ZyxelException) {
            throw e
        } catch (e: Exception) {
            throw ZyxelException(
                "Network error: ${e.javaClass.simpleName}: ${e.message ?: ""}".trim(),
                e
            )
        } finally {
            conn.disconnect()
        }
    }

    private fun captureCookies(conn: HttpURLConnection) {
        val headers = conn.headerFields ?: return
        for ((name, values) in headers) {
            if (name != null && name.equals("Set-Cookie", ignoreCase = true)) {
                for (v in values) {
                    val pair = v.substringBefore(';')
                    val idx = pair.indexOf('=')
                    if (idx > 0) {
                        cookies[pair.substring(0, idx).trim()] =
                            pair.substring(idx + 1).trim()
                    }
                }
            }
        }
    }

    companion object {
        fun normalizeBase(hostInput: String): String {
            var h = hostInput.trim().trimEnd('/')
            if (h.isEmpty()) throw ZyxelException("Router address is empty")
            if (!h.startsWith("http://", true) && !h.startsWith("https://", true)) {
                h = "http://$h"
            }
            return h
        }
    }
}
