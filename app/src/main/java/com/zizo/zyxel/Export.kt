package com.zizo.zyxel

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Stage 5: CSV/PDF export text and local history.
 * Only values actually read from the router are exported; missing
 * fields are «غير متاح» / "Unavailable". No password, token, session
 * or credential ever enters an export or the history.
 */
object ExportLogic {

    const val UNAVAILABLE_AR = "غير متاح"
    const val UNAVAILABLE_EN = "Unavailable"

    fun timestamp(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(millis))

    private fun v(value: String?, arabic: Boolean): String =
        value?.takeIf { it.isNotBlank() }
            ?: if (arabic) UNAVAILABLE_AR else UNAVAILABLE_EN

    private fun b(value: Boolean?, arabic: Boolean): String = when (value) {
        true -> if (arabic) "نعم" else "Yes"
        false -> if (arabic) "لا" else "No"
        null -> v(null, arabic)
    }

    private fun csvCell(s: String): String =
        if (s.contains(',') || s.contains('"') || s.contains('\n')) {
            "\"" + s.replace("\"", "\"\"") + "\""
        } else s

    fun buildCsv(
        devices: List<LanDevice>,
        card: CardPageStatus?,
        readAtMillis: Long,
        arabic: Boolean
    ): String {
        val sb = StringBuilder()
        sb.appendLine(
            if (arabic) "تصدير راوتر Zyxel — وقت القراءة,${timestamp(readAtMillis)}"
            else "Zyxel router export — read at,${timestamp(readAtMillis)}"
        )
        sb.appendLine()
        sb.appendLine(if (arabic) "الأجهزة" else "Devices")
        val header = if (arabic) listOf(
            "الاسم", "متصل", "IP", "MAC", "نوع الاتصال", "الإشارة", "RSSI",
            "SNR", "سرعة الرابط", "حالة الواي فاي", "مصدر العنوان",
            "وقت الإيجار المتبقي", "واجهة الطبقة 1", "واجهة الطبقة 3",
            "VendorClassID", "حجب الإنترنت"
        ) else listOf(
            "Name", "Connected", "IP", "MAC", "Connection", "Signal",
            "RSSI", "SNR", "Link rate", "Wi-Fi status", "Address source",
            "Lease remaining", "Layer1", "Layer3", "VendorClassID",
            "Internet blocked"
        )
        sb.appendLine(header.joinToString(",") { csvCell(it) })
        for (d in devices) {
            val row = listOf(
                v(d.name, arabic), b(d.active, arabic), v(d.ip, arabic),
                v(d.mac, arabic), v(d.connectionType, arabic),
                v(d.signal, arabic), v(d.rssi, arabic), v(d.snr, arabic),
                v(d.linkRate, arabic), v(d.wifiStatus, arabic),
                v(d.addressSource, arabic), v(d.leaseTimeRemaining, arabic),
                v(d.layer1Interface, arabic), v(d.layer3Interface, arabic),
                v(d.vendorClassId, arabic), b(d.internetBlocked, arabic)
            )
            sb.appendLine(row.joinToString(",") { csvCell(it) })
        }
        sb.appendLine()
        sb.appendLine(if (arabic) "الخط" else "Line")
        val line = card?.line
        val lineRows: List<Pair<String, String>> = if (arabic) listOf(
            "الحالة" to v(line?.status, arabic),
            "حالة PPPoE" to v(line?.pppStatus, arabic),
            "سرعة المزامنة نزول" to v(line?.downstreamRate, arabic),
            "سرعة المزامنة صعود" to v(line?.upstreamRate, arabic),
            "مدة الاتصال" to v(line?.connectionDuration, arabic),
            "IP الخارجي" to v(line?.wanIp, arabic),
            "DNS" to v(line?.dns, arabic),
            "SNR margin" to v(line?.snrMargin, arabic),
            "Attenuation" to v(line?.attenuation, arabic),
            "أخطاء CRC" to v(line?.crcErrors, arabic),
            "أخطاء FEC" to v(line?.fecErrors, arabic),
            "وقت تشغيل DSL" to v(line?.dslUptime, arabic)
        ) else listOf(
            "Status" to v(line?.status, arabic),
            "PPPoE status" to v(line?.pppStatus, arabic),
            "Downstream sync rate" to v(line?.downstreamRate, arabic),
            "Upstream sync rate" to v(line?.upstreamRate, arabic),
            "Connection duration" to v(line?.connectionDuration, arabic),
            "WAN IP" to v(line?.wanIp, arabic),
            "DNS" to v(line?.dns, arabic),
            "SNR margin" to v(line?.snrMargin, arabic),
            "Attenuation" to v(line?.attenuation, arabic),
            "CRC errors" to v(line?.crcErrors, arabic),
            "FEC errors" to v(line?.fecErrors, arabic),
            "DSL uptime" to v(line?.dslUptime, arabic)
        )
        for ((k, value) in lineRows) {
            sb.appendLine("${csvCell(k)},${csvCell(value)}")
        }
        return sb.toString()
    }

