package com.zizo.zyxel

import org.json.JSONArray
import org.json.JSONObject

/**
 * Stage 4 models for the router's cardpage_status object.
 * Null means the router did not return the field; UI/export show
 * «غير متاح». No defaults are invented, ever.
 */
data class LineInfo(
    val status: String?,
    val pppStatus: String?,
    val downstreamRate: String?,
    val upstreamRate: String?,
    val connectionDuration: String?,
    val wanIp: String?,
    val dns: String?,
    val snrMargin: String?,
    val attenuation: String?,
    val crcErrors: String?,
    val fecErrors: String?,
    val dslUptime: String?
)

data class WifiNetwork(
    val ssid: String?,
    val enabled: Boolean?,
    val band: String?,
    val channel: String?,
    val rate: String?,
    val mode: String?
)

data class LanPort(
    val name: String?,
    val status: String?,
    val enabled: Boolean?
) {
    /** LAN4 is configured as WAN on this router (per Zizo's spec). */
    val isWanConfigured: Boolean
        get() = name?.let {
            val n = it.lowercase().replace(" ", "").replace("_", "").replace("-", "")
            n == "lan4" || n.endsWith("lan4") || n == "eth4"
        } ?: false
}

data class RouterInfo(
    val model: String?,
    val firmware: String?,
    val serial: String?,
    val uptime: String?,
    val lanPorts: List<LanPort>,
    val dhcpStart: String?,
    val dhcpEnd: String?,
    val dhcpLease: String?
)

/**
 * Internet-usage counters, ONLY if the router actually returns them
 * in cardpage_status. This router is verified to have no per-device
 * byte counters; WAN counters are parsed if present, else null ->
 * «غير متاح». Never derived from sync rate.
 */
data class UsageInfo(
    val wanBytesSent: String?,
    val wanBytesReceived: String?,
    val wanPacketsSent: String?,
    val wanPacketsReceived: String?
) {
    val hasAnyCounter: Boolean
        get() = wanBytesSent != null || wanBytesReceived != null ||
            wanPacketsSent != null || wanPacketsReceived != null
}

data class CardPageStatus(
    val line: LineInfo,
    val wifi: List<WifiNetwork>,
    val router: RouterInfo,
    val usage: UsageInfo = UsageInfo(null, null, null, null)
)

object CardPageParser {

    fun parse(root: JSONObject): CardPageStatus {
        val result = LanHostsParser.findString(root, "result")
        if (result != null && result != "ZCFG_SUCCESS") {
            throw ZyxelException("DAL result: $result")
        }
        val deviceInfo = firstObject(root, "DeviceInfo")
        val wanEntries = objects(root, "WanLanInfo")
        val activeWan = wanEntries.firstOrNull { wan ->
            str(wan, "Status")?.equals("Up", true) == true &&
                str(wan, "pppConnectionStatus")?.equals("Connected", true) == true
        }
        val dsl = firstObject(root, "DslChannelInfo")
        val wifi = objects(root, "WiFiInfo").map { w ->
            WifiNetwork(
                ssid = str(w, "SSID"),
                enabled = bool(w, "Enable"),
                band = str(w, "OperatingFrequencyBand"),
                channel = str(w, "Channel"),
                rate = str(w, "X_ZYXEL_Rate", "Rate"),
                mode = str(w, "ModeEnabled", "Mode")
            )
        }
        val dhcp = firstObject(root, "Dhcp4SerPoolInfo")
        val ports = objects(root, "LanInfo").map { p ->
            LanPort(
                name = str(p, "Name", "InterfaceName", "PortName", "Interface"),
                status = str(p, "Status", "LinkStatus", "State"),
                enabled = bool(p, "Enable")
            )
        }
        return CardPageStatus(
            line = LineInfo(
                status = activeWan?.let { str(it, "Status") },
                pppStatus = activeWan?.let { str(it, "pppConnectionStatus") },
                downstreamRate = dsl?.let { str(it, "DownstreamCurrRate") },
                upstreamRate = dsl?.let { str(it, "UpstreamCurrRate") },
                connectionDuration = activeWan?.let {
                    str(
                        it, "ConnectionDuration", "ConnectDuration",
                        "ConnectionTime", "Uptime", "UpTime",
                        "X_ZYXEL_ConnectionDuration", "PPPConnectionDuration"
                    )
                },
                wanIp = activeWan?.let {
                    str(
                        it, "IPAddress", "ExternalIPAddress", "WanIPAddress",
                        "X_ZYXEL_WanIPAddress", "IPv4Address"
                    )
                },
                dns = activeWan?.let {
                    str(
                        it, "DNSServers", "DnsServers", "DNS1",
                        "X_ZYXEL_DNSServers", "PrimaryDNS"
                    )
                },
                // Not provided by this router per spec; parsed only if
                // actually present, otherwise null -> «غير متاح».
                snrMargin = dsl?.let {
                    str(it, "SNRMargin", "DownstreamSNRMargin", "NoiseMargin")
                },
                attenuation = dsl?.let {
                    str(it, "Attenuation", "DownstreamAttenuation", "LineAttenuation")
                },
                crcErrors = dsl?.let { str(it, "CRCErrors", "CRC", "CRCErr") },
                fecErrors = dsl?.let { str(it, "FECErrors", "FEC", "FECErr") },
                dslUptime = dsl?.let { str(it, "DSLUpTime", "DslUptime") }
            ),
            wifi = wifi,
            router = RouterInfo(
                model = deviceInfo?.let { str(it, "ModelName") },
                firmware = deviceInfo?.let { str(it, "SoftwareVersion") },
                serial = deviceInfo?.let { str(it, "SerialNumber") },
                uptime = deviceInfo?.let { str(it, "UpTime", "Uptime") },
                lanPorts = ports,
                dhcpStart = dhcp?.let {
                    str(it, "MinAddress", "IPStart", "StartIPAddress", "PoolStart")
                },
                dhcpEnd = dhcp?.let {
                    str(it, "MaxAddress", "IPEnd", "EndIPAddress", "PoolEnd")
                },
                dhcpLease = dhcp?.let {
                    str(it, "LeaseTime", "LeaseDuration", "DHCPLeaseTime")
                }
            ),
            usage = parseUsage(root, activeWan)
        )
    }

