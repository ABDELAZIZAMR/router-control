package com.zizo.zyxel

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class SavedCredentials(val host: String, val username: String, val password: String)

/**
 * Stores login credentials encrypted with an AES-GCM key held in the
 * Android Keystore. Plaintext credentials are never written to disk
 * or logged.
 */
class CredentialStore(context: Context) {
    private val prefs = context.getSharedPreferences("zyxel_secure", Context.MODE_PRIVATE)

    fun save(creds: SavedCredentials) {
        val json = JSONObject()
            .put("host", creds.host)
            .put("username", creds.username)
            .put("password", creds.password)
            .toString()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keystoreKey())
        val ct = cipher.doFinal(json.toByteArray(Charsets.UTF_8))
        prefs.edit()
            .putString("ct", Base64.encodeToString(ct, Base64.NO_WRAP))
            .putString("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .apply()
    }

    fun load(): SavedCredentials? {
        val ctB64 = prefs.getString("ct", null) ?: return null
        val ivB64 = prefs.getString("iv", null) ?: return null
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                keystoreKey(),
                GCMParameterSpec(128, Base64.decode(ivB64, Base64.NO_WRAP))
            )
            val plain = cipher.doFinal(Base64.decode(ctB64, Base64.NO_WRAP))
            val json = JSONObject(String(plain, Charsets.UTF_8))
            SavedCredentials(
                json.optString("host"),
                json.optString("username"),
                json.optString("password")
            )
        } catch (e: Exception) {
            null
        }
    }

    fun clear() {
        prefs.edit().remove("ct").remove("iv").apply()
    }

    private fun keystoreKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore"
        )
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    companion object {
        private const val ALIAS = "zyxel_credentials_key"
    }
}

data class CachedDevices(val savedAtMillis: Long, val devices: List<LanDevice>)

/**
 * Local cache of the last successful lanhosts read, with its timestamp.
 * Shown only when a live read fails, clearly labelled as cached.
 */
class DeviceCache(context: Context) {
    private val file = File(context.filesDir, "lanhosts_cache.json")

    fun save(devices: List<LanDevice>) {
        val arr = JSONArray()
        for (d in devices) {
            arr.put(
                JSONObject()
                    .put("name", d.name ?: JSONObject.NULL)
                    .put("hostName", d.hostName ?: JSONObject.NULL)
                    .put("deviceName", d.deviceName ?: JSONObject.NULL)
                    .put("active", d.active ?: JSONObject.NULL)
                    .put("ip", d.ip ?: JSONObject.NULL)
                    .put("mac", d.mac ?: JSONObject.NULL)
                    .put("connectionType", d.connectionType ?: JSONObject.NULL)
                    .put("signal", d.signal ?: JSONObject.NULL)
                    .put("linkRate", d.linkRate ?: JSONObject.NULL)
                    .put("internetBlocked", d.internetBlocked ?: JSONObject.NULL)
                    .put("vendorClassId", d.vendorClassId ?: JSONObject.NULL)
                    .put("addressSource", d.addressSource ?: JSONObject.NULL)
                    .put("leaseTimeRemaining", d.leaseTimeRemaining ?: JSONObject.NULL)
                    .put("layer1Interface", d.layer1Interface ?: JSONObject.NULL)
                    .put("layer3Interface", d.layer3Interface ?: JSONObject.NULL)
                    .put("wifiStatus", d.wifiStatus ?: JSONObject.NULL)
                    .put("snr", d.snr ?: JSONObject.NULL)
                    .put("rssi", d.rssi ?: JSONObject.NULL)
            )
        }
        val root = JSONObject()
            .put("savedAt", System.currentTimeMillis())
            .put("devices", arr)
        file.writeText(root.toString())
    }

