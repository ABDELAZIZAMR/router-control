package com.zizo.zyxel

import org.json.JSONArray
import org.json.JSONObject

/**
 * One device exactly as reported by the router's lanhosts object.
 * Null means the router did not return the field; the UI shows
 * «غير متاح» / "Unavailable" for nulls. No defaults are invented.
 */
data class LanDevice(
    val name: String?,
    val hostName: String?,
    val deviceName: String?,
    val active: Boolean?,
    val ip: String?,
    val mac: String?,
    val connectionType: String?,
    val signal: String?,
    val linkRate: String?,
    val internetBlocked: Boolean?,
    val vendorClassId: String?,
    val addressSource: String?,
    val leaseTimeRemaining: String?,
    val layer1Interface: String?,
    val layer3Interface: String?,
    val wifiStatus: String?,
    val snr: String?,
    val rssi: String?
)

object LanHostsParser {

    /**
     * Parses a decrypted DAL lanhosts response. Verifies
     * result == ZCFG_SUCCESS when a result field is present.
     * Devices are sorted connected-first, then by name.
     */
    fun parse(root: JSONObject): List<LanDevice> {
        val result = findString(root, "result")
        if (result != null && result != "ZCFG_SUCCESS") {
            throw ZyxelException("DAL result: $result")
        }
        val array = findDeviceArray(root)
            ?: throw ZyxelException("lanhosts: device list not found in response")
        val devices = mutableListOf<LanDevice>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            devices.add(toDevice(obj))
        }
        return devices.sortedWith(
            compareByDescending<LanDevice> { it.active == true }
                .thenBy { it.name?.lowercase() ?: "\uFFFF" }
        )
    }

    private fun toDevice(o: JSONObject): LanDevice {
        fun str(vararg keys: String): String? {
            for (k in keys) {
                if (o.has(k) && !o.isNull(k)) {
                    val v = o.opt(k)?.toString()?.trim()
                    if (!v.isNullOrEmpty()) return v
                }
            }
            return null
        }
        fun bool(key: String): Boolean? {
            if (!o.has(key) || o.isNull(key)) return null
            return when (val v = o.opt(key)) {
                is Boolean -> v
                is Number -> v.toInt() != 0
                is String -> when (v.trim().lowercase()) {
                    "true", "1", "yes" -> true
                    "false", "0", "no" -> false
                    else -> null
                }
                else -> null
            }
        }
        return LanDevice(
            name = str("HostName", "DeviceName"),
            hostName = str("HostName"),
            deviceName = str("DeviceName"),
            active = bool("Active"),
            ip = str("IPAddress"),
            mac = str("PhysAddress"),
            connectionType = str("X_ZYXEL_ConnectionType"),
            signal = str("X_ZYXEL_SignalStrength"),
            linkRate = str("X_ZYXEL_PhyRate"),
            internetBlocked = bool("Internet_Blocking_Enable"),
            vendorClassId = str("VendorClassID"),
            addressSource = str("AddressSource"),
            leaseTimeRemaining = str("LeaseTimeRemaining"),
            layer1Interface = str("Layer1Interface"),
            layer3Interface = str("Layer3Interface"),
            wifiStatus = str("X_ZYXEL_WiFiStatus"),
            snr = str("X_ZYXEL_SNR"),
            rssi = str("X_ZYXEL_RSSI")
        )
    }

    /** Recursively finds the array whose objects look like LAN hosts. */
    private fun findDeviceArray(node: Any?): JSONArray? {
        when (node) {
            is JSONArray -> {
                if (node.length() > 0) {
                    val first = node.optJSONObject(0)
                    if (first != null &&
                        (first.has("PhysAddress") || first.has("IPAddress") ||
                            first.has("HostName"))
                    ) return node
                }
                for (i in 0 until node.length()) {
                    findDeviceArray(node.opt(i))?.let { return it }
                }
            }
            is JSONObject -> {
                val keys = node.keys()
                while (keys.hasNext()) {
                    findDeviceArray(node.opt(keys.next()))?.let { return it }
                }
            }
        }
        return null
    }

    /** Recursively finds the first string value for [key] (case-insensitive). */
    fun findString(node: Any?, key: String): String? {
        when (node) {
            is JSONObject -> {
                val keys = node.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = node.opt(k)
                    if (k.equals(key, ignoreCase = true) && v != null && v !is JSONObject && v !is JSONArray) {
                        val s = v.toString().trim()
                        if (s.isNotEmpty()) return s
                    }
                }
                val keys2 = node.keys()
                while (keys2.hasNext()) {
                    findString(node.opt(keys2.next()), key)?.let { return it }
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    findString(node.opt(i), key)?.let { return it }
                }
            }
        }
        return null
    }
}

class ZyxelException(message: String, cause: Throwable? = null) :
    Exception(message, cause)
