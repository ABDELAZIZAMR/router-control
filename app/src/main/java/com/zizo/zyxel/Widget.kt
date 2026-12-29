package com.zizo.zyxel

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.RemoteViews
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Home-screen widget: shows ONLY the last saved reading (device cache
 * + card cache) with its timestamp. It never connects to the router,
 * never polls (updatePeriodMillis=0), and invents nothing — with no
 * saved reading it says so. Tapping opens the app.
 */
class ZyxelWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(
        context: Context, manager: AppWidgetManager, ids: IntArray
    ) {
        for (id in ids) updateOne(context, manager, id)
    }

    companion object {
        /** Refresh all widget instances from the saved caches. */
        fun refresh(context: Context) {
            try {
                val manager = AppWidgetManager.getInstance(context)
                val ids = manager.getAppWidgetIds(
                    ComponentName(context, ZyxelWidgetProvider::class.java)
                )
                for (id in ids) updateOne(context, manager, id)
            } catch (e: Exception) {
                // Widget refresh must never break the app flow.
            }
        }

        private fun updateOne(
            context: Context, manager: AppWidgetManager, id: Int
        ) {
            val pkg = context.packageName
            val layoutId = context.resources.getIdentifier(
                "widget_zyxel", "layout", pkg
            )
            if (layoutId == 0) return
            val views = RemoteViews(pkg, layoutId)
            fun setText(name: String, text: String) {
                val viewId = context.resources.getIdentifier(name, "id", pkg)
                if (viewId != 0) views.setTextViewText(viewId, text)
            }
            val arabic = context.getSharedPreferences("zyxel_ui", Context.MODE_PRIVATE)
                .getBoolean("arabic", true)
            fun t(ar: String, en: String) = if (arabic) ar else en

            val summary = readSummary(context)
            setText("widget_title", t("راوتر Zyxel", "Zyxel Router"))
            if (summary == null) {
                setText(
                    "widget_body",
                    t(
                        "لا قراءة محفوظة بعد — افتح التطبيق واتصل بالراوتر.",
                        "No saved reading yet — open the app and connect."
                    )
                )
                setText("widget_time", t("غير متاح", "Unavailable"))
            } else {
                val line = summary.lineStatus ?: t("غير متاح", "Unavailable")
                setText(
                    "widget_body",
                    t(
                        "متصل: ${summary.connected}/${summary.total} — محجوب: ${summary.blocked}\nالخط: $line",
                        "Connected: ${summary.connected}/${summary.total} — Blocked: ${summary.blocked}\nLine: $line"
                    )
                )
                setText(
                    "widget_time",
                    t("آخر قراءة محفوظة: ", "Last saved reading: ") +
                        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
                            .format(Date(summary.savedAtMillis))
                )
            }
            val open = Intent(context, MainActivity::class.java)
            var flags = PendingIntent.FLAG_UPDATE_CURRENT
            if (Build.VERSION.SDK_INT >= 23) {
                flags = flags or PendingIntent.FLAG_IMMUTABLE
            }
            val pi = PendingIntent.getActivity(context, 0, open, flags)
            val rootId = context.resources.getIdentifier(
                "widget_root", "id", pkg
            )
            if (rootId != 0) views.setOnClickPendingIntent(rootId, pi)
            manager.updateAppWidget(id, views)
        }

        data class Summary(
            val savedAtMillis: Long, val total: Int,
            val connected: Int, val blocked: Int, val lineStatus: String?
        )

        /** Parses the saved caches only; null when nothing was saved. */
        fun readSummary(context: Context): Summary? {
            return try {
                val cacheFile = File(context.filesDir, "lanhosts_cache.json")
                if (!cacheFile.exists()) return null
                val root = JSONObject(cacheFile.readText())
                val arr = root.optJSONArray("devices") ?: return null
                var connected = 0
                var blocked = 0
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (!o.isNull("active") && o.optBoolean("active")) connected++
                    if (!o.isNull("internetBlocked") &&
                        o.optBoolean("internetBlocked")) blocked++
                }
                var lineStatus: String? = null
                val cardFile = File(context.filesDir, "cardpage_cache.json")
                if (cardFile.exists()) {
                    val card = CardPageParser.fromJson(cardFile.readText())
                    lineStatus = card?.second?.line?.status
                }
                Summary(
                    savedAtMillis = root.optLong("savedAt", 0L),
                    total = arr.length(), connected = connected,
                    blocked = blocked, lineStatus = lineStatus
                )
            } catch (e: Exception) {
                null
            }
        }
    }
}