    /** Plain text lines rendered into the PDF (same data as CSV). */
    fun buildPdfLines(
        devices: List<LanDevice>,
        card: CardPageStatus?,
        readAtMillis: Long,
        arabic: Boolean
    ): List<String> {
        val lines = mutableListOf<String>()
        lines.add(
            (if (arabic) "تصدير راوتر Zyxel — وقت القراءة: "
            else "Zyxel router export — read at: ") + timestamp(readAtMillis)
        )
        lines.add("")
        lines.add(if (arabic) "الأجهزة:" else "Devices:")
        for (d in devices) {
            lines.add(
                "- ${v(d.name, arabic)} | " +
                    (if (arabic) "متصل: " else "Connected: ") +
                    "${b(d.active, arabic)} | IP: ${v(d.ip, arabic)} | " +
                    "MAC: ${v(d.mac, arabic)} | " +
                    (if (arabic) "اتصال: " else "Connection: ") +
                    "${v(d.connectionType, arabic)} | " +
                    (if (arabic) "إشارة: " else "Signal: ") +
                    "${v(d.signal, arabic)} | " +
                    (if (arabic) "سرعة رابط: " else "Link rate: ") +
                    "${v(d.linkRate, arabic)} | " +
                    (if (arabic) "حجب: " else "Blocked: ") +
                    b(d.internetBlocked, arabic)
            )
        }
        lines.add("")
        lines.add(if (arabic) "الخط:" else "Line:")
        val line = card?.line
        fun add(labelAr: String, labelEn: String, value: String?) {
            lines.add("${if (arabic) labelAr else labelEn}: ${v(value, arabic)}")
        }
        add("الحالة", "Status", line?.status)
        add("حالة PPPoE", "PPPoE status", line?.pppStatus)
        add("سرعة المزامنة نزول", "Downstream sync rate", line?.downstreamRate)
        add("سرعة المزامنة صعود", "Upstream sync rate", line?.upstreamRate)
        add("مدة الاتصال", "Connection duration", line?.connectionDuration)
        add("IP الخارجي", "WAN IP", line?.wanIp)
        add("DNS", "DNS", line?.dns)
        add("SNR margin", "SNR margin", line?.snrMargin)
        add("Attenuation", "Attenuation", line?.attenuation)
        add("أخطاء CRC", "CRC errors", line?.crcErrors)
        add("أخطاء FEC", "FEC errors", line?.fecErrors)
        add("وقت تشغيل DSL", "DSL uptime", line?.dslUptime)
        return lines
    }
}

data class HistoryEntry(
    val atMillis: Long,
    val deviceCount: Int,
    val connectedCount: Int,
    val deviceNames: List<String>,
    val downstreamRate: String?,
    val upstreamRate: String?,
    val lineStatus: String?
)

object HistoryLogic {
    const val MAX_ENTRIES = 50

    fun entryFrom(
        devices: List<LanDevice>,
        card: CardPageStatus?,
        atMillis: Long
    ): HistoryEntry = HistoryEntry(
        atMillis = atMillis,
        deviceCount = devices.size,
        connectedCount = devices.count { it.active == true },
        deviceNames = devices.mapNotNull { it.name },
        downstreamRate = card?.line?.downstreamRate,
        upstreamRate = card?.line?.upstreamRate,
        lineStatus = card?.line?.status
    )

    /** Newest first, capped. */
    fun append(existing: List<HistoryEntry>, entry: HistoryEntry): List<HistoryEntry> =
        (listOf(entry) + existing).take(MAX_ENTRIES)

    fun toJson(entries: List<HistoryEntry>): String {
        val arr = JSONArray()
        for (e in entries) {
            arr.put(
                JSONObject()
                    .put("at", e.atMillis)
                    .put("deviceCount", e.deviceCount)
                    .put("connectedCount", e.connectedCount)
                    .put("names", JSONArray(e.deviceNames))
                    .put("down", e.downstreamRate ?: JSONObject.NULL)
                    .put("up", e.upstreamRate ?: JSONObject.NULL)
                    .put("lineStatus", e.lineStatus ?: JSONObject.NULL)
            )
        }
        return arr.toString()
    }

    fun fromJson(text: String): List<HistoryEntry> = try {
        val arr = JSONArray(text)
        (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { o ->
                val namesArr = o.optJSONArray("names") ?: JSONArray()
                HistoryEntry(
                    atMillis = o.optLong("at", 0L),
                    deviceCount = o.optInt("deviceCount", 0),
                    connectedCount = o.optInt("connectedCount", 0),
                    deviceNames = (0 until namesArr.length())
                        .mapNotNull { namesArr.optString(it).ifEmpty { null } },
                    downstreamRate = if (o.isNull("down")) null
                    else o.optString("down").ifEmpty { null },
                    upstreamRate = if (o.isNull("up")) null
                    else o.optString("up").ifEmpty { null },
                    lineStatus = if (o.isNull("lineStatus")) null
                    else o.optString("lineStatus").ifEmpty { null }
                )
            }
        }
    } catch (e: Exception) {
        emptyList()
    }
}