    fun load(): CachedDevices? {
        if (!file.exists()) return null
        return try {
            val root = JSONObject(file.readText())
            val arr = root.optJSONArray("devices") ?: return null
            val devices = mutableListOf<LanDevice>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                fun s(k: String): String? =
                    if (o.isNull(k)) null else o.optString(k).ifEmpty { null }
                fun b(k: String): Boolean? =
                    if (o.isNull(k) || !o.has(k)) null else o.optBoolean(k)
                devices.add(
                    LanDevice(
                        name = s("name"), hostName = s("hostName"),
                        deviceName = s("deviceName"), active = b("active"),
                        ip = s("ip"), mac = s("mac"),
                        connectionType = s("connectionType"),
                        signal = s("signal"), linkRate = s("linkRate"),
                        internetBlocked = b("internetBlocked"),
                        vendorClassId = s("vendorClassId"),
                        addressSource = s("addressSource"),
                        leaseTimeRemaining = s("leaseTimeRemaining"),
                        layer1Interface = s("layer1Interface"),
                        layer3Interface = s("layer3Interface"),
                        wifiStatus = s("wifiStatus"), snr = s("snr"),
                        rssi = s("rssi")
                    )
                )
            }
            CachedDevices(root.optLong("savedAt", 0L), devices)
        } catch (e: Exception) {
            null
        }
    }
}

/**
 * Local store for a Learn Mode recording. Entries are already redacted
 * by LearnModeLogic before they reach this file; no password, token or
 * session value is ever written here.
 */
class LearnModeStore(context: Context) {
    private val file = File(context.filesDir, "learn_mode_recording.json")

    fun save(requests: List<RecordedRequest>) {
        file.writeText(LearnModeLogic.toJson(requests))
    }

    fun load(): List<RecordedRequest> {
        if (!file.exists()) return emptyList()
        return try {
            LearnModeLogic.fromJson(file.readText())
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun clear() {
        if (file.exists()) file.delete()
    }
}

/**
 * Local store for the user-approved Learn Mode blocking template.
 * The template is already secret-redacted; it contains no password,
 * token or session value (session is filled from the live login).
 */
class BlockTemplateStore(context: Context) {
    private val file = File(context.filesDir, "approved_block_template.json")

    fun save(template: ApprovedBlockTemplate) {
        file.writeText(BlockingLogic.templateToJson(template))
    }

    fun load(): ApprovedBlockTemplate? {
        if (!file.exists()) return null
        return try {
            BlockingLogic.templateFromJson(file.readText())
        } catch (e: Exception) {
            null
        }
    }

    fun clear() {
        if (file.exists()) file.delete()
    }
}

/** Local cache of the last successful cardpage_status read, with time. */
class CardCache(context: Context) {
    private val file = File(context.filesDir, "cardpage_cache.json")

    fun save(status: CardPageStatus) {
        file.writeText(
            CardPageParser.toJson(status, System.currentTimeMillis())
        )
    }

    /** Returns (savedAtMillis, status) or null. */
    fun load(): Pair<Long, CardPageStatus>? {
        if (!file.exists()) return null
        return CardPageParser.fromJson(file.readText())
    }
}

/**
 * Local reading history (devices/line summaries with timestamps).
 * Contains no password, token, session or credential, and is never
 * sent anywhere.
 */
class HistoryStore(context: Context) {
    private val file = File(context.filesDir, "reading_history.json")

    fun load(): List<HistoryEntry> {
        if (!file.exists()) return emptyList()
        return HistoryLogic.fromJson(file.readText())
    }

    fun record(entry: HistoryEntry) {
        file.writeText(HistoryLogic.toJson(HistoryLogic.append(load(), entry)))
    }

    fun clear() {
        if (file.exists()) file.delete()
    }
}

/**
 * Local store for the user-approved Learn Mode usage-counter request.
 * Already secret-redacted; session is filled from the live login.
 */
class UsageTemplateStore(context: Context) {
    private val file = File(context.filesDir, "approved_usage_template.json")

    fun save(template: ApprovedUsageTemplate) {
        file.writeText(UsageLogic.templateToJson(template))
    }

    fun load(): ApprovedUsageTemplate? {
        if (!file.exists()) return null
        return try {
            UsageLogic.templateFromJson(file.readText())
        } catch (e: Exception) {
            null
        }
    }

    fun clear() {
        if (file.exists()) file.delete()
    }
}