    private fun parseUsage(root: JSONObject, activeWan: JSONObject?): UsageInfo {
        // Counters may sit on the active WAN entry or in a nested
        // Stats object; only real returned fields are used.
        val sources = listOfNotNull(activeWan) +
            objects(root, "Stats") + objects(root, "Statistics") +
            objects(root, "WanStats") + objects(root, "InterfaceStats")
        fun pick(vararg keys: String): String? {
            for (src in sources) str(src, *keys)?.let { return it }
            return null
        }
        return UsageInfo(
            wanBytesSent = pick(
                "BytesSent", "TotalBytesSent", "X_ZYXEL_BytesSent",
                "TxBytes", "BytesTransmitted", "SentBytes"
            ),
            wanBytesReceived = pick(
                "BytesReceived", "TotalBytesReceived", "X_ZYXEL_BytesReceived",
                "RxBytes", "ReceivedBytes"
            ),
            wanPacketsSent = pick(
                "PacketsSent", "TotalPacketsSent", "TxPackets", "SentPackets"
            ),
            wanPacketsReceived = pick(
                "PacketsReceived", "TotalPacketsReceived", "RxPackets",
                "ReceivedPackets"
            )
        )
    }

    /** All objects stored under [key] anywhere in the tree (object or array). */
    fun objects(node: Any?, key: String): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        collect(node, key, out)
        return out
    }

    private fun collect(node: Any?, key: String, out: MutableList<JSONObject>) {
        when (node) {
            is JSONObject -> {
                val keys = node.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = node.opt(k)
                    if (k.equals(key, true)) {
                        when (v) {
                            is JSONObject -> out.add(v)
                            is JSONArray -> for (i in 0 until v.length()) {
                                v.optJSONObject(i)?.let { out.add(it) }
                            }
                        }
                    } else {
                        collect(v, key, out)
                    }
                }
            }
            is JSONArray -> for (i in 0 until node.length()) {
                collect(node.opt(i), key, out)
            }
        }
    }

    private fun firstObject(root: JSONObject, key: String): JSONObject? =
        objects(root, key).firstOrNull()

    fun str(o: JSONObject, vararg keys: String): String? {
        for (k in keys) {
            val actual = o.keys().asSequence()
                .firstOrNull { it.equals(k, true) } ?: continue
            if (o.isNull(actual)) continue
            val v = o.opt(actual)
            if (v is JSONObject || v is JSONArray) continue
            val s = v?.toString()?.trim()
            if (!s.isNullOrEmpty()) return s
        }
        return null
    }

    fun bool(o: JSONObject, key: String): Boolean? {
        val actual = o.keys().asSequence()
            .firstOrNull { it.equals(key, true) } ?: return null
        if (o.isNull(actual)) return null
        return when (val v = o.opt(actual)) {
            is Boolean -> v
            is Number -> v.toInt() != 0
            is String -> when (v.trim().lowercase()) {
                "true", "1", "yes", "up", "enabled" -> true
                "false", "0", "no", "down", "disabled" -> false
                else -> null
            }
            else -> null
        }
    }

    // ---- cache serialization (values exactly as read; nulls kept) ----

    fun toJson(status: CardPageStatus, savedAtMillis: Long): String {
        fun JSONObject.putOrNull(k: String, v: Any?) =
            put(k, v ?: JSONObject.NULL)
        val line = JSONObject()
            .putOrNull("status", status.line.status)
            .putOrNull("pppStatus", status.line.pppStatus)
            .putOrNull("downstreamRate", status.line.downstreamRate)
            .putOrNull("upstreamRate", status.line.upstreamRate)
            .putOrNull("connectionDuration", status.line.connectionDuration)
            .putOrNull("wanIp", status.line.wanIp)
            .putOrNull("dns", status.line.dns)
            .putOrNull("snrMargin", status.line.snrMargin)
            .putOrNull("attenuation", status.line.attenuation)
            .putOrNull("crcErrors", status.line.crcErrors)
            .putOrNull("fecErrors", status.line.fecErrors)
            .putOrNull("dslUptime", status.line.dslUptime)
        val wifi = JSONArray()
        for (w in status.wifi) {
            wifi.put(
                JSONObject()
                    .putOrNull("ssid", w.ssid)
                    .putOrNull("enabled", w.enabled)
                    .putOrNull("band", w.band)
                    .putOrNull("channel", w.channel)
                    .putOrNull("rate", w.rate)
                    .putOrNull("mode", w.mode)
            )
        }
        val ports = JSONArray()
        for (p in status.router.lanPorts) {
            ports.put(
                JSONObject()
                    .putOrNull("name", p.name)
                    .putOrNull("status", p.status)
                    .putOrNull("enabled", p.enabled)
            )
        }
        val router = JSONObject()
            .putOrNull("model", status.router.model)
            .putOrNull("firmware", status.router.firmware)
            .putOrNull("serial", status.router.serial)
            .putOrNull("uptime", status.router.uptime)
            .put("lanPorts", ports)
            .putOrNull("dhcpStart", status.router.dhcpStart)
            .putOrNull("dhcpEnd", status.router.dhcpEnd)
            .putOrNull("dhcpLease", status.router.dhcpLease)
        val usage = JSONObject()
            .putOrNull("wanBytesSent", status.usage.wanBytesSent)
            .putOrNull("wanBytesReceived", status.usage.wanBytesReceived)
            .putOrNull("wanPacketsSent", status.usage.wanPacketsSent)
            .putOrNull("wanPacketsReceived", status.usage.wanPacketsReceived)
        return JSONObject()
            .put("savedAt", savedAtMillis)
            .put("line", line).put("wifi", wifi).put("router", router)
            .put("usage", usage)
            .toString()
    }

    fun fromJson(text: String): Pair<Long, CardPageStatus>? = try {
        val root = JSONObject(text)
        fun s(o: JSONObject?, k: String): String? =
            if (o == null || o.isNull(k)) null
            else o.optString(k).ifEmpty { null }
        fun b(o: JSONObject?, k: String): Boolean? =
            if (o == null || o.isNull(k) || !o.has(k)) null else o.optBoolean(k)
        val line = root.optJSONObject("line")
        val router = root.optJSONObject("router")
        val usage = root.optJSONObject("usage")
        val wifiArr = root.optJSONArray("wifi") ?: JSONArray()
        val wifi = (0 until wifiArr.length()).mapNotNull { i ->
            wifiArr.optJSONObject(i)?.let { w ->
                WifiNetwork(s(w, "ssid"), b(w, "enabled"), s(w, "band"),
                    s(w, "channel"), s(w, "rate"), s(w, "mode"))
            }
        }
        val portArr = router?.optJSONArray("lanPorts") ?: JSONArray()
        val ports = (0 until portArr.length()).mapNotNull { i ->
            portArr.optJSONObject(i)?.let { p ->
                LanPort(s(p, "name"), s(p, "status"), b(p, "enabled"))
            }
        }
        root.optLong("savedAt", 0L) to CardPageStatus(
            line = LineInfo(
                s(line, "status"), s(line, "pppStatus"),
                s(line, "downstreamRate"), s(line, "upstreamRate"),
                s(line, "connectionDuration"), s(line, "wanIp"),
                s(line, "dns"), s(line, "snrMargin"),
                s(line, "attenuation"), s(line, "crcErrors"),
                s(line, "fecErrors"), s(line, "dslUptime")
            ),
            wifi = wifi,
            router = RouterInfo(
                s(router, "model"), s(router, "firmware"),
                s(router, "serial"), s(router, "uptime"), ports,
                s(router, "dhcpStart"), s(router, "dhcpEnd"),
                s(router, "dhcpLease")
            ),
            usage = UsageInfo(
                s(usage, "wanBytesSent"), s(usage, "wanBytesReceived"),
                s(usage, "wanPacketsSent"), s(usage, "wanPacketsReceived")
            )
        )
    } catch (e: Exception) {
        null
    }
}
