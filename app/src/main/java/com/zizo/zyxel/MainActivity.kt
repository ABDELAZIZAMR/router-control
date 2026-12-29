package com.zizo.zyxel

import android.app.Activity
import android.app.Dialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.net.TrafficStats
import android.net.Uri
import android.os.SystemClock
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.CheckBox
import android.widget.HorizontalScrollView
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Final app: login + full devices + Learn Mode + blocking that stays
 * LOCKED until a real Learn Mode recording from the user's router is
 * explicitly approved + line/Wi-Fi/router screens + CSV/PDF export +
 * local history. Blocking replays only that recorded request (see
 * BlockingLogic), never an invented endpoint, and success is claimed
 * only after re-reading lanhosts and verifying
 * Internet_Blocking_Enable changed for the target only.
 *
 * UI/UX pass: one design system (dark turquoise/yellow, rounded
 * cards, code-drawn icons, bottom navigation, collapsible device
 * details, summary-first cards, designed empty/error/loading
 * states). No logic, endpoint, blocking, verification or
 * secret-redaction rule changed. Arabic (RTL) by default with a full
 * English toggle. Manual refresh only; no polling, no periodic
 * re-login. Missing router fields show «غير متاح» quietly.
 */
class MainActivity : Activity() {

    private lateinit var credentialStore: CredentialStore
    private lateinit var cache: DeviceCache
    private lateinit var learnStore: LearnModeStore
    private lateinit var blockStore: BlockTemplateStore
    private lateinit var usageStore: UsageTemplateStore
    private lateinit var cardCache: CardCache
    private lateinit var historyStore: HistoryStore
    private lateinit var controlsStore: ControlsStore
    private lateinit var localStore: LocalFeaturesStore
    private var lastCard: CardPageStatus? = null
    private var lastCardAt = 0L
    private var lastCardLive = false
    private var lastDevices: List<LanDevice> = emptyList()
    private var lastLive = false
    private var lastSavedAt = 0L
    private var client: ZyxelClient? = null
    /** ui8: this session's login, memory only (never disk/log), so
     *  Learn Mode can return to the app session even when the user
     *  did not tick "save credentials". Cleared on explicit logout. */
    private var sessionCreds: SavedCredentials? = null
    private var arabic = true
    private var autoLoginAttempted = false
    private var busy = false
    private var lastRouterCounters: List<CounterReading> = emptyList()
    private var lastRouterCountersAt = 0L
    private var routerCountersError: String? = null
    private var blockMessage: String? = null
    private var blockMessageError = false
    private var undoMac: String? = null
    private var undoName: String? = null
    private var undoToBlocked: Boolean? = null
    /** MACs whose detail section the user expanded (UI state only). */
    private val expandedMacs = mutableSetOf<String>()
    // ui5 device list state (persisted locally; search is session-only).
    private var deviceQuery = ""
    private var deviceFilter = DeviceFilter.ALL
    private var deviceSort = DeviceSort.CONNECTED_FIRST
    /** Names of devices first seen in the latest manual read. */
    private var newDeviceAlert: List<String> = emptyList()

    // ---- design system -------------------------------------------------
    private val bg = Color.parseColor("#08181C")
    private val surface = Color.parseColor("#102E35")
    private val surface2 = Color.parseColor("#163A42")
    private val stroke = Color.parseColor("#24525B")
    private val turquoise = Color.parseColor("#1DE9D6")
    private val onTurquoise = Color.parseColor("#04282B")
    private val yellow = Color.parseColor("#FFD54F")
    private val onYellow = Color.parseColor("#2E2403")
    private val textMain = Color.parseColor("#F2FAF9")
    private val textDim = Color.parseColor("#AAC9C4")
    private val textMuted = Color.parseColor("#8FB3AE")
    private val danger = Color.parseColor("#FF9E94")
    private val dangerBg = Color.parseColor("#3A2023")
    private val warnBg = Color.parseColor("#38300F")
    private val okBg = Color.parseColor("#0C3833")
    private val grayBg = Color.parseColor("#22383D")

    private fun t(ar: String, en: String) = if (arabic) ar else en
    private fun unavailable() = t("غير متاح", "Unavailable")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = bg
        window.navigationBarColor = surface
        credentialStore = CredentialStore(this)
        cache = DeviceCache(this)
        learnStore = LearnModeStore(this)
        blockStore = BlockTemplateStore(this)
        usageStore = UsageTemplateStore(this)
        cardCache = CardCache(this)
        historyStore = HistoryStore(this)
        controlsStore = ControlsStore(this)
        localStore = LocalFeaturesStore(this)
        ScheduleAlarms.reschedule(this)
        cardCache.load()?.let { (at, status) ->
            lastCard = status; lastCardAt = at; lastCardLive = false
        }
        val uiPrefs = getSharedPreferences("zyxel_ui", MODE_PRIVATE)
        arabic = uiPrefs.getBoolean("arabic", true)
        deviceFilter = try {
            DeviceFilter.valueOf(uiPrefs.getString("deviceFilter", "ALL")!!)
        } catch (e: Exception) { DeviceFilter.ALL }
        deviceSort = try {
            DeviceSort.valueOf(
                uiPrefs.getString("deviceSort", "CONNECTED_FIRST")!!
            )
        } catch (e: Exception) { DeviceSort.CONNECTED_FIRST }
        showLogin()
        // Auto-login exactly once on open, only if credentials are saved.
        if (!autoLoginAttempted) {
            autoLoginAttempted = true
            credentialStore.load()?.let { connect(it.host, it.username, it.password, true) }
        }
    }

    // ---- login screen --------------------------------------------------

    private fun showLogin(error: String? = null) {
        val root = column()

        // Hero: code-drawn router badge + title + what this app does.
        val hero = gradientCard()
        val heroRow = hRow()
        heroRow.addView(iconBadge("router", turquoise, okBg, 56))
        val heroText = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = dp(12) }
        }
        heroText.addView(title(t("التحكم في راوتر Zyxel", "Zyxel Router Control")))
        heroText.addView(bodyText(t(
            "أجهزة وخط وواي فاي وراوتر وتصدير وسجل — الحظر مقفل حتى اعتماد تسجيل وضع التعلّم",
            "Devices, line, Wi-Fi, router, export & history — blocking locked until a Learn Mode recording is approved"
        ), textDim, 13.5f))
        heroRow.addView(heroText)
        hero.addView(heroRow)
        val featureRow = hRow()
        featureRow.addView(pill(
            t("أجهزة وخط", "Devices & line"), onTurquoise, turquoise
        ))
        featureRow.addView(pill(
            t("جدولة وحدود", "Schedules & limits"), onYellow, yellow
        ).apply {
            (layoutParams as LinearLayout.LayoutParams).marginStart = dp(6)
        })
        featureRow.addView(pill(
            t("بلا بيانات وهمية", "No fake data"), textDim, grayBg
        ).apply {
            (layoutParams as LinearLayout.LayoutParams).marginStart = dp(6)
        })
        hero.addView(featureRow)
        root.addView(hero)

        if (error != null) root.addView(banner(error, "alert", danger, dangerBg))

        val saved = credentialStore.load()
        val form = cardLayout()
        form.addView(sectionTitle(t("بيانات الدخول", "Login details")))
        val hostField = labeledInput(
            t("عنوان الراوتر", "Router address"),
            t("مثال: 192.168.1.1", "e.g. 192.168.1.1"),
            saved?.host ?: "192.168.1.1",
            InputType.TYPE_CLASS_TEXT
        )
        val userField = labeledInput(
            t("اسم المستخدم", "Username"),
            t("اسم مستخدم الراوتر", "Router username"),
            saved?.username ?: "",
            InputType.TYPE_CLASS_TEXT
        )
        val passField = labeledInput(
            t("كلمة المرور", "Password"),
            t("كلمة مرور الراوتر", "Router password"),
            "",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        )
        form.addView(hostField.layout)
        form.addView(userField.layout)
        form.addView(passField.layout)

        val remember = CheckBox(this).apply {
            text = t("حفظ بيانات الدخول مشفرة", "Save credentials (encrypted)")
            setTextColor(textMain)
            textSize = 15f
            isChecked = saved != null
            minimumHeight = dp(48)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        form.addView(remember)
        form.addView(bodyText(t(
            "الحفظ مشفر على هذا الموبايل فقط، ويفعّل الدخول التلقائي مرة واحدة عند فتح التطبيق.",
            "Stored encrypted on this phone only; enables one auto-login when the app opens."
        ), textMuted, 12.5f))
        root.addView(form)

        val status = statusText(null)
        val connectBtn = primaryButton(t("اتصال بالراوتر", "Connect to router"))
        connectBtn.setOnClickListener {
            val host = hostField.edit.text.toString().trim()
            val user = userField.edit.text.toString().trim()
            val pass = passField.edit.text.toString()
            var ok = true
            if (host.isEmpty()) {
                hostField.setError(t("اكتب عنوان الراوتر.", "Enter the router address."))
                ok = false
            } else hostField.setError(null)
            if (user.isEmpty()) {
                userField.setError(t("اكتب اسم المستخدم.", "Enter the username."))
                ok = false
            } else userField.setError(null)
            if (pass.isEmpty()) {
                passField.setError(t("اكتب كلمة المرور.", "Enter the password."))
                ok = false
            } else passField.setError(null)
            if (!ok) {
                status.text = t(
                    "املأ عنوان الراوتر واسم المستخدم وكلمة المرور.",
                    "Fill in router address, username and password."
                )
                status.setTextColor(danger)
                return@setOnClickListener
            }
            if (remember.isChecked) {
                credentialStore.save(SavedCredentials(host, user, pass))
            } else {
                credentialStore.clear()
            }
            connect(host, user, pass, false)
        }
        root.addView(connectBtn)
        root.addView(status)
        root.addView(languageButton { showLogin(error) })

        // Cached devices (labelled, with timestamp) so the screen is
        // never empty; these are last-known values, not live data.
        val cached = cache.load()
        if (cached != null) {
            root.addView(sectionTitle(cacheLabel(cached.savedAtMillis)))
            cached.devices.forEach { root.addView(deviceCard(it, interactive = false)) }
        } else {
            root.addView(emptyState(
                "devices",
                t("لا بيانات محفوظة بعد", "No saved data yet"),
                t(
                    "بعد أول اتصال ناجح ستظهر هنا آخر قراءة من الراوتر مع وقتها.",
                    "After the first successful connection, the last router reading will appear here with its time."
                )
            ))
        }
        setContent(root, null)
    }

    /**
     * After a successful MANUAL read: compare with the known-device
     * baseline (previous manual reads / saved cache). First read sets
     * the baseline silently. New MACs raise an in-app banner plus a
     * local notification. No polling is involved.
     */
    private fun noteDevicesRead(devices: List<LanDevice>) {
        var known = localStore.knownMacs()
        if (known.isEmpty()) {
            known = cache.load()?.let { KnownDevicesLogic.macSet(it.devices) }
                ?: emptySet()
        }
        val fresh = KnownDevicesLogic.newDevices(known, devices)
        localStore.saveKnownMacs(known + KnownDevicesLogic.macSet(devices))
        if (fresh.isNotEmpty()) {
            val meta = localStore.meta()
            newDeviceAlert = fresh.map {
                DeviceListLogic.displayName(it, meta) ?: it.mac ?: unavailable()
            }
            notifyNewDevices(newDeviceAlert)
            controlsStore.addLog(
                "جهاز جديد ظهر في قراءة يدوية: " +
                    newDeviceAlert.joinToString("، "), true
            )
        }
        ZyxelWidgetProvider.refresh(this)
    }

    private fun notifyNewDevices(names: List<String>) {
        try {
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission("android.permission.POST_NOTIFICATIONS") !=
                PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(
                    arrayOf("android.permission.POST_NOTIFICATIONS"), 4402
                )
                return // in-app banner still shows; no silent claim
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE)
                as NotificationManager
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        "zyxel_new_device",
                        t("أجهزة جديدة", "New devices"),
                        NotificationManager.IMPORTANCE_DEFAULT
                    )
                )
            }
            val builder = if (Build.VERSION.SDK_INT >= 26) {
                Notification.Builder(this, "zyxel_new_device")
            } else {
                @Suppress("DEPRECATION") Notification.Builder(this)
            }
            val notification = builder
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle(t(
                    "جهاز جديد على شبكتك", "New device on your network"
                ))
                .setContentText(names.joinToString("، "))
                .setAutoCancel(true)
                .build()
            nm.notify(4403, notification)
        } catch (e: Exception) {
            // Notification failure never breaks the read flow; the
            // in-app banner is the primary alert.
        }
    }

    private fun connect(host: String, user: String, pass: String, auto: Boolean) {
        if (busy) return
        busy = true
        showBusy(
            if (auto) t("جارٍ الدخول التلقائي…", "Auto-login…")
            else t("جارٍ الاتصال بالراوتر…", "Connecting to router…")
        )
        thread {
            try {
                val c = ZyxelClient(host)
                c.login(user, pass)
                val devices = c.readLanHosts()
                noteDevicesRead(devices)
                cache.save(devices)
                val card = try { c.readCardPageStatus() } catch (e: Exception) { null }
                if (card != null) cardCache.save(card)
                historyStore.record(
                    HistoryLogic.entryFrom(devices, card, System.currentTimeMillis())
                )
                runOnUiThread {
                    busy = false
                    client = c
                    sessionCreds = SavedCredentials(host, user, pass)
                    if (card != null) {
                        lastCard = card; lastCardLive = true
                        lastCardAt = System.currentTimeMillis()
                    }
                    showDevices(devices, live = true, savedAt = System.currentTimeMillis())
                }
            } catch (e: Exception) {
                runOnUiThread {
                    busy = false
                    client = null
                    showLogin(
                        t("فشل الاتصال: ", "Connection failed: ") +
                            (e.message ?: e.javaClass.simpleName)
                    )
                }
            }
        }
    }

    // ---- devices screen ------------------------------------------------

    private fun showDevices(devices: List<LanDevice>, live: Boolean, savedAt: Long) {
        lastDevices = devices; lastLive = live; lastSavedAt = savedAt
        val root = column()
        root.addView(header(
            "devices",
            t("الأجهزة", "Devices"),
            if (live) t("بيانات حقيقية من الراوتر الآن", "Live data from the router")
            else cacheLabel(savedAt),
            livePill(live, savedAt)
        ))

        // Home summary first: line state + sync, counts derived only
        // from the read devices, nearest schedule, last-read time.
        val connected = devices.count { it.active == true }
        val blocked = devices.count { it.internetBlocked == true }
        val meta = localStore.meta()
        val favourites = devices.count {
            DeviceListLogic.isFavourite(it, meta)
        }
        val summary = gradientCard()
        val line = lastCard?.line
        val lineUp = line?.status?.equals("Up", true) == true
        val lineRow = hRow()
        lineRow.addView(iconBadge(
            "line", if (lineUp) turquoise else textMuted,
            if (lineUp) okBg else grayBg, 44
        ))
        val lineCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = dp(10) }
        }
        lineCol.addView(TextView(this).apply {
            text = t("حالة الخط: ", "Line: ") + (line?.status ?: unavailable())
            setTextColor(if (line?.status == null) textMuted else textMain)
            textSize = 16.5f
            typeface = Typeface.DEFAULT_BOLD
        })
        lineCol.addView(bodyText(
            t("مزامنة ↓ ", "Sync ↓ ") + (line?.downstreamRate ?: unavailable()) +
                t("  ↑ ", "  ↑ ") + (line?.upstreamRate ?: unavailable()),
            textDim, 13f
        ))
        lineRow.addView(lineCol)
        lineRow.addView(pill(
            if (lineUp) "● " + t("شغال", "Up") else "○ " + (line?.status ?: unavailable()),
            if (lineUp) onTurquoise else textDim,
            if (lineUp) turquoise else grayBg
        ))
        summary.addView(lineRow)
        val statsRow = hRow()
        statsRow.addView(statCard(
            t("متصل الآن", "Connected"), "$connected", turquoise
        ))
        statsRow.addView(statCard(
            t("كل الأجهزة", "All devices"), "${devices.size}", textMain
        ))
        statsRow.addView(statCard(
            t("محجوب", "Blocked"), "$blocked",
            if (blocked > 0) yellow else textMain
        ))
        statsRow.addView(statCard(
            t("مفضلة ★", "Favourites ★"), "$favourites", yellow
        ))
        summary.addView(statsRow)
        val nearest = controlsStore.schedules().filter { it.enabled }
            .mapNotNull { rule ->
                ScheduleLogic.nextTransition(rule, System.currentTimeMillis())
                    ?.let { rule to it }
            }.minByOrNull { it.second.first }
        summary.addView(field(
            t("أقرب جدولة", "Nearest schedule"),
            nearest?.let { (rule, next) ->
                (rule.name ?: rule.mac) + " — " +
                    (if (next.second) t("حظر ", "block ")
                     else t("فك حظر ", "unblock ")) + formatTime(next.first)
            } ?: t("لا جدولة مفعّلة", "No enabled schedule")
        ))
        summary.addView(bodyText(
            t("آخر قراءة: ", "Last read: ") + formatTime(savedAt) +
                t(" — تحديث يدوي فقط، لا استطلاع مستمر.",
                  " — manual refresh only, no polling."),
            textMuted, 12.5f
        ))
        val status = statusText(null)
        val refreshBtn = primaryButton(t("⟳  تحديث من الراوتر", "⟳  Refresh from router"))
        refreshBtn.setOnClickListener {
            val c = client
            if (c == null || !c.isLoggedIn) {
                showLogin(t("انتهت الجلسة، سجّل الدخول تاني.", "Session ended, log in again."))
                return@setOnClickListener
            }
            if (busy) return@setOnClickListener
            busy = true
            refreshBtn.isEnabled = false
            refreshBtn.alpha = 0.55f
            refreshBtn.text = t("جارٍ القراءة من الراوتر…", "Reading from router…")
            status.text = t("جارٍ القراءة من الراوتر…", "Reading from router…")
            status.setTextColor(textDim)
            thread {
                try {
                    val fresh = c.readLanHosts()
                    noteDevicesRead(fresh)
                    cache.save(fresh)
                    val card = try { c.readCardPageStatus() } catch (e: Exception) { null }
                    if (card != null) cardCache.save(card)
                    historyStore.record(
                        HistoryLogic.entryFrom(fresh, card, System.currentTimeMillis())
                    )
                    runOnUiThread {
                        busy = false
                        if (card != null) {
                            lastCard = card; lastCardLive = true
                            lastCardAt = System.currentTimeMillis()
                        }
                        showDevices(fresh, live = true, savedAt = System.currentTimeMillis())
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        busy = false
                        refreshBtn.isEnabled = true
                        refreshBtn.alpha = 1f
                        refreshBtn.text = t("⟳  تحديث من الراوتر", "⟳  Refresh from router")
                        status.text = t("فشل التحديث: ", "Refresh failed: ") +
                            (e.message ?: e.javaClass.simpleName)
                        status.setTextColor(danger)
                    }
                }
            }
        }
        summary.addView(refreshBtn)
        summary.addView(status)
        root.addView(summary)

        val approved = blockStore.load()
        if (approved == null) {
            root.addView(banner(
                t(
                    "الحظر غير مفعّل: أكمل وضع التعلّم على راوترك أولًا",
                    "Blocking is not enabled: complete Learn Mode on your router first"
                ), "lock", yellow, warnBg
            ))
        } else {
            root.addView(banner(
                t(
                    "الحظر مفعّل بطلب مسجل معتمد من وضع التعلّم. كل عملية تُتحقق بإعادة القراءة من الراوتر.",
                    "Blocking enabled with an approved recorded Learn Mode request. Every action is verified by re-reading the router."
                ), "check", turquoise, okBg
            ))
        }
        blockMessage?.let { msg ->
            root.addView(banner(
                msg,
                if (blockMessageError) "alert" else "check",
                if (blockMessageError) danger else turquoise,
                if (blockMessageError) dangerBg else okBg
            ))
        }
        if (newDeviceAlert.isNotEmpty()) {
            root.addView(banner(
                t(
                    "جهاز جديد ظهر في آخر قراءة يدوية: " +
                        newDeviceAlert.joinToString("، ") +
                        ". لو ما تعرفوش، راجعه واحظره من بطاقته بعد اعتماد وضع التعلّم.",
                    "New device seen in the latest manual read: " +
                        newDeviceAlert.joinToString(", ") +
                        ". If you do not recognise it, review it and block it from its card after Learn Mode approval."
                ), "alert", yellow, warnBg
            ))
            val dismissBtn = ghostButton(t(
                "تمام، عرفته — إخفاء التنبيه", "Got it — dismiss alert"
            ))
            dismissBtn.setOnClickListener {
                newDeviceAlert = emptyList()
                showDevices(devices, live, savedAt)
            }
            root.addView(dismissBtn)
        }
        val uMac = undoMac; val uTo = undoToBlocked
        if (uMac != null && uTo != null) {
            val undoBtn = yellowButton(t(
                "تراجع فوري: " + (undoName ?: uMac) +
                    if (uTo) " — حظر" else " — فك الحظر",
                "Undo now: " + (undoName ?: uMac) +
                    if (uTo) " — block" else " — unblock"
            ))
            undoBtn.setOnClickListener {
                val dev = lastDevices.firstOrNull {
                    BlockingLogic.normalizeMac(it.mac) ==
                        BlockingLogic.normalizeMac(uMac)
                }
                if (dev != null) showBlockConfirm(dev, uTo, isUndo = true)
            }
            root.addView(undoBtn)
        }

        // Search + filter + sort (local view over this real read).
        root.addView(sectionTitle(t("الأجهزة", "Devices")))
        val searchField = labeledInput(
            t("بحث بالاسم أو الاسم المحلي أو IP أو MAC", "Search name, local name, IP or MAC"),
            t("اكتب للبحث…", "Type to search…"), deviceQuery,
            InputType.TYPE_CLASS_TEXT
        )
        root.addView(searchField.layout)
        val listHolder = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = if (arabic) View.LAYOUT_DIRECTION_RTL
            else View.LAYOUT_DIRECTION_LTR
        }
        fun renderList() {
            listHolder.removeAllViews()
            val scheduledMacs = controlsStore.schedules()
                .filter { it.enabled }
                .mapNotNull { BlockingLogic.normalizeMac(it.mac) }.toSet()
            val limitedMacs = controlsStore.quotas()
                .filter { it.enabled }
                .mapNotNull { BlockingLogic.normalizeMac(it.mac) }.toSet()
            val shown = DeviceListLogic.filterSort(
                devices, deviceQuery, deviceFilter, deviceSort,
                localStore.meta(), scheduledMacs, limitedMacs
            )
            listHolder.addView(bodyText(
                t(
                    "يُعرض ${shown.size} من ${devices.size} جهازًا في هذه القراءة.",
                    "Showing ${shown.size} of ${devices.size} devices in this read."
                ), textMuted, 12.5f
            ))
            if (devices.isEmpty()) {
                listHolder.addView(emptyState(
                    "devices",
                    t("الراوتر لم يرجع أي جهاز.", "Router returned no devices."),
                    t(
                        "جرّب «تحديث من الراوتر» بعد التأكد أنك على شبكة البيت.",
                        "Try “Refresh from router” after checking you are on the home network."
                    )
                ))
            } else if (shown.isEmpty()) {
                listHolder.addView(emptyState(
                    "devices",
                    t("لا جهاز يطابق البحث أو الفلتر.", "No device matches the search or filter."),
                    t(
                        "امسح البحث أو اختر فلتر «الكل».",
                        "Clear the search or choose the “All” filter."
                    )
                ))
            }
            shown.forEach {
                listHolder.addView(deviceCard(it, interactive = true))
            }
        }
        val filterLabels = listOf(
            DeviceFilter.ALL to t("الكل", "All"),
            DeviceFilter.CONNECTED to t("متصل", "Connected"),
            DeviceFilter.BLOCKED to t("محجوب", "Blocked"),
            DeviceFilter.FAVOURITES to t("★ مفضلة", "★ Favourites"),
            DeviceFilter.SCHEDULED to t("مجدول", "Scheduled"),
            DeviceFilter.LIMITED to t("محدود بجيجا", "GB-limited")
        )
        root.addView(chipRow(filterLabels.map { (value, label) ->
            chip(label, deviceFilter == value) {
                deviceFilter = value
                getSharedPreferences("zyxel_ui", MODE_PRIVATE).edit()
                    .putString("deviceFilter", value.name).apply()
                showDevices(devices, live, savedAt)
            }
        }))
        val sortLabels = listOf(
            DeviceSort.CONNECTED_FIRST to t("متصل أولًا", "Connected first"),
            DeviceSort.NAME to t("الاسم", "Name"),
            DeviceSort.SIGNAL to t("الإشارة", "Signal")
        )
        root.addView(bodyText(
            t("الترتيب:", "Sort:"), textDim, 13f
        ))
        root.addView(chipRow(sortLabels.map { (value, label) ->
            chip(label, deviceSort == value) {
                deviceSort = value
                getSharedPreferences("zyxel_ui", MODE_PRIVATE).edit()
                    .putString("deviceSort", value.name).apply()
                showDevices(devices, live, savedAt)
            }
        }))
        searchField.edit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(
                s: CharSequence?, a: Int, b: Int, c: Int
            ) { }
            override fun onTextChanged(
                s: CharSequence?, a: Int, b: Int, c: Int
            ) {
                deviceQuery = s?.toString() ?: ""
                renderList()
            }
            override fun afterTextChanged(s: Editable?) { }
        })
        renderList()
        root.addView(listHolder)

        root.addView(sectionTitle(t("تصدير وسجل", "Export & history")))
        val exportCsvBtn = secondaryButton(t("تصدير CSV ومشاركة", "Export CSV & share"))
        exportCsvBtn.setOnClickListener { exportAndShare(pdf = false) }
        root.addView(exportCsvBtn)
        val exportPdfBtn = secondaryButton(t("تصدير PDF ومشاركة", "Export PDF & share"))
        exportPdfBtn.setOnClickListener { exportAndShare(pdf = true) }
        root.addView(exportPdfBtn)
        val historyBtn = secondaryButton(t("السجل المحلي", "Local history"))
        historyBtn.setOnClickListener { showHistory() }
        root.addView(historyBtn)
        val logBtn = secondaryButton(t(
            "سجل التحكم وتصديره", "Control log & export"
        ))
        logBtn.setOnClickListener { showControlLog() }
        root.addView(logBtn)
        val toolsBtn = secondaryButton(t(
            "أدوات: نسخ احتياطي وودجت وتنبيهات",
            "Tools: backup, widget & alerts"
        ))
        toolsBtn.setOnClickListener { showTools() }
        root.addView(toolsBtn)

        val logoutBtn = secondaryButton(t("تسجيل الخروج", "Log out"))
        logoutBtn.setOnClickListener {
            client?.logout()
            client = null
            sessionCreds = null
            showLogin()
        }
        root.addView(logoutBtn)
        root.addView(languageButton { showDevices(devices, live, savedAt) })
        setContent(root, "devices")
    }

    private fun deviceCard(d: LanDevice, interactive: Boolean): View {
        val cardLayout = cardLayout()
        val isBlocked = d.internetBlocked == true
        val meta = localStore.meta()
        val macNormCard = BlockingLogic.normalizeMac(d.mac)
        val alias = macNormCard?.let { meta[it]?.alias }
        val favourite = DeviceListLogic.isFavourite(d, meta)
        // State accent bar: blocked=yellow, connected=turquoise,
        // offline/unknown=muted. Readable before any text.
        cardLayout.addView(View(this).apply {
            background = rounded(
                when {
                    isBlocked -> yellow
                    d.active == true -> turquoise
                    else -> grayBg
                }, 3, null
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(5)
            ).apply { setMargins(0, 0, 0, dp(10)) }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })

        // Header: icon, name, status pills (connected / offline /
        // blocked / unknown) — state readable at a glance.
        val headRow = hRow()
        val iconKind = when {
            isBlocked -> "lock"
            d.connectionType?.contains("ethernet", true) == true -> "ethernet"
            d.active == true -> "wifi"
            else -> "devices"
        }
        val iconColor = when {
            isBlocked -> yellow
            d.active == true -> turquoise
            else -> textMuted
        }
        headRow.addView(iconBadge(iconKind, iconColor, surface2, 48))
        val nameCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = dp(10) }
        }
        nameCol.addView(TextView(this).apply {
            text = (if (favourite) "★ " else "") +
                (alias ?: d.name ?: unavailable())
            setTextColor(
                if (alias == null && d.name == null) textMuted else textMain
            )
            textSize = 17.5f
            typeface = Typeface.DEFAULT_BOLD
        })
        if (alias != null) {
            nameCol.addView(bodyText(
                t("اسم محلي على الهاتف — في الراوتر: ", "Local phone name — on router: ") +
                    (d.name ?: unavailable()),
                textMuted, 12f
            ))
        }
        val pills = hRow()
        pills.addView(when (d.active) {
            true -> pill("● " + t("متصل", "Connected"), onTurquoise, turquoise)
            false -> pill("○ " + t("غير متصل", "Disconnected"), textDim, grayBg)
            null -> pill("● " + unavailable(), textMuted, grayBg)
        })
        if (isBlocked) {
            pills.addView(pill(
                "⛔ " + t("محجوب", "Blocked"), onYellow, yellow
            ).apply {
                (layoutParams as LinearLayout.LayoutParams).marginStart = dp(6)
            })
        }
        val hasSchedule = macNormCard != null && controlsStore.schedules()
            .any {
                it.enabled &&
                    BlockingLogic.normalizeMac(it.mac) == macNormCard
            }
        val hasQuota = macNormCard != null && controlsStore.quotas()
            .any {
                it.enabled &&
                    BlockingLogic.normalizeMac(it.mac) == macNormCard
            }
        if (hasSchedule) {
            pills.addView(pill(
                "◷ " + t("مجدول", "Scheduled"), onYellow, yellow
            ).apply {
                (layoutParams as LinearLayout.LayoutParams).marginStart = dp(6)
            })
        }
        if (hasQuota) {
            pills.addView(pill(
                "⬢ " + t("محدود بجيجا", "GB-limited"), onTurquoise, turquoise
            ).apply {
                (layoutParams as LinearLayout.LayoutParams).marginStart = dp(6)
            })
        }
        nameCol.addView(pills)
        headRow.addView(nameCol)
        if (interactive && macNormCard != null) {
            val favBtn = Button(this).apply {
                text = if (favourite) "★" else "☆"
                isAllCaps = false
                setTextColor(if (favourite) yellow else textDim)
                textSize = 22f
                background = rounded(surface2, 14, stroke)
                minimumWidth = dp(52)
                minimumHeight = dp(52)
                contentDescription = if (favourite)
                    t("إزالة من المفضلة المحلية", "Remove from local favourites")
                else t("إضافة للمفضلة المحلية", "Add to local favourites")
                layoutParams = LinearLayout.LayoutParams(dp(52), dp(52))
                    .apply { marginStart = dp(8) }
                setOnClickListener {
                    localStore.setFavourite(macNormCard, !favourite)
                    showDevices(lastDevices, lastLive, lastSavedAt)
                }
            }
            headRow.addView(favBtn)
        }
        cardLayout.addView(headRow)

        // Primary info first; everything else collapses below.
        cardLayout.addView(field(t("الآي بي", "IP"), d.ip, mono = true))
        cardLayout.addView(field("MAC", d.mac, mono = true))
        cardLayout.addView(field(t("نوع الاتصال", "Connection"), d.connectionType))
        val signalRow = hRow()
        signalRow.setPadding(0, dp(5), 0, dp(5))
        signalRow.addView(bodyText(
            t("الإشارة", "Signal"), textDim, 13.5f
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        })
        val bars = DeviceListLogic.signalBars(d)
        if (bars != null) {
            signalRow.addView(SignalBarsView(this, bars, turquoise).apply {
                layoutParams = LinearLayout.LayoutParams(dp(54), dp(22))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
        }
        signalRow.addView(TextView(this).apply {
            text = d.signal ?: d.rssi ?: unavailable()
            setTextColor(
                if (d.signal == null && d.rssi == null) textMuted else textMain
            )
            textSize = 14.5f
            gravity = if (arabic) Gravity.LEFT else Gravity.RIGHT
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(10) }
        })
        signalRow.contentDescription = t("الإشارة: ", "Signal: ") +
            (d.signal ?: d.rssi ?: unavailable())
        cardLayout.addView(signalRow)

        val details = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        details.addView(field(t("اسم المضيف", "Host name"), d.hostName))
        details.addView(field(t("اسم الجهاز", "Device name"), d.deviceName))
        details.addView(field("RSSI", d.rssi))
        details.addView(field("SNR", d.snr))
        details.addView(field(t("سرعة الرابط", "Link rate"), d.linkRate))
        details.addView(field(t("حالة الواي فاي", "Wi-Fi status"), d.wifiStatus))
        details.addView(field(t("مصدر العنوان", "Address source"), d.addressSource))
        details.addView(
            field(t("وقت الإيجار المتبقي", "Lease time remaining"), d.leaseTimeRemaining)
        )
        details.addView(field(t("واجهة الطبقة 1", "Layer1 interface"), d.layer1Interface))
        details.addView(field(t("واجهة الطبقة 3", "Layer3 interface"), d.layer3Interface))
        details.addView(field("VendorClassID", d.vendorClassId))
        details.addView(
            field(
                t("حجب الإنترنت", "Internet blocked"),
                when (d.internetBlocked) {
                    true -> t("محجوب", "Blocked")
                    false -> t("غير محجوب", "Not blocked")
                    null -> null
                }
            )
        )
        val macKey = d.mac ?: d.name ?: ""
        val expandBtn = ghostButton("")
        fun renderExpand() {
            val open = macKey in expandedMacs
            details.visibility = if (open) View.VISIBLE else View.GONE
            expandBtn.text = if (open)
                t("إخفاء التفاصيل  ⌃", "Hide details  ⌃")
            else t("كل التفاصيل  ⌄", "All details  ⌄")
            expandBtn.contentDescription = expandBtn.text
        }
        expandBtn.setOnClickListener {
            if (macKey in expandedMacs) expandedMacs.remove(macKey)
            else expandedMacs.add(macKey)
            renderExpand()
        }
        renderExpand()
        cardLayout.addView(expandBtn)
        cardLayout.addView(details)

        if (interactive) {
            val desired = d.internetBlocked != true
            val approved = blockStore.load()
            val self = BlockingLogic.selfCheck(d, ownMacs(), ownIps())
            val lockReason = when {
                approved == null -> t(
                    "الحظر غير مفعّل: أكمل وضع التعلّم على راوترك أولًا",
                    "Blocking is not enabled: complete Learn Mode on your router first"
                )
                d.mac.isNullOrBlank() -> t(
                    "الحظر مقفل لهذا الجهاز: الراوتر لم يرجع MAC له.",
                    "Blocking locked for this device: the router returned no MAC for it."
                )
                self == BlockingLogic.SelfCheck.SELF -> t(
                    "ممنوع: هذا هو الجهاز الذي يعمل عليه التطبيق، ولا يمكن حظره.",
                    "Forbidden: this is the device the app is running on; it cannot be blocked."
                )
                client == null || client?.isLoggedIn != true -> t(
                    "الحظر مقفل: سجّل الدخول أولًا.",
                    "Blocking locked: log in first."
                )
                else -> null
            }
            val blockBtn = if (desired)
                yellowButton(t("حظر هذا الجهاز", "Block this device"))
            else primaryButton(t("فك حظر هذا الجهاز", "Unblock this device"))
            if (lockReason != null) {
                blockBtn.isEnabled = false
                blockBtn.alpha = 0.45f
                blockBtn.text = "🔒 " + blockBtn.text
                cardLayout.addView(blockBtn)
                cardLayout.addView(banner(lockReason, "lock", yellow, warnBg))
            } else {
                blockBtn.setOnClickListener { showBlockConfirm(d, desired, isUndo = false) }
                cardLayout.addView(blockBtn)
            }
            // Schedule / GB quota / speed limit for this device.
            val macNorm = BlockingLogic.normalizeMac(d.mac)
            val sched = macNorm?.let { m ->
                controlsStore.schedules().firstOrNull {
                    BlockingLogic.normalizeMac(it.mac) == m && it.enabled
                }
            }
            if (sched != null) {
                val next = ScheduleLogic.nextTransition(sched, System.currentTimeMillis())
                cardLayout.addView(bodyText(t(
                    "جدولة حظر: ${ScheduleLogic.formatTime(sched.blockStartMin)}–${ScheduleLogic.formatTime(sched.blockEndMin)}" +
                        (next?.let {
                            " — القادم: " + (if (it.second) "حظر " else "فك حظر ") +
                                formatTime(it.first)
                        } ?: ""),
                    "Block schedule: ${ScheduleLogic.formatTime(sched.blockStartMin)}–${ScheduleLogic.formatTime(sched.blockEndMin)}" +
                        (next?.let {
                            " — next: " + (if (it.second) "block " else "unblock ") +
                                formatTime(it.first)
                        } ?: "")
                ), yellow, 13f))
            }
            val quota = macNorm?.let { m ->
                controlsStore.quotas().firstOrNull {
                    BlockingLogic.normalizeMac(it.mac) == m && it.enabled
                }
            }
            if (quota != null) {
                cardLayout.addView(bodyText(t(
                    "حد استهلاك: ${UsageLogic.formatBytes(quota.limitBytes)}",
                    "Usage limit: ${UsageLogic.formatBytes(quota.limitBytes)}"
                ), yellow, 13f))
            }
            val controlsBtn = secondaryButton(t(
                "جدولة وقت وحد جيجا وسرعة الفيديو",
                "Schedule, GB limit & video speed"
            ))
            controlsBtn.setOnClickListener { showDeviceControls(d) }
            cardLayout.addView(controlsBtn)
        }
        return cardLayout
    }

    // ---- per-device controls: schedule / quota / QoS -------------------

    private fun showDeviceControls(d: LanDevice, message: String? = null, messageError: Boolean = false) {
        val root = column()
        root.addView(header(
            "history",
            t("تحكم الجهاز", "Device controls"),
            (d.name ?: unavailable()) + " — " + (d.mac ?: unavailable()),
            null
        ))
        if (message != null) root.addView(banner(
            message, if (messageError) "alert" else "check",
            if (messageError) danger else turquoise,
            if (messageError) dangerBg else okBg
        ))
        val macNorm = BlockingLogic.normalizeMac(d.mac)
        val self = BlockingLogic.selfCheck(d, ownMacs(), ownIps())
        val isSelf = self == BlockingLogic.SelfCheck.SELF

        // Local alias + favourite (phone only, labelled as such).
        val aliasCard = cardLayout()
        aliasCard.addView(sectionTitle(t(
            "اسم محلي ومفضلة (على الهاتف فقط)",
            "Local name & favourite (phone only)"
        )))
        aliasCard.addView(bodyText(t(
            "الاسم المستعار والمفضلة محفوظان على هذا الهاتف فقط وموسومان «محلي» في القائمة؛ لا يغيران اسم الجهاز في الراوتر ولا يُرسلان له.",
            "The alias and favourite are stored on this phone only and labelled “local” in the list; they never change the router name and are never sent to it."
        ), textMuted, 12.5f))
        val currentMeta = macNorm?.let { localStore.meta()[it] }
        val aliasField = labeledInput(
            t("اسم مستعار محلي", "Local alias"),
            t("مثال: موبايل زيزو", "e.g. Zizo phone"),
            currentMeta?.alias ?: "", InputType.TYPE_CLASS_TEXT
        )
        aliasCard.addView(aliasField.layout)
        val favCheck = CheckBox(this).apply {
            text = t("★ جهاز مفضل (محلي)", "★ Favourite device (local)")
            setTextColor(textMain); textSize = 15f; minimumHeight = dp(48)
            isChecked = currentMeta?.favourite == true
        }
        aliasCard.addView(favCheck)
        val saveAliasBtn = primaryButton(t(
            "حفظ الاسم المحلي والمفضلة", "Save local name & favourite"
        ))
        if (macNorm == null) {
            saveAliasBtn.isEnabled = false; saveAliasBtn.alpha = 0.45f
            aliasCard.addView(saveAliasBtn)
            aliasCard.addView(banner(t(
                "مقفل: الراوتر لم يرجع MAC لهذا الجهاز، فلا يمكن ربط اسم محلي به.",
                "Locked: the router returned no MAC for this device, so no local name can be attached."
            ), "lock", yellow, warnBg))
        } else {
            saveAliasBtn.setOnClickListener {
                localStore.setAlias(macNorm, aliasField.edit.text.toString())
                localStore.setFavourite(macNorm, favCheck.isChecked)
                showDeviceControls(d, t(
                    "اتحفظ الاسم المحلي والمفضلة على الهاتف فقط.",
                    "Local name and favourite saved on this phone only."
                ))
            }
            aliasCard.addView(saveAliasBtn)
        }
        root.addView(aliasCard)

        // Block / unblock (same confirmation + verification + undo).
        val blockCard = cardLayout()
        blockCard.addView(sectionTitle(t("الحظر وفك الحظر", "Block & unblock")))
        blockCard.addView(field(
            t("الحالة الحالية في الراوتر", "Current router state"),
            when (d.internetBlocked) {
                true -> t("محجوب", "Blocked")
                false -> t("غير محجوب", "Not blocked")
                null -> null
            }
        ))
        val desired = d.internetBlocked != true
        val approved = blockStore.load()
        val blockBtn = if (desired)
            yellowButton(t("حظر هذا الجهاز", "Block this device"))
        else primaryButton(t("فك حظر هذا الجهاز", "Unblock this device"))
        val blockLock = when {
            approved == null -> t(
                "الحظر وفكه غير مفعّلين: أكمل وضع التعلّم واعتمد طلب الحظر المسجل أولًا.",
                "Blocking/unblocking not enabled: complete Learn Mode and approve the recorded blocking request first."
            )
            macNorm == null -> t(
                "مقفل: الراوتر لم يرجع MAC لهذا الجهاز.",
                "Locked: the router returned no MAC for this device."
            )
            isSelf && desired -> t(
                "ممنوع: هذا هو الجهاز الذي يعمل عليه التطبيق، ولا يمكن حظره.",
                "Forbidden: this is the device the app is running on; it cannot be blocked."
            )
            client == null || client?.isLoggedIn != true -> t(
                "مقفل: سجّل الدخول أولًا.", "Locked: log in first."
            )
            else -> null
        }
        if (blockLock != null) {
            blockBtn.isEnabled = false; blockBtn.alpha = 0.45f
            blockBtn.text = "🔒 " + blockBtn.text
            blockCard.addView(blockBtn)
            blockCard.addView(banner(blockLock, "lock", yellow, warnBg))
        } else {
            blockBtn.setOnClickListener { showBlockConfirm(d, desired, isUndo = false) }
            blockCard.addView(blockBtn)
        }
        root.addView(blockCard)

        // Schedule.
        val schedCard = cardLayout()
        schedCard.addView(sectionTitle(t(
            "جدولة وقت الحظر", "Block schedule"
        )))
        schedCard.addView(bodyText(t(
            "يُحظر الجهاز من وقت البداية ويُفك حظره عند وقت النهاية في الأيام المختارة. التنفيذ محلي من هذا الهاتف: لازم الهاتف يكون شغالًا ومتصلًا بشبكة البيت وقت الجدولة، وقد يتأخر التنفيذ دقائق بسبب توفير البطارية. كل تنفيذ يتحقق بإعادة القراءة، والفشل يظهر صريحًا في السجل تحت.",
            "The device is blocked at the start time and unblocked at the end time on the chosen days. Execution is local from this phone: the phone must be on and on the home network at the scheduled time, and battery saving may delay it by minutes. Every run is verified by re-reading; failures appear explicitly in the log below."
        ), textMuted, 12.5f))
        val existingSched = macNorm?.let { m ->
            controlsStore.schedules().firstOrNull {
                BlockingLogic.normalizeMac(it.mac) == m
            }
        }
        if (existingSched != null && existingSched.enabled) {
            val next = ScheduleLogic.nextTransition(
                existingSched, System.currentTimeMillis()
            )
            schedCard.addView(field(
                t("الجدولة الحالية", "Current schedule"),
                "${ScheduleLogic.formatTime(existingSched.blockStartMin)}–" +
                    ScheduleLogic.formatTime(existingSched.blockEndMin)
            ))
            schedCard.addView(field(
                t("الحالة القادمة", "Next transition"),
                next?.let {
                    (if (it.second) t("حظر ", "Block ") else t("فك حظر ", "Unblock ")) +
                        formatTime(it.first)
                }
            ))
        }
        schedCard.addView(bodyText(
            t("بروفايلات جاهزة (تملأ الجدولة وتحفظها؛ التنفيذ بطلب الحظر المعتمد فقط):",
              "Ready profiles (fill & save the schedule; execution only via the approved blocking request):"),
            textDim, 13f
        ))
        for (profile in ProfileLogic.scheduleProfiles) {
            val pBtn = secondaryButton(
                if (arabic) profile.labelAr else profile.labelEn
            )
            if (macNorm == null || isSelf) {
                pBtn.isEnabled = false; pBtn.alpha = 0.45f
            } else {
                pBtn.setOnClickListener {
                    val rule = ProfileLogic.scheduleRuleFor(
                        profile, macNorm, d.name
                    )
                    if (rule == null) {
                        showDeviceControls(d, t(
                            "فشل: بروفايل غير صالح لهذا الجهاز.",
                            "Failed: profile is not valid for this device."
                        ), messageError = true)
                    } else {
                        controlsStore.saveSchedules(
                            controlsStore.schedules().filter {
                                BlockingLogic.normalizeMac(it.mac) != macNorm
                            } + rule
                        )
                        ScheduleAlarms.reschedule(this)
                        controlsStore.addLog(
                            "جدولة: اتحفظ بروفايل «" +
                                (if (arabic) profile.labelAr else profile.labelEn) +
                                "» لجهاز ${d.name ?: macNorm}.", true
                        )
                        val next = ScheduleLogic.nextTransition(
                            rule, System.currentTimeMillis()
                        )
                        showDeviceControls(d, t(
                            "اتحفظ بروفايل الجدولة. الحالة القادمة: " +
                                (next?.let {
                                    (if (it.second) "حظر " else "فك حظر ") +
                                        formatTime(it.first)
                                } ?: unavailable()) +
                                ". التنفيذ يحتاج الهاتف شغالًا ومتصلًا بشبكة البيت وطلب حظر معتمدًا.",
                            "Schedule profile saved. Next: " +
                                (next?.let {
                                    (if (it.second) "block " else "unblock ") +
                                        formatTime(it.first)
                                } ?: unavailable()) +
                                ". Execution needs the phone on, on the home network, and an approved blocking request."
                        ))
                    }
                }
            }
            schedCard.addView(pBtn)
        }
        val startField = labeledInput(
            t("بداية الحظر (HH:MM)", "Block start (HH:MM)"), "22:00",
            existingSched?.let { ScheduleLogic.formatTime(it.blockStartMin) } ?: "22:00",
            InputType.TYPE_CLASS_TEXT
        )
        val endField = labeledInput(
            t("نهاية الحظر / فك الحظر (HH:MM)", "Block end / unblock (HH:MM)"), "07:00",
            existingSched?.let { ScheduleLogic.formatTime(it.blockEndMin) } ?: "07:00",
            InputType.TYPE_CLASS_TEXT
        )
        schedCard.addView(startField.layout)
        schedCard.addView(endField.layout)
        val dayNamesAr = listOf("الأحد", "الاثنين", "الثلاثاء", "الأربعاء", "الخميس", "الجمعة", "السبت")
        val dayNamesEn = listOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")
        val dayChecks = (0..6).map { i ->
            CheckBox(this).apply {
                text = if (arabic) dayNamesAr[i] else dayNamesEn[i]
                setTextColor(textMain); textSize = 14f; minimumHeight = dp(48)
                isChecked = existingSched?.let {
                    (it.daysMask and (1 shl i)) != 0
                } ?: true
            }
        }
        dayChecks.forEach { schedCard.addView(it) }
        val schedStatus = statusText(null)
        val saveSchedBtn = primaryButton(t("حفظ الجدولة وتفعيلها", "Save & enable schedule"))
        if (macNorm == null || isSelf) {
            saveSchedBtn.isEnabled = false; saveSchedBtn.alpha = 0.45f
            schedCard.addView(saveSchedBtn)
            schedCard.addView(banner(
                if (isSelf) t(
                    "ممنوع: لا جدولة حظر للهاتف الذي يعمل عليه التطبيق.",
                    "Forbidden: no block schedule for the phone running the app."
                ) else t(
                    "مقفل: الراوتر لم يرجع MAC لهذا الجهاز.",
                    "Locked: the router returned no MAC for this device."
                ), "lock", yellow, warnBg
            ))
        } else {
            saveSchedBtn.setOnClickListener {
                val start = ScheduleLogic.parseTime(startField.edit.text.toString())
                val end = ScheduleLogic.parseTime(endField.edit.text.toString())
                var mask = 0
                dayChecks.forEachIndexed { i, cb -> if (cb.isChecked) mask = mask or (1 shl i) }
                val rule = ScheduleRule(macNorm, d.name, start ?: -1, end ?: -1, mask, true)
                if (start == null || end == null || !ScheduleLogic.isValid(rule)) {
                    schedStatus.text = t(
                        "فشل: اكتب وقتين صحيحين مختلفين بصيغة HH:MM واختر يومًا واحدًا على الأقل.",
                        "Failed: enter two different valid HH:MM times and pick at least one day."
                    )
                    schedStatus.setTextColor(danger)
                    return@setOnClickListener
                }
                val rules = controlsStore.schedules().filter {
                    BlockingLogic.normalizeMac(it.mac) != macNorm
                } + rule
                controlsStore.saveSchedules(rules)
                ScheduleAlarms.reschedule(this)
                controlsStore.addLog(
                    "جدولة: اتحفظت جدولة ${d.name ?: macNorm} " +
                        "${ScheduleLogic.formatTime(rule.blockStartMin)}–" +
                        ScheduleLogic.formatTime(rule.blockEndMin) + ".", true
                )
                val next = ScheduleLogic.nextTransition(rule, System.currentTimeMillis())
                showDeviceControls(d, t(
                    "اتحفظت الجدولة. الحالة القادمة: " + (next?.let {
                        (if (it.second) "حظر " else "فك حظر ") + formatTime(it.first)
                    } ?: unavailable()) +
                        ". التنفيذ يحتاج الهاتف شغالًا ومتصلًا بشبكة البيت، وبيانات دخول محفوظة، وطلب حظر معتمد من وضع التعلّم.",
                    "Schedule saved. Next: " + (next?.let {
                        (if (it.second) "block " else "unblock ") + formatTime(it.first)
                    } ?: unavailable()) +
                        ". Execution needs the phone on, on the home network, saved credentials, and an approved Learn Mode blocking request."
                ))
            }
            schedCard.addView(saveSchedBtn)
        }
        if (existingSched != null) {
            val delSchedBtn = secondaryButton(t("حذف الجدولة", "Delete schedule"))
            delSchedBtn.setOnClickListener {
                controlsStore.saveSchedules(controlsStore.schedules().filter {
                    BlockingLogic.normalizeMac(it.mac) != macNorm
                })
                ScheduleAlarms.reschedule(this)
                controlsStore.addLog(
                    "جدولة: اتحذفت جدولة ${d.name ?: macNorm}.", true
                )
                showDeviceControls(d, t("اتحذفت الجدولة.", "Schedule deleted."))
            }
            schedCard.addView(delSchedBtn)
        }
        schedCard.addView(schedStatus)
        root.addView(schedCard)

        // GB quota.
        val quotaCard = cardLayout()
        quotaCard.addView(sectionTitle(t(
            "حد استهلاك بالجيجابايت", "GB usage limit"
        )))
        val countersPair = controlsStore.deviceCounters()
        val deviceCounter = macNorm?.let { countersPair?.second?.get(it) }
        val existingQuota = macNorm?.let { m ->
            controlsStore.quotas().firstOrNull {
                BlockingLogic.normalizeMac(it.mac) == m
            }
        }
        if (isSelf) {
            quotaCard.addView(banner(t(
                "هذا هاتف التطبيق: الحد هنا يعتمد على استهلاك أندرويد الحقيقي لهذا الهاتف فقط منذ آخر تشغيل، ويظهر تجاوزه فقط — لا يُحظر الهاتف أبدًا.",
                "This is the app phone: its limit uses Android's real usage for this phone only since last boot, and only shows when exceeded — the phone is never blocked."
            ), "history", turquoise, okBg))
        } else if (deviceCounter == null) {
            quotaCard.addView(banner(t(
                "غير متاح: الراوتر لا يوفر عدّادات لكل جهاز في آخر قراءة معتمدة، فحد الجيجا معطّل ولا يوجد أي تقدير. من وضع التعلّم افتح صفحة إحصائيات واعتمد طلب عدّادات يرجع عدّادات لكل جهاز، ثم اقرأ العدّادات من قسم الاستهلاك.",
                "Unavailable: the router provides no per-device counters in the last approved read, so the GB limit is disabled with no estimation. In Learn Mode open a statistics page, approve a counter request that returns per-device counters, then read counters in the usage section."
            ), "lock", yellow, warnBg))
        } else {
            quotaCard.addView(field(
                t("عدّاد الجهاز الحالي (من الراوتر)", "Current device counter (router)"),
                UsageLogic.formatBytes(deviceCounter) + " (" + deviceCounter + ")" +
                    " — " + formatTime(countersPair!!.first),
                mono = true
            ))
        }
        if (existingQuota != null && existingQuota.enabled) {
            val state = QuotaLogic.evaluate(
                existingQuota,
                if (isSelf) phoneTotalBytes() else deviceCounter
            )
            quotaCard.addView(field(
                t("الحد الحالي", "Current limit"),
                UsageLogic.formatBytes(existingQuota.limitBytes)
            ))
            quotaCard.addView(field(
                t("المستهلك منذ ضبط الحد", "Used since limit was set"),
                when (state) {
                    is QuotaState.Within ->
                        UsageLogic.formatBytes(state.usedBytes) + t(
                            " — باقي ", " — remaining "
                        ) + UsageLogic.formatBytes(state.remainingBytes)
                    is QuotaState.Exceeded ->
                        UsageLogic.formatBytes(state.usedBytes) + t(
                            " — تجاوز الحد", " — limit exceeded"
                        )
                    QuotaState.Unavailable -> null
                }
            ))
        }
        val gbField = labeledInput(
            t("الحد بالجيجابايت (GB)", "Limit in gigabytes (GB)"), "10",
            existingQuota?.let {
                String.format(
                    java.util.Locale.US, "%.2f",
                    it.limitBytes / (1024.0 * 1024.0 * 1024.0)
                )
            } ?: "",
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        )
        quotaCard.addView(gbField.layout)
        val quotaStatus = statusText(null)
        val saveQuotaBtn = primaryButton(t(
            "حفظ حد الجيجا من القراءة الحالية",
            "Save GB limit from current reading"
        ))
        val quotaBaseline = if (isSelf) phoneTotalBytes() else deviceCounter
        if (macNorm == null || quotaBaseline == null) {
            saveQuotaBtn.isEnabled = false; saveQuotaBtn.alpha = 0.45f
            quotaCard.addView(saveQuotaBtn)
        } else {
            saveQuotaBtn.setOnClickListener {
                val gb = gbField.edit.text.toString().trim().toDoubleOrNull()
                val limit = gb?.let { QuotaLogic.gbToBytes(it) }
                if (limit == null) {
                    quotaStatus.text = t(
                        "فشل: اكتب عدد جيجابايت أكبر من صفر.",
                        "Failed: enter a GB amount greater than zero."
                    )
                    quotaStatus.setTextColor(danger)
                    return@setOnClickListener
                }
                val rule = QuotaRule(
                    macNorm, d.name, limit, true,
                    quotaBaseline, System.currentTimeMillis()
                )
                controlsStore.saveQuotas(controlsStore.quotas().filter {
                    BlockingLogic.normalizeMac(it.mac) != macNorm
                } + rule)
                controlsStore.addLog(
                    "حد جيجا: اتحفظ حد ${UsageLogic.formatBytes(limit)} " +
                        "لجهاز ${d.name ?: macNorm} من قراءة حقيقية.", true
                )
                showDeviceControls(d, t(
                    "اتحفظ حد ${UsageLogic.formatBytes(limit)} من قراءة حقيقية الآن. الفحص يدوي بزر «افحص الحد الآن» أو عند قراءة العدّادات — لا استطلاع مستمر للراوتر.",
                    "Limit ${UsageLogic.formatBytes(limit)} saved from a real reading now. Checking is manual via “Check limit now” or when counters are read — no continuous router polling."
                ))
            }
            quotaCard.addView(saveQuotaBtn)
        }
        if (existingQuota != null && existingQuota.enabled && !isSelf) {
            val checkBtn = yellowButton(t(
                "افحص الحد الآن واحظر إن تجاوزه",
                "Check limit now, block if exceeded"
            ))
            checkBtn.setOnClickListener { checkQuotaAndBlock(d, existingQuota) }
            quotaCard.addView(checkBtn)
        }
        if (existingQuota != null) {
            val delQuotaBtn = secondaryButton(t("حذف حد الجيجا", "Delete GB limit"))
            delQuotaBtn.setOnClickListener {
                controlsStore.saveQuotas(controlsStore.quotas().filter {
                    BlockingLogic.normalizeMac(it.mac) != macNorm
                })
                controlsStore.addLog(
                    "حد جيجا: اتحذف حد ${d.name ?: macNorm}.", true
                )
                showDeviceControls(d, t("اتحذف حد الجيجا.", "GB limit deleted."))
            }
            quotaCard.addView(delQuotaBtn)
        }
        quotaCard.addView(quotaStatus)
        root.addView(quotaCard)

        // QoS speed limit / video quality rationing.
        val qosCard = cardLayout()
        qosCard.addView(sectionTitle(t(
            "سرعة الجهاز وجودة الفيديو", "Device speed & video quality"
        )))
        qosCard.addView(banner(t(
            "التطبيق لا يستطيع فرض جودة فيديو داخل تطبيقات أخرى مباشرة. الطريق الحقيقي الوحيد حد سرعة من الراوتر نفسه (QoS)، والمستويات تحت تقابل جودة تقريبية فقط لا ضمان.",
            "The app cannot force video quality inside other apps directly. The only real path is a speed limit from the router itself (QoS); the levels below map to approximate quality only, never guaranteed."
        ), "history", yellow, warnBg))
        val qosTemplate = controlsStore.qosTemplate()
        if (qosTemplate == null) {
            qosCard.addView(field(
                t("حد سرعة الراوتر (QoS)", "Router speed limit (QoS)"), null
            ))
            qosCard.addView(bodyText(t(
                "غير متاح قبل الاعتماد: من وضع التعلّم افتح صفحة QoS/تحديد سرعة/Parental Control وحدّد سرعة جهاز واحد يدويًا أثناء التسجيل، ثم اعتمد الطلب المسجل. لا endpoint مخترع.",
                "Unavailable before approval: in Learn Mode open a QoS/rate-limit/Parental Control page and set one device's speed manually while recording, then approve the recorded request. No invented endpoint."
            ), textMuted, 12.5f))
        } else {
            qosCard.addView(bodyText(t(
                "المصدر: طلب QoS مسجل من راوترك واعتمدته: ${qosTemplate.method} ${qosTemplate.url} — حقل السرعة ${qosTemplate.rateField}",
                "Source: a QoS request recorded from your router and approved by you: ${qosTemplate.method} ${qosTemplate.url} — rate field ${qosTemplate.rateField}"
            ), textMuted, 12.5f))
            qosCard.addView(bodyText(
                t("بروفايلات سرعة جاهزة (جودة تقريبية، وتنفيذها بطلب QoS المعتمد فقط):",
                  "Ready speed profiles (approximate quality; executed only via the approved QoS request):"),
                textDim, 13f
            ))
            for (profile in ProfileLogic.speedProfiles) {
                val level = ProfileLogic.speedLevelFor(profile) ?: continue
                val btn = secondaryButton(
                    (if (arabic) profile.labelAr else profile.labelEn) +
                        " — " + (if (arabic) level.labelAr else level.labelEn)
                )
                if (macNorm == null || client?.isLoggedIn != true) {
                    btn.isEnabled = false; btn.alpha = 0.45f
                } else {
                    btn.setOnClickListener { executeQos(d, qosTemplate, level) }
                }
                qosCard.addView(btn)
            }
            for (level in QosLogic.levels) {
                val btn = secondaryButton(
                    if (arabic) level.labelAr else level.labelEn
                )
                if (macNorm == null || client?.isLoggedIn != true) {
                    btn.isEnabled = false; btn.alpha = 0.45f
                } else {
                    btn.setOnClickListener { executeQos(d, qosTemplate, level) }
                }
                qosCard.addView(btn)
            }
        }
        root.addView(qosCard)

        // Execution log (schedule/quota/QoS outcomes, فشل explicit).
        val logCard = cardLayout()
        logCard.addView(sectionTitle(t(
            "سجل تنفيذ التحكم", "Controls execution log"
        )))
        val entries = controlsStore.log()
        if (entries.isEmpty()) {
            logCard.addView(emptyState(
                "history",
                t("لا تنفيذات بعد.", "No executions yet."),
                t(
                    "نتائج الجدولة والحدود والسرعة تظهر هنا بنجاحها أو فشلها الصريح.",
                    "Schedule, limit and speed outcomes appear here, success or explicit failure."
                )
            ))
        }
        for (e in entries.take(20)) {
            logCard.addView(field(
                formatTime(e.atMillis),
                (if (e.ok) "✅ " else "⛔ ") + e.text
            ))
        }
        root.addView(logCard)

        val backBtn = secondaryButton(t("رجوع للأجهزة", "Back to devices"))
        backBtn.setOnClickListener { showDevices(lastDevices, lastLive, lastSavedAt) }
        root.addView(backBtn)
        root.addView(languageButton { showDeviceControls(d, message, messageError) })
        setContent(root, "devices")
    }

    private fun phoneTotalBytes(): Long? {
        val rx = TrafficStats.getTotalRxBytes()
        val tx = TrafficStats.getTotalTxBytes()
        if (rx < 0 || tx < 0) return null
        return rx + tx
    }

    private fun checkQuotaAndBlock(d: LanDevice, rule: QuotaRule) {
        val c = client
        val usageTemplate = usageStore.load()
        val blockTemplate = blockStore.load()
        if (c == null || !c.isLoggedIn || usageTemplate == null ||
            blockTemplate == null || d.mac.isNullOrBlank()
        ) {
            showDeviceControls(d, t(
                "فشل: الفحص يحتاج دخولًا وطلب عدّادات معتمدًا وطلب حظر معتمدًا من وضع التعلّم. لم يُرسل أي طلب.",
                "Failed: checking needs login plus approved counter and blocking requests from Learn Mode. No request was sent."
            ), messageError = true)
            return
        }
        if (busy) return
        busy = true
        val before = lastDevices
        showBusy(t("جارٍ قراءة العدّادات والتحقق…", "Reading counters and verifying…"))
        thread {
            try {
                val (_, perDevice) = c.readApprovedUsage(usageTemplate)
                controlsStore.saveDeviceCounters(perDevice, System.currentTimeMillis())
                val macNorm = BlockingLogic.normalizeMac(d.mac)
                val current = macNorm?.let { perDevice[it] }
                when (val state = QuotaLogic.evaluate(rule, current)) {
                    QuotaState.Unavailable -> runOnUiThread {
                        busy = false
                        controlsStore.addLog(
                            "فشل فحص حد ${d.name ?: d.mac}: غير متاح، الراوتر لم يرجع عدّادًا لهذا الجهاز.", false
                        )
                        showDeviceControls(d, t(
                            "غير متاح: الراوتر لم يرجع عدّادًا لهذا الجهاز في القراءة الحالية، فلا حكم على الحد ولا تقدير.",
                            "Unavailable: the router returned no counter for this device in this read, so no limit judgement and no estimation."
                        ), messageError = true)
                    }
                    is QuotaState.Within -> runOnUiThread {
                        busy = false
                        showDeviceControls(d, t(
                            "داخل الحد: مستهلك ${UsageLogic.formatBytes(state.usedBytes)} وباقي ${UsageLogic.formatBytes(state.remainingBytes)} من قراءة راوتر حقيقية الآن.",
                            "Within limit: used ${UsageLogic.formatBytes(state.usedBytes)}, remaining ${UsageLogic.formatBytes(state.remainingBytes)}, from a real router read now."
                        ))
                    }
                    is QuotaState.Exceeded -> {
                        c.executeApprovedBlock(blockTemplate, d.mac!!, true)
                        val fresh = c.readLanHosts()
                        cache.save(fresh)
                        val v = BlockingLogic.verify(before, fresh, d.mac, true)
                        runOnUiThread {
                            busy = false
                            lastDevices = fresh; lastLive = true
                            lastSavedAt = System.currentTimeMillis()
                            when (v) {
                                is BlockingLogic.Verification.Verified -> {
                                    controlsStore.addLog(
                                        "حد جيجا: ${d.name ?: d.mac} تجاوز الحد (${UsageLogic.formatBytes(state.usedBytes)}) وصار محجوبًا وتأكد من الراوتر.", true
                                    )
                                    undoMac = d.mac; undoName = d.name
                                    undoToBlocked = false
                                    showDeviceControls(
                                        fresh.firstOrNull {
                                            BlockingLogic.normalizeMac(it.mac) == macNorm
                                        } ?: d,
                                        t(
                                            "تجاوز الحد (${UsageLogic.formatBytes(state.usedBytes)}) وتم الحظر وتأكد من الراوتر. التراجع الفوري من شاشة الأجهزة.",
                                            "Limit exceeded (${UsageLogic.formatBytes(state.usedBytes)}); blocked and verified on the router. Immediate undo is on the devices screen."
                                        )
                                    )
                                }
                                is BlockingLogic.Verification.Failed -> {
                                    controlsStore.addLog(
                                        "فشل حظر حد الجيجا ${d.name ?: d.mac}: ${v.reasonAr}", false
                                    )
                                    showDeviceControls(
                                        d, if (arabic) v.reasonAr else v.reasonEn,
                                        messageError = true
                                    )
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    busy = false
                    controlsStore.addLog(
                        "فشل فحص حد ${d.name ?: d.mac}: ${e.message ?: e.javaClass.simpleName}", false
                    )
                    showDeviceControls(d, t("فشل: ", "Failed: ") +
                        (e.message ?: e.javaClass.simpleName), messageError = true)
                }
            }
        }
    }

    private fun executeQos(d: LanDevice, template: ApprovedQosTemplate, level: SpeedLevel) {
        val c = client
        if (c == null || !c.isLoggedIn || d.mac.isNullOrBlank()) {
            showDeviceControls(d, t(
                "فشل: سجّل الدخول أولًا. لم يُرسل أي طلب.",
                "Failed: log in first. No request was sent."
            ), messageError = true)
            return
        }
        if (busy) return
        busy = true
        showBusy(t("جارٍ تنفيذ حد السرعة والتحقق…", "Applying speed limit and verifying…"))
        thread {
            try {
                val response = c.executeApprovedQos(template, d.mac!!, level.mbps)
                val verified = QosLogic.verifyResponse(template, level.mbps, response)
                runOnUiThread {
                    busy = false
                    if (verified) {
                        controlsStore.addLog(
                            "سرعة: ${d.name ?: d.mac} صارت ${level.mbps} Mbps وتأكدت من رد الراوتر.", true
                        )
                        showDeviceControls(d, t(
                            "تم وتأكد من رد الراوتر: حد سرعة ${d.name ?: d.mac} صار ${level.mbps} Mbps (جودة فيديو تقريبية فقط).",
                            "Done and verified from the router response: ${d.name ?: d.mac} speed limit is now ${level.mbps} Mbps (approximate video quality only)."
                        ))
                    } else {
                        controlsStore.addLog(
                            "فشل حد سرعة ${d.name ?: d.mac}: رد الراوتر لم يؤكد القيمة المطلوبة.", false
                        )
                        showDeviceControls(d, t(
                            "فشل: رد الراوتر لم يؤكد حد السرعة المطلوب، فلا نجاح مدّعى. راجع صفحة QoS في الراوتر.",
                            "Failed: the router response did not confirm the requested speed limit, so no success is claimed. Check the router QoS page."
                        ), messageError = true)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    busy = false
                    controlsStore.addLog(
                        "فشل حد سرعة ${d.name ?: d.mac}: ${e.message ?: e.javaClass.simpleName}", false
                    )
                    showDeviceControls(d, t("فشل: ", "Failed: ") +
                        (e.message ?: e.javaClass.simpleName), messageError = true)
                }
            }
        }
    }

    // ---- blocking (locked until approved recording) --------------------

    private fun ownMacs(): List<String> = try {
        java.net.NetworkInterface.getNetworkInterfaces().toList()
            .mapNotNull { ni ->
                ni.hardwareAddress?.joinToString(":") { "%02X".format(it) }
            }
    } catch (e: Exception) {
        emptyList()
    }

    private fun ownIps(): List<String> = try {
        java.net.NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { ni -> ni.inetAddresses.toList() }
            .filter { !it.isLoopbackAddress }
            .mapNotNull { it.hostAddress?.substringBefore('%') }
    } catch (e: Exception) {
        emptyList()
    }

    private fun showBlockConfirm(d: LanDevice, desiredBlocked: Boolean, isUndo: Boolean) {
        val root = column()
        root.addView(header(
            if (desiredBlocked) "lock" else "check",
            if (desiredBlocked) t("تأكيد الحظر", "Confirm blocking")
            else t("تأكيد فك الحظر", "Confirm unblocking"),
            t(
                "راجع الجهاز والحالة قبل التنفيذ.",
                "Check the device and state before executing."
            ),
            null
        ))
        val cardLayout = cardLayout()
        cardLayout.addView(field(t("الجهاز", "Device"), d.name))
        cardLayout.addView(field("MAC", d.mac, mono = true))
        cardLayout.addView(field(
            t("الحالة الحالية في الراوتر", "Current router state"),
            when (d.internetBlocked) {
                true -> t("محجوب", "Blocked")
                false -> t("غير محجوب", "Not blocked")
                null -> null
            }
        ))
        cardLayout.addView(field(
            t("الحالة الجديدة المطلوبة", "Requested new state"),
            if (desiredBlocked) t("محجوب", "Blocked") else t("غير محجوب", "Not blocked")
        ))
        root.addView(cardLayout)
        root.addView(banner(
            t(
                "سيُرسل الطلب المسجل المعتمد من وضع التعلّم فقط، ثم تُعاد قراءة الأجهزة من الراوتر للتحقق. إن لم تتغير الحالة ستظهر «فشل» ولن يُدّعى نجاح.",
                "Only the approved recorded Learn Mode request will be sent, then devices are re-read from the router to verify. If the state does not change, failure is shown and no success is claimed."
            ), "check", turquoise, okBg
        ))
        val self = BlockingLogic.selfCheck(d, ownMacs(), ownIps())
        var extraConfirm: CheckBox? = null
        if (self == BlockingLogic.SelfCheck.SELF) {
            root.addView(banner(
                t(
                    "ممنوع: هذا هو الجهاز الذي يعمل عليه التطبيق، ولا يمكن حظره.",
                    "Forbidden: this is the device the app is running on; it cannot be blocked."
                ), "alert", danger, dangerBg
            ))
        } else if (self == BlockingLogic.SelfCheck.UNKNOWN && desiredBlocked) {
            root.addView(banner(
                t(
                    "تحذير: تعذّرت مطابقة هذا الجهاز بجهازك الحالي (MAC/IP غير مؤكدين). إن كان هذا موبايلك فالحظر سيقطع إنترنتك عنه. أكّد صراحة أن هذا ليس جهازك.",
                    "Warning: this device could not be matched against your current device (MAC/IP unconfirmed). If this is your phone, blocking cuts its internet. Explicitly confirm this is not your device."
                ), "alert", yellow, warnBg
            ))
            extraConfirm = CheckBox(this).apply {
                text = t(
                    "أؤكد أن هذا ليس الجهاز الذي يعمل عليه التطبيق",
                    "I confirm this is not the device the app is running on"
                )
                setTextColor(textMain)
                textSize = 15f
                minimumHeight = dp(52)
            }
            root.addView(extraConfirm)
        }
        val status = statusText(null)
        val confirmBtn = if (desiredBlocked)
            yellowButton(t("نفّذ الحظر وتحقق", "Block and verify"))
        else primaryButton(t("نفّذ فك الحظر وتحقق", "Unblock and verify"))
        if (self == BlockingLogic.SelfCheck.SELF) {
            confirmBtn.isEnabled = false
            confirmBtn.alpha = 0.45f
        }
        confirmBtn.setOnClickListener {
            if (extraConfirm != null && !extraConfirm.isChecked) {
                status.text = t(
                    "لازم تأكيد صريح أن هذا ليس جهازك قبل التنفيذ.",
                    "Explicit confirmation that this is not your device is required first."
                )
                status.setTextColor(danger)
                return@setOnClickListener
            }
            executeBlock(d, desiredBlocked, isUndo)
        }
        root.addView(confirmBtn)
        root.addView(status)
        val cancelBtn = secondaryButton(t("إلغاء ورجوع للأجهزة", "Cancel, back to devices"))
        cancelBtn.setOnClickListener { showDevices(lastDevices, lastLive, lastSavedAt) }
        root.addView(cancelBtn)
        setContent(root, "devices")
    }

    private fun executeBlock(d: LanDevice, desiredBlocked: Boolean, isUndo: Boolean) {
        val c = client
        val template = blockStore.load()
        val mac = d.mac
        if (c == null || !c.isLoggedIn || template == null || mac.isNullOrBlank()) {
            blockMessage = t(
                "فشل: الحظر غير مفعّل أو الجلسة منتهية. لم يُرسل أي طلب.",
                "Failed: blocking is not enabled or the session ended. No request was sent."
            )
            blockMessageError = true
            showDevices(lastDevices, lastLive, lastSavedAt)
            return
        }
        if (busy) return
        busy = true
        val before = lastDevices
        showBusy(t("جارٍ التنفيذ والتحقق من الراوتر…", "Executing and verifying with the router…"))
        thread {
            try {
                c.executeApprovedBlock(template, mac, desiredBlocked)
                val fresh = c.readLanHosts()
                cache.save(fresh)
                when (val v = BlockingLogic.verify(before, fresh, mac, desiredBlocked)) {
                    is BlockingLogic.Verification.Verified -> runOnUiThread {
                        busy = false
                        controlsStore.addLog(
                            (if (desiredBlocked) "حظر: " else "فك حظر: ") +
                                "${d.name ?: mac} صار " +
                                (if (desiredBlocked) "محجوبًا" else "غير محجوب") +
                                " وتأكد من الراوتر.", true
                        )
                        ZyxelWidgetProvider.refresh(this)
                        blockMessage = t(
                            "تم وتأكد من الراوتر: " + (d.name ?: mac) +
                                if (desiredBlocked) " صار محجوبًا." else " صار غير محجوب.",
                            "Done and verified on the router: " + (d.name ?: mac) +
                                if (desiredBlocked) " is now blocked." else " is now unblocked."
                        )
                        blockMessageError = false
                        if (isUndo) {
                            undoMac = null; undoName = null; undoToBlocked = null
                        } else {
                            undoMac = mac; undoName = d.name
                            undoToBlocked = !desiredBlocked
                        }
                        showDevices(fresh, live = true, savedAt = System.currentTimeMillis())
                    }
                    is BlockingLogic.Verification.Failed -> runOnUiThread {
                        busy = false
                        controlsStore.addLog(
                            (if (desiredBlocked) "فشل حظر " else "فشل فك حظر ") +
                                "${d.name ?: mac}: ${v.reasonAr}", false
                        )
                        blockMessage = if (arabic) v.reasonAr else v.reasonEn
                        blockMessageError = true
                        undoMac = null; undoName = null; undoToBlocked = null
                        showDevices(fresh, live = true, savedAt = System.currentTimeMillis())
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    busy = false
                    blockMessage = t("فشل: ", "Failed: ") +
                        (e.message ?: e.javaClass.simpleName)
                    blockMessageError = true
                    undoMac = null; undoName = null; undoToBlocked = null
                    showDevices(lastDevices, lastLive, lastSavedAt)
                }
            }
        }
    }

    // ---- line / Wi-Fi / router / history -------------------------------

    private fun cardSubtitle(): String =
        if (lastCardLive) t("بيانات حقيقية من الراوتر الآن", "Live data from the router")
        else if (lastCard != null) cacheLabel(lastCardAt)
        else t("لا بيانات خط بعد — سجّل الدخول وحدّث.", "No line data yet — log in and refresh.")

    private fun refreshCardThen(show: () -> Unit) {
        val c = client
        if (c == null || !c.isLoggedIn) {
            showLogin(t("انتهت الجلسة، سجّل الدخول تاني.", "Session ended, log in again."))
            return
        }
        if (busy) return
        busy = true
        showBusy(t("جارٍ القراءة من الراوتر…", "Reading from router…"))
        thread {
            try {
                val devices = c.readLanHosts()
                noteDevicesRead(devices)
                cache.save(devices)
                val card = c.readCardPageStatus()
                cardCache.save(card)
                historyStore.record(
                    HistoryLogic.entryFrom(devices, card, System.currentTimeMillis())
                )
                runOnUiThread {
                    busy = false
                    lastDevices = devices; lastLive = true
                    lastSavedAt = System.currentTimeMillis()
                    lastCard = card; lastCardLive = true
                    lastCardAt = System.currentTimeMillis()
                    show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    busy = false
                    blockMessage = t("فشل التحديث: ", "Refresh failed: ") +
                        (e.message ?: e.javaClass.simpleName)
                    blockMessageError = true
                    show()
                }
            }
        }
    }

    private fun refreshButton(show: () -> Unit): Button =
        primaryButton(t("⟳  تحديث من الراوتر", "⟳  Refresh from router")).apply {
            setOnClickListener { refreshCardThen(show) }
        }

    private fun showLine() {
        val root = column()
        val line = lastCard?.line
        root.addView(header(
            "line", t("الخط", "Line"), cardSubtitle(),
            livePill(lastCardLive, lastCardAt)
        ))
        root.addView(refreshButton { showLine() })

        // Summary first: connection state + the two sync rates big.
        val summary = cardLayout()
        val stateRow = hRow()
        stateRow.addView(bodyText(t("حالة الاتصال", "Connection"), textDim, 14f))
        val up = line?.status?.equals("Up", true) == true
        stateRow.addView(pill(
            (if (up) "● " else "○ ") + (line?.status ?: unavailable()),
            if (up) onTurquoise else textDim,
            if (up) turquoise else grayBg
        ).apply {
            (layoutParams as LinearLayout.LayoutParams).marginStart = dp(8)
        })
        summary.addView(stateRow)
        val rates = hRow()
        rates.addView(statCard(
            t("↓ مزامنة نزول", "↓ Downstream sync"), line?.downstreamRate, turquoise
        ))
        rates.addView(statCard(
            t("↑ مزامنة صعود", "↑ Upstream sync"), line?.upstreamRate, yellow
        ))
        summary.addView(rates)
        summary.addView(bodyText(
            t("آخر قراءة: ", "Last read: ") + formatTime(lastCardAt),
            textMuted, 12.5f
        ))
        root.addView(summary)

        val details = cardLayout()
        details.addView(sectionTitle(t("تفاصيل الاتصال", "Connection details")))
        details.addView(field(t("الحالة", "Status"), line?.status))
        details.addView(field(t("حالة PPPoE", "PPPoE status"), line?.pppStatus))
        details.addView(field(t("سرعة المزامنة نزول", "Downstream sync rate"), line?.downstreamRate))
        details.addView(field(t("سرعة المزامنة صعود", "Upstream sync rate"), line?.upstreamRate))
        details.addView(field(t("مدة الاتصال", "Connection duration"), line?.connectionDuration))
        details.addView(field(t("IP الخارجي", "WAN IP"), line?.wanIp, mono = true))
        details.addView(field("DNS", line?.dns, mono = true))
        root.addView(details)

        val missing = cardLayout()
        missing.addView(sectionTitle(t("غير متوفر من الراوتر", "Not provided by the router")))
        missing.addView(bodyText(t(
            "هذه القيم لا يرجعها الراوتر، فتظهر «غير متاح» من غير أي تقدير.",
            "The router does not return these values, so they show “Unavailable” with no guessing."
        ), textMuted, 12.5f))
        missing.addView(field("SNR margin", line?.snrMargin))
        missing.addView(field("Attenuation", line?.attenuation))
        missing.addView(field(t("أخطاء CRC", "CRC errors"), line?.crcErrors))
        missing.addView(field(t("أخطاء FEC", "FEC errors"), line?.fecErrors))
        missing.addView(field(t("وقت تشغيل DSL", "DSL uptime"), line?.dslUptime))
        root.addView(missing)
        root.addView(languageButton { showLine() })
        setContent(root, "line")
    }


    private fun showUsage() {
        val root = column()
        val card = lastCard
        val usage = card?.usage
        val line = card?.line
        root.addView(header(
            "history", t("استهلاك النت", "Internet usage"), cardSubtitle(),
            livePill(lastCardLive, lastCardAt)
        ))
        root.addView(refreshButton { showUsage() })

        val counters = cardLayout()
        counters.addView(sectionTitle(t(
            "عدّادات الاستهلاك من الراوتر",
            "Usage counters from the router"
        )))
        if (usage?.hasAnyCounter != true) {
            counters.addView(banner(
                t(
                    "الراوتر لا يوفر عدّادات استهلاك في البيانات التي يرجعها، فتظهر «غير متاح» من غير أي رقم مخترع أو محسوب من سرعة المزامنة.",
                    "The router returns no usage counters, so they show “Unavailable” — no invented number and nothing derived from the sync rate."
                ), "lock", yellow, warnBg
            ))
        }
        counters.addView(field(
            t("بايتات مرسلة (WAN)", "Bytes sent (WAN)"), usage?.wanBytesSent, mono = true
        ))
        counters.addView(field(
            t("بايتات مستلمة (WAN)", "Bytes received (WAN)"), usage?.wanBytesReceived, mono = true
        ))
        counters.addView(field(
            t("حزم مرسلة (WAN)", "Packets sent (WAN)"), usage?.wanPacketsSent, mono = true
        ))
        counters.addView(field(
            t("حزم مستلمة (WAN)", "Packets received (WAN)"), usage?.wanPacketsReceived, mono = true
        ))
        counters.addView(field(
            t("استهلاك كل جهاز على حدة", "Per-device usage"), null
        ))
        counters.addView(bodyText(t(
            "عدّادات البايت لكل جهاز غير موجودة في بيانات الراوتر أصلًا.",
            "Per-device byte counters are not present in the router data at all."
        ), textMuted, 12.5f))
        root.addView(counters)

        // Approved recorded counter request (Learn Mode discovery).
        val learned = cardLayout()
        learned.addView(sectionTitle(t(
            "عدّادات مكتشفة بوضع التعلّم",
            "Counters discovered via Learn Mode"
        )))
        val usageTemplate = usageStore.load()
        if (usageTemplate == null) {
            learned.addView(banner(
                t(
                    "لا طلب عدّادات معتمد بعد. من وضع التعلّم: ابدأ التسجيل، افتح صفحة إحصائيات/استهلاك/حركة مرور في واجهة الراوتر، أوقف واحفظ، ثم اعتمد الطلب الذي رجع عدّادات فعلًا. قبل الاعتماد تبقى العدّادات «غير متاح».",
                    "No approved counter request yet. In Learn Mode: start recording, open a statistics/usage/traffic page in the router UI, stop and save, then approve the request that actually returned counters. Until then counters stay “Unavailable”."
                ), "learn", yellow, warnBg
            ))
            learned.addView(field(
                t("عدّادات الراوتر المكتشفة", "Discovered router counters"), null
            ))
        } else {
            learned.addView(bodyText(t(
                "المصدر: طلب مسجل من راوترك واعتمدته بنفسك: ${usageTemplate.method} ${usageTemplate.url}",
                "Source: a request recorded from your router and approved by you: ${usageTemplate.method} ${usageTemplate.url}"
            ), textMuted, 12.5f))
            val readBtn = primaryButton(t(
                "اقرأ عدّادات الراوتر الآن", "Read router counters now"
            ))
            readBtn.setOnClickListener {
                val c = client
                if (c == null || !c.isLoggedIn) {
                    routerCountersError = t(
                        "سجّل الدخول للراوتر أولًا.",
                        "Log in to the router first."
                    )
                    showUsage()
                } else {
                    thread {
                        try {
                            val (counters, perDevice) =
                                c.readApprovedUsage(usageTemplate)
                            controlsStore.saveDeviceCounters(
                                perDevice, System.currentTimeMillis()
                            )
                            runOnUiThread {
                                lastRouterCounters = counters
                                lastRouterCountersAt = System.currentTimeMillis()
                                routerCountersError = null
                                showUsage()
                            }
                        } catch (e: Exception) {
                            runOnUiThread {
                                lastRouterCounters = emptyList()
                                routerCountersError = e.message ?: t(
                                    "فشلت قراءة العدّادات.",
                                    "Reading counters failed."
                                )
                                showUsage()
                            }
                        }
                    }
                }
            }
            learned.addView(readBtn)
            routerCountersError?.let { err ->
                learned.addView(banner(err, "lock", danger, dangerBg))
            }
            if (lastRouterCounters.isEmpty()) {
                learned.addView(field(
                    t("عدّادات الراوتر المكتشفة", "Discovered router counters"), null
                ))
            } else {
                for (counter in lastRouterCounters) {
                    learned.addView(field(
                        counter.label,
                        UsageLogic.formatBytes(counter.value) +
                            " (" + counter.value + ")",
                        mono = true
                    ))
                }
                learned.addView(bodyText(t(
                    "وقت القراءة: ", "Read at: "
                ) + formatTime(lastRouterCountersAt), textMuted, 12.5f))
            }
        }
        root.addView(learned)

        // This phone only (Android TrafficStats, since boot).
        val phone = cardLayout()
        phone.addView(sectionTitle(t(
            "استهلاك هذا الهاتف فقط",
            "This phone's usage only"
        )))
        phone.addView(banner(
            t(
                "استهلاك هذا الهاتف فقط، مش كل الأجهزة. من نظام أندرويد على الجهاز نفسه منذ آخر تشغيل، ولا يُعمَّم على باقي الأجهزة.",
                "This phone only, not all devices. From Android on this device since last boot; never generalised to other devices."
            ), "history", turquoise, okBg
        ))
        val nowMs = System.currentTimeMillis()
        val phoneUsage = PhoneUsageLogic.fromStats(
            TrafficStats.getTotalRxBytes(), TrafficStats.getTotalTxBytes(),
            TrafficStats.getMobileRxBytes(), TrafficStats.getMobileTxBytes(),
            nowMs - SystemClock.elapsedRealtime(), nowMs
        )
        if (!phoneUsage.hasAny) {
            phone.addView(banner(
                t(
                    "النظام منع قراءة استهلاك الهاتف، فهو «غير متاح» من غير أي تقدير.",
                    "The system refused phone-usage reading, so it is “Unavailable” with no estimation."
                ), "lock", yellow, warnBg
            ))
        }
        fun phoneField(label: String, bytes: Long?) = field(
            label,
            bytes?.let { UsageLogic.formatBytes(it) + " (" + it + ")" },
            mono = true
        )
        phone.addView(phoneField(
            t("مستلم على الهاتف (كل الشبكات)", "Received on phone (all networks)"),
            phoneUsage.totalRxBytes
        ))
        phone.addView(phoneField(
            t("مرسل من الهاتف (كل الشبكات)", "Sent from phone (all networks)"),
            phoneUsage.totalTxBytes
        ))
        phone.addView(phoneField(
            t("مستلم بيانات موبايل", "Mobile data received"),
            phoneUsage.mobileRxBytes
        ))
        phone.addView(phoneField(
            t("مرسل بيانات موبايل", "Mobile data sent"),
            phoneUsage.mobileTxBytes
        ))
        phone.addView(bodyText(t(
            "الفترة: منذ تشغيل الهاتف ${formatTime(phoneUsage.periodStartMillis)} حتى القياس ${formatTime(phoneUsage.measuredAtMillis)}.",
            "Period: since phone boot ${formatTime(phoneUsage.periodStartMillis)} until measured ${formatTime(phoneUsage.measuredAtMillis)}."
        ), textMuted, 12.5f))
        root.addView(phone)

        val lineCard = cardLayout()
        lineCard.addView(sectionTitle(t(
            "الخط كما يرجعه الراوتر", "Line as returned by the router"
        )))
        val rates = hRow()
        rates.addView(statCard(
            t("↓ مزامنة نزول", "↓ Downstream sync"), line?.downstreamRate, turquoise
        ))
        rates.addView(statCard(
            t("↑ مزامنة صعود", "↑ Upstream sync"), line?.upstreamRate, yellow
        ))
        lineCard.addView(rates)
        lineCard.addView(field(t("حالة الاتصال", "Connection status"), line?.status))
        lineCard.addView(field(t("حالة PPPoE", "PPPoE status"), line?.pppStatus))
        lineCard.addView(field(t("مدة الاتصال", "Connection duration"), line?.connectionDuration))
        lineCard.addView(field(t("IP الخارجي", "WAN IP"), line?.wanIp, mono = true))
        lineCard.addView(bodyText(
            t("آخر قراءة: ", "Last read: ") + formatTime(lastCardAt),
            textMuted, 12.5f
        ))
        root.addView(lineCard)

        // Schedule / GB quota / QoS summary + execution log.
        val controls = cardLayout()
        controls.addView(sectionTitle(t(
            "الجدولة وحد الجيجا وسرعة الفيديو",
            "Schedule, GB limit & video speed"
        )))
        val schedules = controlsStore.schedules().filter { it.enabled }
        val quotas = controlsStore.quotas().filter { it.enabled }
        controls.addView(field(
            t("جدولات حظر مفعّلة", "Enabled block schedules"),
            if (schedules.isEmpty()) t("لا جدولة بعد", "None yet")
            else schedules.joinToString("، ") {
                "${it.name ?: it.mac} ${ScheduleLogic.formatTime(it.blockStartMin)}–${ScheduleLogic.formatTime(it.blockEndMin)}"
            }
        ))
        controls.addView(field(
            t("حدود جيجا مفعّلة", "Enabled GB limits"),
            if (quotas.isEmpty()) t("لا حد بعد", "None yet")
            else quotas.joinToString("، ") {
                "${it.name ?: it.mac}: ${UsageLogic.formatBytes(it.limitBytes)}"
            }
        ))
        val qosTemplate = controlsStore.qosTemplate()
        controls.addView(field(
            t("حد سرعة الراوتر (QoS) لجودة الفيديو", "Router speed limit (QoS) for video quality"),
            if (qosTemplate == null) null
            else "${qosTemplate.method} ${qosTemplate.url}"
        ))
        if (qosTemplate == null) {
            controls.addView(bodyText(t(
                "غير متاح: التطبيق لا يفرض جودة فيديو داخل تطبيقات أخرى؛ حد السرعة يحتاج طلب QoS مسجلًا من راوترك ومعتمدًا في وضع التعلّم. التحكم لكل جهاز من زر «جدولة وقت وحد جيجا وسرعة الفيديو» في بطاقته.",
                "Unavailable: the app cannot force video quality inside other apps; a speed limit needs a QoS request recorded from your router and approved in Learn Mode. Per-device controls are on each device card."
            ), textMuted, 12.5f))
        }
        val logEntries = controlsStore.log()
        if (logEntries.isNotEmpty()) {
            controls.addView(sectionTitle(t(
                "سجل تنفيذ التحكم", "Controls execution log"
            )))
            for (e in logEntries.take(10)) {
                controls.addView(field(
                    formatTime(e.atMillis),
                    (if (e.ok) "✅ " else "⛔ ") + e.text
                ))
            }
        }
        root.addView(controls)

        val readings = cardLayout()
        readings.addView(sectionTitle(t(
            "سجل قراءات التطبيق (ليس استهلاكًا من الراوتر)",
            "App readings log (not router usage)"
        )))
        readings.addView(bodyText(t(
            "قراءات حفظها التطبيق نفسه على الموبايل عند كل تحديث: وقتها وحالة الخط وسرعات المزامنة وعدد الأجهزة. ليست عدّادات استهلاك.",
            "Readings this app saved on the phone at each refresh: time, line state, sync rates and device count. Not usage counters."
        ), textMuted, 12.5f))
        val entries = historyStore.load()
        if (entries.isEmpty()) {
            readings.addView(emptyState(
                "history",
                t("لا قراءات محفوظة بعد.", "No saved readings yet."),
                t("كل تحديث ناجح يضيف قراءة هنا.", "Every successful refresh adds one here.")
            ))
        }
        for (e in entries.take(20)) {
            readings.addView(field(
                ExportLogic.timestamp(e.atMillis),
                t(
                    "خط: ${e.lineStatus ?: unavailable()} — نزول: ${e.downstreamRate ?: unavailable()} — صعود: ${e.upstreamRate ?: unavailable()} — أجهزة: ${e.connectedCount}/${e.deviceCount}",
                    "Line: ${e.lineStatus ?: unavailable()} — down: ${e.downstreamRate ?: unavailable()} — up: ${e.upstreamRate ?: unavailable()} — devices: ${e.connectedCount}/${e.deviceCount}"
                )
            ))
        }
        root.addView(readings)
        root.addView(languageButton { showUsage() })
        setContent(root, "usage")
    }

    private fun showWifi() {
        val root = column()
        root.addView(header(
            "wifi", t("الواي فاي", "Wi-Fi"), cardSubtitle(),
            livePill(lastCardLive, lastCardAt)
        ))
        root.addView(refreshButton { showWifi() })
        val networks = lastCard?.wifi ?: emptyList()
        if (networks.isEmpty()) {
            root.addView(emptyState(
                "wifi",
                t(
                    "الراوتر لم يرجع أي شبكة واي فاي في آخر قراءة.",
                    "The router returned no Wi-Fi networks in the last read."
                ),
                t("جرّب التحديث من الراوتر.", "Try refreshing from the router.")
            ))
        }
        for (w in networks) {
            val cardLayout = cardLayout()
            val headRow = hRow()
            headRow.addView(iconBadge(
                "wifi",
                if (w.enabled == true) turquoise else textMuted,
                if (w.enabled == true) okBg else surface2, 48
            ))
            val nameCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply { marginStart = dp(10) }
            }
            nameCol.addView(TextView(this).apply {
                text = w.ssid ?: unavailable()
                setTextColor(if (w.ssid == null) textMuted else textMain)
                textSize = 17f
                typeface = Typeface.DEFAULT_BOLD
            })
            nameCol.addView(when (w.enabled) {
                true -> pill("● " + t("مفعلة", "On"), onTurquoise, turquoise)
                false -> pill("○ " + t("مطفية", "Off"), textDim, grayBg)
                null -> pill("● " + unavailable(), textMuted, grayBg)
            })
            headRow.addView(nameCol)
            cardLayout.addView(headRow)
            val stats = hRow()
            stats.addView(statCard(t("النطاق", "Band"), w.band, textMain))
            stats.addView(statCard(t("القناة", "Channel"), w.channel, turquoise))
            stats.addView(statCard(t("السرعة", "Rate"), w.rate, yellow))
            cardLayout.addView(stats)
            cardLayout.addView(field(t("الوضع", "Mode"), w.mode))
            root.addView(cardLayout)
        }
        root.addView(languageButton { showWifi() })
        setContent(root, "wifi")
    }

    private fun showRouter() {
        val root = column()
        val r = lastCard?.router
        root.addView(header(
            "router", t("الراوتر", "Router"), cardSubtitle(),
            livePill(lastCardLive, lastCardAt)
        ))
        root.addView(refreshButton { showRouter() })

        val summary = cardLayout()
        val headRow = hRow()
        headRow.addView(iconBadge("router", yellow, warnBg, 52))
        val nameCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = dp(10) }
        }
        nameCol.addView(TextView(this).apply {
            text = r?.model ?: unavailable()
            setTextColor(if (r?.model == null) textMuted else textMain)
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
        })
        nameCol.addView(bodyText(
            t("الفيرموير: ", "Firmware: ") + (r?.firmware ?: unavailable()),
            textDim, 13.5f
        ))
        headRow.addView(nameCol)
        summary.addView(headRow)
        summary.addView(field(t("الموديل", "Model"), r?.model))
        summary.addView(field(t("الفيرموير", "Firmware"), r?.firmware, mono = true))
        summary.addView(field(t("الرقم التسلسلي", "Serial number"), r?.serial, mono = true))
        summary.addView(field(t("وقت التشغيل", "Uptime"), r?.uptime))
        root.addView(summary)

        val portsCard = cardLayout()
        portsCard.addView(sectionTitle(t("منافذ LAN", "LAN ports")))
        val ports = r?.lanPorts ?: emptyList()
        if (ports.isEmpty()) {
            portsCard.addView(field(t("المنافذ", "Ports"), null))
        }
        for (port in ports) {
            val note = if (port.isWanConfigured) {
                " — " + t("مضبوط WAN", "configured as WAN")
            } else ""
            val value = port.status ?: when (port.enabled) {
                true -> t("مفعّل", "Enabled")
                false -> t("معطّل", "Disabled")
                null -> null
            }
            val row = hRow()
            val isUp = value?.equals("Up", true) == true ||
                value == t("مفعّل", "Enabled")
            row.addView(pill(
                if (isUp) "●" else "○",
                if (isUp) onTurquoise else textMuted,
                if (isUp) turquoise else grayBg
            ))
            val label = bodyText(
                (port.name ?: unavailable()) + note, textMain, 14.5f
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply { marginStart = dp(8) }
            }
            row.addView(label)
            row.addView(bodyText(
                value ?: unavailable(),
                if (value == null) textMuted else textMain, 14.5f
            ))
            row.setPadding(0, dp(6), 0, dp(6))
            portsCard.addView(row)
        }
        root.addView(portsCard)

        val dhcpCard = cardLayout()
        dhcpCard.addView(sectionTitle("DHCP"))
        dhcpCard.addView(field(t("بداية النطاق", "Pool start"), r?.dhcpStart, mono = true))
        dhcpCard.addView(field(t("نهاية النطاق", "Pool end"), r?.dhcpEnd, mono = true))
        dhcpCard.addView(field(t("مدة الإيجار", "Lease time"), r?.dhcpLease))
        root.addView(dhcpCard)

        root.addView(sectionTitle(t("تصدير وسجل", "Export & history")))
        val exportCsvBtn = secondaryButton(t("تصدير CSV ومشاركة", "Export CSV & share"))
        exportCsvBtn.setOnClickListener { exportAndShare(pdf = false) }
        root.addView(exportCsvBtn)
        val exportPdfBtn = secondaryButton(t("تصدير PDF ومشاركة", "Export PDF & share"))
        exportPdfBtn.setOnClickListener { exportAndShare(pdf = true) }
        root.addView(exportPdfBtn)
        val historyBtn = secondaryButton(t("السجل المحلي", "Local history"))
        historyBtn.setOnClickListener { showHistory() }
        root.addView(historyBtn)
        root.addView(languageButton { showRouter() })
        setContent(root, "router")
    }

    // ---- ui5 tools: control log, backup/restore, widget, alerts ------

    private fun shareTextFile(
        fileName: String, mime: String, bytes: ByteArray, subject: String
    ): Boolean {
        return try {
            val dir = File(cacheDir, "exports").apply { mkdirs() }
            val file = File(dir, fileName)
            file.writeBytes(bytes)
            val uri = Uri.parse("content://com.zizo.zyxel.exports/${file.name}")
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, subject)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(
                intent, t("مشاركة", "Share")
            ))
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun showControlLog(message: String? = null, error: Boolean = false) {
        val root = column()
        root.addView(header(
            "history",
            t("سجل التحكم", "Control log"),
            t(
                "حظر وفك وجدولة وحد جيجا وسرعة — بالنتيجة والوقت، محلي على الهاتف فقط.",
                "Block, unblock, schedule, GB limit and speed — with result and time, local to this phone."
            ), null
        ))
        if (message != null) root.addView(banner(
            message, if (error) "alert" else "check",
            if (error) danger else turquoise,
            if (error) dangerBg else okBg
        ))
        val entries = controlsStore.log()
        if (entries.isEmpty()) {
            root.addView(emptyState(
                "history",
                t("لا عمليات تحكم بعد.", "No control actions yet."),
                t(
                    "أي حظر أو فك أو جدولة أو حد أو سرعة سيظهر هنا بنتيجته الصريحة.",
                    "Any block, unblock, schedule, limit or speed action will appear here with its explicit result."
                )
            ))
        }
        for (e in entries) {
            val card = cardLayout()
            val row = hRow()
            row.addView(pill(
                if (e.ok) "✅ " + t("تم وتأكد", "Verified")
                else "⛔ " + t("فشل", "Failed"),
                if (e.ok) onTurquoise else onYellow,
                if (e.ok) turquoise else yellow
            ))
            row.addView(bodyText(
                formatTime(e.atMillis), textMuted, 12.5f
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply { marginStart = dp(10) }
            })
            card.addView(row)
            card.addView(bodyText(e.text, textMain, 14.5f))
            root.addView(card)
        }
        val exportBtn = primaryButton(t(
            "تصدير سجل التحكم CSV ومشاركة", "Export control log CSV & share"
        ))
        exportBtn.setOnClickListener {
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
                .format(Date())
            val ok = shareTextFile(
                "zyxel-control-log-$stamp.csv", "text/csv",
                byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
                    ControlLogLogic.buildCsv(entries, arabic)
                        .toByteArray(Charsets.UTF_8),
                t("سجل تحكم Zyxel", "Zyxel control log")
            )
            if (!ok) showControlLog(t(
                "فشل تصدير السجل.", "Control log export failed."
            ), error = true)
        }
        root.addView(exportBtn)
        val backBtn = secondaryButton(t("رجوع للأجهزة", "Back to devices"))
        backBtn.setOnClickListener {
            showDevices(lastDevices, lastLive, lastSavedAt)
        }
        root.addView(backBtn)
        root.addView(languageButton { showControlLog(message, error) })
        setContent(root, "devices")
    }

    private fun showTools(message: String? = null, error: Boolean = false) {
        val root = column()
        root.addView(header(
            "learn",
            t("أدوات", "Tools"),
            t(
                "نسخ احتياطي محلي بلا أسرار، ودجت، وتنبيه جهاز جديد.",
                "Local backup with no secrets, widget, and new-device alert."
            ), null
        ))
        if (message != null) root.addView(banner(
            message, if (error) "alert" else "check",
            if (error) danger else turquoise,
            if (error) dangerBg else okBg
        ))

        val backupCard = cardLayout()
        backupCard.addView(sectionTitle(t(
            "نسخ احتياطي للإعدادات المحلية",
            "Backup of local settings"
        )))
        backupCard.addView(bodyText(t(
            "يشمل: الأسماء المحلية والمفضلة، الجدولات، حدود الجيجا، واللغة. لا يشمل إطلاقًا: كلمة المرور، أي توكن أو جلسة، تسجيل وضع التعلّم، أو الطلبات المعتمدة — تلك تبقى على هذا الهاتف وتُعتمد من جديد على أي هاتف آخر.",
            "Includes: local names & favourites, schedules, GB limits, and language. Never includes: password, any token or session, the Learn Mode recording, or approved requests — those stay on this phone and are re-approved on any other phone."
        ), textMuted, 12.5f))
        val exportBackupBtn = primaryButton(t(
            "تصدير نسخة احتياطية ومشاركة", "Export backup & share"
        ))
        exportBackupBtn.setOnClickListener {
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
                .format(Date())
            val text = BackupLogic.build(
                arabic, localStore.meta(), controlsStore.schedules(),
                controlsStore.quotas(), System.currentTimeMillis()
            )
            val ok = shareTextFile(
                "zyxel-local-backup-$stamp.json", "application/json",
                text.toByteArray(Charsets.UTF_8),
                t("نسخة احتياطية محلية Zyxel", "Zyxel local backup")
            )
            showTools(
                if (ok) t(
                    "اتعمل ملف النسخة الاحتياطية بلا أي سر.",
                    "Backup file created with no secret in it."
                ) else t("فشل تصدير النسخة.", "Backup export failed."),
                error = !ok
            )
        }
        backupCard.addView(exportBackupBtn)
        val importBtn = secondaryButton(t(
            "استعادة من ملف نسخة احتياطية", "Restore from a backup file"
        ))
        importBtn.setOnClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            try {
                startActivityForResult(intent, 4404)
            } catch (e: Exception) {
                showTools(t(
                    "فشل: لا تطبيق ملفات متاح للاختيار.",
                    "Failed: no file picker available."
                ), error = true)
            }
        }
        backupCard.addView(importBtn)
        backupCard.addView(bodyText(t(
            "الاستعادة تستبدل الإعدادات المحلية الحالية، وترفض أي ملف فيه حقول تبدو أسرارًا، ولا تمس بيانات الدخول أو الاعتمادات.",
            "Restore replaces current local settings, rejects any file with secret-looking fields, and never touches login data or approvals."
        ), textMuted, 12.5f))
        root.addView(backupCard)

        val widgetCard = cardLayout()
        widgetCard.addView(sectionTitle(t(
            "ودجت الشاشة الرئيسية", "Home-screen widget"
        )))
        widgetCard.addView(bodyText(t(
            "من شاشة هاتفك الرئيسية: اضغط مطولًا، اختر «الودجت»، ثم Zyxel Controller. الودجت يعرض آخر قراءة محفوظة فقط (متصل/الكل، المحجوبين، حالة الخط) مع وقتها، ولا يتصل بالراوتر تلقائيًا أبدًا؛ يتحدث عندما تحفظ قراءة يدوية جديدة في التطبيق. الضغط عليه يفتح التطبيق.",
            "From your home screen: long-press, choose Widgets, then Zyxel Controller. The widget shows only the last saved reading (connected/total, blocked, line state) with its time, and never connects to the router automatically; it updates when you save a new manual reading in the app. Tapping it opens the app."
        ), textMuted, 12.5f))
        val widgetSummary = ZyxelWidgetProvider.readSummary(this)
        widgetCard.addView(field(
            t("ما يعرضه الودجت الآن", "What the widget shows now"),
            widgetSummary?.let {
                t(
                    "متصل ${it.connected}/${it.total} — محجوب ${it.blocked} — خط ${it.lineStatus ?: unavailable()} — ${formatTime(it.savedAtMillis)}",
                    "Connected ${it.connected}/${it.total} — blocked ${it.blocked} — line ${it.lineStatus ?: unavailable()} — ${formatTime(it.savedAtMillis)}"
                )
            }
        ))
        val refreshWidgetBtn = secondaryButton(t(
            "تحديث الودجت من آخر قراءة محفوظة",
            "Refresh widget from last saved reading"
        ))
        refreshWidgetBtn.setOnClickListener {
            ZyxelWidgetProvider.refresh(this)
            showTools(t(
                "اتحدث الودجت من آخر قراءة محفوظة، من غير أي اتصال بالراوتر.",
                "Widget refreshed from the last saved reading, with no router connection."
            ))
        }
        widgetCard.addView(refreshWidgetBtn)
        root.addView(widgetCard)

        val alertCard = cardLayout()
        alertCard.addView(sectionTitle(t(
            "تنبيه جهاز جديد", "New-device alert"
        )))
        val known = localStore.knownMacs()
        alertCard.addView(bodyText(t(
            "عند كل قراءة يدوية يقارن التطبيق الأجهزة بآخر قراءاتك؛ أي MAC لم يظهر قبل كده يطلع تنبيه هنا وإشعار محلي. لا استطلاع مستمر للراوتر. أجهزة معروفة حاليًا: ${known.size}.",
            "On each manual read the app compares devices with your previous reads; any MAC never seen before raises a banner here and a local notification. No continuous router polling. Currently known devices: ${known.size}."
        ), textMuted, 12.5f))
        if (Build.VERSION.SDK_INT >= 33) {
            val granted = checkSelfPermission(
                "android.permission.POST_NOTIFICATIONS"
            ) == PackageManager.PERMISSION_GRANTED
            alertCard.addView(field(
                t("إذن الإشعارات", "Notification permission"),
                if (granted) t("ممنوح", "Granted")
                else t("غير ممنوح — التنبيه داخل التطبيق فقط",
                       "Not granted — in-app banner only")
            ))
            if (!granted) {
                val permBtn = secondaryButton(t(
                    "طلب إذن الإشعارات", "Request notification permission"
                ))
                permBtn.setOnClickListener {
                    requestPermissions(
                        arrayOf("android.permission.POST_NOTIFICATIONS"), 4402
                    )
                }
                alertCard.addView(permBtn)
            }
        }
        val resetKnownBtn = secondaryButton(t(
            "تصفير قائمة الأجهزة المعروفة", "Reset known-device list"
        ))
        resetKnownBtn.setOnClickListener {
            localStore.clearKnownMacs()
            newDeviceAlert = emptyList()
            showTools(t(
                "اتصفرت القائمة. القراءة اليدوية الجاية هتبقى الأساس الجديد من غير تنبيه.",
                "List reset. The next manual read becomes the new baseline with no alert."
            ))
        }
        alertCard.addView(resetKnownBtn)
        root.addView(alertCard)

        val backBtn = secondaryButton(t("رجوع للأجهزة", "Back to devices"))
        backBtn.setOnClickListener {
            showDevices(lastDevices, lastLive, lastSavedAt)
        }
        root.addView(backBtn)
        root.addView(languageButton { showTools(message, error) })
        setContent(root, "devices")
    }

    override fun onActivityResult(
        requestCode: Int, resultCode: Int, data: Intent?
    ) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 4404) return
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) {
            showTools(t(
                "اتلغت الاستعادة. لم يتغير أي إعداد.",
                "Restore cancelled. No setting was changed."
            ))
            return
        }
        thread {
            val text = try {
                contentResolver.openInputStream(uri)?.use {
                    it.readBytes().toString(Charsets.UTF_8)
                }
            } catch (e: Exception) { null }
            runOnUiThread {
                if (text == null) {
                    showTools(t(
                        "فشل: تعذّرت قراءة الملف. لم يتغير أي إعداد.",
                        "Failed: could not read the file. No setting was changed."
                    ), error = true)
                    return@runOnUiThread
                }
                when (val result = BackupLogic.parse(text)) {
                    is BackupLogic.ParseResult.Rejected -> showTools(
                        if (arabic) result.reasonAr else result.reasonEn,
                        error = true
                    )
                    is BackupLogic.ParseResult.Ok -> {
                        val b = result.backup
                        localStore.saveMeta(b.meta)
                        controlsStore.saveSchedules(b.schedules)
                        controlsStore.saveQuotas(b.quotas)
                        arabic = b.arabic
                        getSharedPreferences("zyxel_ui", MODE_PRIVATE).edit()
                            .putBoolean("arabic", arabic).apply()
                        ScheduleAlarms.reschedule(this)
                        controlsStore.addLog(
                            "نسخ احتياطي: استُعيدت إعدادات محلية " +
                                "(${b.meta.size} اسم/مفضلة، " +
                                "${b.schedules.size} جدولة، " +
                                "${b.quotas.size} حد جيجا) بلا أسرار.", true
                        )
                        showTools(t(
                            "تمت الاستعادة: ${b.meta.size} اسم محلي/مفضلة، ${b.schedules.size} جدولة، ${b.quotas.size} حد جيجا. بيانات الدخول والاعتمادات لم تتغير.",
                            "Restored: ${b.meta.size} local names/favourites, ${b.schedules.size} schedules, ${b.quotas.size} GB limits. Login data and approvals unchanged."
                        ))
                    }
                }
            }
        }
    }

    private fun showHistory() {
        val root = column()
        root.addView(header(
            "history",
            t("السجل المحلي", "Local history"),
            t(
                "قراءات محفوظة على الموبايل فقط، من غير أي إرسال خارجي ومن غير أسرار.",
                "Readings stored on this phone only; nothing is sent anywhere, no secrets."
            ),
            null
        ))
        val entries = historyStore.load()
        if (entries.isEmpty()) {
            root.addView(emptyState(
                "history",
                t(
                    "لا قراءات محفوظة بعد. سجّل الدخول وحدّث أولًا.",
                    "No saved readings yet. Log in and refresh first."
                ),
                t(
                    "كل تحديث ناجح يضيف قراءة هنا بوقتها.",
                    "Every successful refresh adds a reading here with its time."
                )
            ))
        }
        for (e in entries) {
            val cardLayout = cardLayout()
            val headRow = hRow()
            headRow.addView(iconBadge("history", turquoise, okBg, 40))
            val timeCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply { marginStart = dp(10) }
            }
            timeCol.addView(TextView(this).apply {
                text = ExportLogic.timestamp(e.atMillis)
                setTextColor(textMain)
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
            })
            timeCol.addView(bodyText(
                t("الأجهزة (متصل/الكل): ", "Devices (connected/total): ") +
                    "${e.connectedCount}/${e.deviceCount}",
                textDim, 13f
            ))
            headRow.addView(timeCol)
            cardLayout.addView(headRow)
            cardLayout.addView(field(t("وقت القراءة", "Read at"), ExportLogic.timestamp(e.atMillis)))
            cardLayout.addView(field(
                t("الأجهزة (متصل/الكل)", "Devices (connected/total)"),
                "${e.connectedCount}/${e.deviceCount}"
            ))
            cardLayout.addView(field(
                t("أسماء الأجهزة", "Device names"),
                e.deviceNames.takeIf { it.isNotEmpty() }?.joinToString("، ")
            ))
            cardLayout.addView(field(t("حالة الخط", "Line status"), e.lineStatus))
            cardLayout.addView(field(t("مزامنة نزول", "Downstream sync"), e.downstreamRate))
            cardLayout.addView(field(t("مزامنة صعود", "Upstream sync"), e.upstreamRate))
            root.addView(cardLayout)
        }
        val clearBtn = secondaryButton(t("امسح السجل", "Clear history"))
        clearBtn.setOnClickListener {
            historyStore.clear()
            showHistory()
        }
        root.addView(clearBtn)
        val backBtn = secondaryButton(t("رجوع للأجهزة", "Back to devices"))
        backBtn.setOnClickListener { showDevices(lastDevices, lastLive, lastSavedAt) }
        root.addView(backBtn)
        root.addView(languageButton { showHistory() })
        setContent(root, "devices")
    }

    private fun exportAndShare(pdf: Boolean) {
        try {
            val readAt = if (lastSavedAt > 0) lastSavedAt else System.currentTimeMillis()
            val dir = File(cacheDir, "exports").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
                .format(Date(readAt))
            val file: File
            val mime: String
            if (pdf) {
                file = File(dir, "zyxel-export-$stamp.pdf")
                writePdf(
                    file,
                    ExportLogic.buildPdfLines(lastDevices, lastCard, readAt, arabic)
                )
                mime = "application/pdf"
            } else {
                file = File(dir, "zyxel-export-$stamp.csv")
                // UTF-8 BOM so Arabic opens correctly in spreadsheet apps.
                file.writeBytes(
                    byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
                        ExportLogic.buildCsv(lastDevices, lastCard, readAt, arabic)
                            .toByteArray(Charsets.UTF_8)
                )
                mime = "text/csv"
            }
            val uri = Uri.parse(
                "content://com.zizo.zyxel.exports/${file.name}"
            )
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(
                    Intent.EXTRA_SUBJECT,
                    t("تصدير راوتر Zyxel", "Zyxel router export")
                )
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            blockMessage = t(
                "اتعمل ملف التصدير: ${file.name}",
                "Export file created: ${file.name}"
            )
            blockMessageError = false
            startActivity(
                Intent.createChooser(
                    intent, t("مشاركة التصدير", "Share export")
                )
            )
        } catch (e: Exception) {
            blockMessage = t("فشل التصدير: ", "Export failed: ") +
                (e.message ?: e.javaClass.simpleName)
            blockMessageError = true
            showDevices(lastDevices, lastLive, lastSavedAt)
        }
    }

    private fun writePdf(file: File, lines: List<String>) {
        val doc = PdfDocument()
        val paint = Paint().apply {
            color = Color.BLACK
            textSize = 8.5f
        }
        val titlePaint = Paint().apply {
            color = Color.BLACK
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
        }
        var pageNum = 1
        var page = doc.startPage(
            PdfDocument.PageInfo.Builder(595, 842, pageNum).create()
        )
        var y = 48f
        val wrapped = lines.flatMap { line ->
            if (line.length <= 105) listOf(line)
            else line.chunked(105)
        }
        wrapped.forEachIndexed { idx, line ->
            if (y > 800f) {
                doc.finishPage(page)
                pageNum++
                page = doc.startPage(
                    PdfDocument.PageInfo.Builder(595, 842, pageNum).create()
                )
                y = 48f
            }
            page.canvas.drawText(
                line, 36f, y, if (idx == 0) titlePaint else paint
            )
            y += 17f
        }
        doc.finishPage(page)
        FileOutputStream(file).use { doc.writeTo(it) }
        doc.close()
    }

    // ---- Learn Mode -----------------------------------------------------
    // Embedded browser to the router's own page. The user logs in there
    // manually and blocks one device once; we only OBSERVE and record
    // the requests the page makes (secrets redacted, headers never
    // recorded). The app itself sends no blocking/write request here.

    private fun showLearnMode() {
        val recorded = learnStore.load().toMutableList()
        // Entries arrive on WebView/JS threads; UI renders on main.
        // All reads use a snapshot under the same lock writes use,
        // and renders are coalesced so a request flood cannot queue
        // unbounded UI work (real-router ConcurrentModification crash).
        val recording = AtomicBoolean(false)
        val renderPending = AtomicBoolean(false)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(16), dp(14), dp(16), dp(8))
            layoutDirection = if (arabic) View.LAYOUT_DIRECTION_RTL
            else View.LAYOUT_DIRECTION_LTR
        }

        // Header with a live recording-state pill.
        val headRow = hRow()
        headRow.addView(iconBadge("learn", yellow, warnBg, 44))
        val headText = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = dp(10) }
        }
        headText.addView(title(t("وضع التعلّم", "Learn Mode")))
        val recPill = pill(
            "○ " + t("لا تسجيل", "Not recording"), textDim, grayBg
        )
        headText.addView(recPill)
        headRow.addView(headText)
        root.addView(headRow)

        // Numbered steps in a compact 2x2 grid so the router page
        // below keeps a usable height on small screens.
        val stepTexts = listOf(
            t("ابدأ التسجيل", "Start recording"),
            t("سجّل دخولك بنفسك في صفحة الراوتر", "Log in yourself on the router page"),
            t("احظر مرة، أو افتح إحصائيات، أو حدّد سرعة QoS", "Block once, open statistics, or set QoS speed"),
            t("أوقف واحفظ، ثم اعتمد المرشح تحت", "Stop, save, then approve below")
        )
        for (rowIdx in 0..1) {
            val gridRow = hRow()
            for (colIdx in 0..1) {
                val i = rowIdx * 2 + colIdx
                val cell = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = rounded(surface, 14, stroke)
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.MATCH_PARENT, 1f
                    ).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) }
                    layoutDirection = if (arabic) View.LAYOUT_DIRECTION_RTL
                    else View.LAYOUT_DIRECTION_LTR
                }
                cell.addView(pill("${i + 1}", onYellow, yellow))
                cell.addView(bodyText(stepTexts[i], textMain, 12.5f).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    ).apply { marginStart = dp(8) }
                })
                gridRow.addView(cell)
            }
            root.addView(gridRow)
        }
        root.addView(bodyText(t(
            "للعدّادات: افتح صفحة إحصائيات/استهلاك (Statistics/Traffic) أثناء التسجيل، ثم اعتمد الطلب الذي رجع عدّادات فعلًا. لسرعة الفيديو: افتح صفحة QoS/تحديد سرعة/Parental Control وحدّد سرعة جهاز واحد يدويًا، ثم اعتمد الطلب المسجل. الأسرار محجوبة.",
            "For counters: open a Statistics/Traffic page while recording, then approve the request that actually returned counters. For video speed: open a QoS/rate-limit/Parental Control page and set one device's speed manually, then approve the recorded request. Secrets are redacted."
        ), textMuted, 12f).apply { setPadding(0, dp(2), 0, dp(2)) })

        val status = statusText(null)
        val listText = TextView(this).apply {
            setTextColor(textMain)
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(6), 0, dp(6))
        }
        val approvalLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        var renderListRef: () -> Unit = {}
        fun renderApprovals() {
            approvalLayout.removeAllViews()
            approvalLayout.addView(sectionTitle(t(
                "اعتماد طلب الحظر المسجل",
                "Approve the recorded blocking request"
            )))
            val approvedNow = blockStore.load()
            if (approvedNow != null) {
                approvalLayout.addView(banner(
                    t(
                        "يوجد طلب معتمد: ${approvedNow.method} ${approvedNow.url}",
                        "An approved request exists: ${approvedNow.method} ${approvedNow.url}"
                    ), "check", turquoise, okBg
                ))
                val clearApproval = secondaryButton(t(
                    "إلغاء الاعتماد وقفل الحظر", "Revoke approval and lock blocking"
                ))
                clearApproval.setOnClickListener {
                    blockStore.clear()
                    status.text = t(
                        "اتلغى الاعتماد. الحظر مقفل حتى اعتماد تسجيل حقيقي.",
                        "Approval revoked. Blocking is locked until a real recording is approved."
                    )
                    status.setTextColor(yellow)
                    renderListRef()
                }
                approvalLayout.addView(clearApproval)
            }
            // Approvable candidates first: a busy router page can
            // record hundreds of requests, and the real blocking
            // request must not be buried at the end of the list.
            val cands = LearnModeLogic.candidates(LearnModeLogic.snapshot(recorded))
                .sortedBy { cand ->
                    if (BlockingLogic.validateCandidate(cand)
                        is TemplateValidation.Ok) 0 else 1
                }
            if (cands.isEmpty()) {
                approvalLayout.addView(emptyState(
                    "learn",
                    t(
                        "لا طلبات مرشحة بعد. سجّل حظرًا يدويًا واحدًا على راوترك أولًا.",
                        "No candidates yet. Record one manual block on your router first."
                    ),
                    t(
                        "الطلب المرشح الصحيح سيظهر هنا للاعتماد.",
                        "The correct candidate request will appear here for approval."
                    )
                ))
            }
            if (cands.size > 3) {
                approvalLayout.addView(bodyText(t(
                    "يُعرض أول 3 مرشحين من ${cands.size}، والقابل للاعتماد أولًا.",
                    "Showing first 3 of ${cands.size} candidates, approvable first."
                ), textMuted, 12.5f))
            }
            for (cand in cands.take(3)) {
                val path = cand.url.substringAfter("://", cand.url)
                    .substringAfter('/', "/" + cand.url)
                val label = "${cand.method} /$path"
                val candCard = cardLayout()
                candCard.addView(TextView(this).apply {
                    text = label
                    setTextColor(textMain)
                    textSize = 13.5f
                    typeface = Typeface.MONOSPACE
                    setPadding(0, 0, 0, dp(4))
                })
                if (!cand.body.isNullOrEmpty()) {
                    candCard.addView(TextView(this).apply {
                        text = cand.body
                        setTextColor(textMuted)
                        textSize = 11f
                        typeface = Typeface.MONOSPACE
                        setPadding(0, 0, 0, dp(6))
                    })
                }
                when (val v = BlockingLogic.validateCandidate(cand)) {
                    is TemplateValidation.Ok -> {
                        val btn = primaryButton(t(
                            "اعتماد هذا الطلب للحظر: $label",
                            "Approve this request for blocking: $label"
                        ))
                        btn.setOnClickListener {
                            blockStore.save(v.template)
                            status.text = t(
                                "اتعتمد الطلب المسجل. الحظر مفعّل الآن من شاشة الأجهزة، وكل عملية تتحقق بإعادة القراءة.",
                                "Recorded request approved. Blocking is now enabled from the devices screen; every action is verified by re-reading."
                            )
                            status.setTextColor(turquoise)
                            renderListRef()
                        }
                        candCard.addView(btn)
                    }
                    is TemplateValidation.Locked -> {
                        val btn = primaryButton(t(
                            "طلب مقفل لا يمكن اعتماده: $label",
                            "Locked request, cannot approve: $label"
                        ))
                        btn.isEnabled = false
                        btn.alpha = 0.45f
                        candCard.addView(btn)
                        candCard.addView(banner(
                            if (arabic) v.reasonAr else v.reasonEn,
                            "lock", yellow, warnBg
                        ))
                    }
                }
                approvalLayout.addView(candCard)
            }
        }
        fun renderUsageApprovals() {
            approvalLayout.addView(sectionTitle(t(
                "اعتماد طلب عدّادات الاستهلاك المسجل",
                "Approve the recorded usage-counter request"
            )))
            val approvedUsage = usageStore.load()
            if (approvedUsage != null) {
                approvalLayout.addView(banner(
                    t(
                        "يوجد طلب عدّادات معتمد: ${approvedUsage.method} ${approvedUsage.url}",
                        "An approved counter request exists: ${approvedUsage.method} ${approvedUsage.url}"
                    ), "check", turquoise, okBg
                ))
                val clearUsage = secondaryButton(t(
                    "إلغاء اعتماد العدّادات", "Revoke counter approval"
                ))
                clearUsage.setOnClickListener {
                    usageStore.clear()
                    lastRouterCounters = emptyList()
                    status.text = t(
                        "اتلغى اعتماد العدّادات. تبقى «غير متاح» حتى اعتماد تسجيل حقيقي.",
                        "Counter approval revoked. Counters stay “Unavailable” until a real recording is approved."
                    )
                    status.setTextColor(yellow)
                    renderListRef()
                }
                approvalLayout.addView(clearUsage)
            }
            val stats = UsageLogic.statsCandidates(
                LearnModeLogic.snapshot(recorded)
            ).sortedBy { cand ->
                if (UsageLogic.validateCandidate(cand)
                    is UsageTemplateValidation.Ok) 0 else 1
            }
            if (stats.isEmpty()) {
                approvalLayout.addView(emptyState(
                    "history",
                    t(
                        "لا طلبات إحصائيات مرشحة بعد. سجّل فتح صفحة إحصائيات/استهلاك في راوترك أولًا.",
                        "No statistics candidates yet. Record opening a statistics/usage page on your router first."
                    ),
                    t(
                        "الطلب الذي يرجع عدّادات فعلًا سيظهر هنا للاعتماد.",
                        "The request that actually returns counters will appear here for approval."
                    )
                ))
            }
            if (stats.size > 10) {
                approvalLayout.addView(bodyText(t(
                    "يُعرض أول 10 مرشحين من ${stats.size}، والقابل للاعتماد أولًا.",
                    "Showing first 10 of ${stats.size} candidates, approvable first."
                ), textMuted, 12.5f))
            }
            for (cand in stats.take(3)) {
                val path = cand.url.substringAfter("://", cand.url)
                    .substringAfter('/', "/" + cand.url)
                val label = "${cand.method} /$path"
                val candCard = cardLayout()
                candCard.addView(TextView(this).apply {
                    text = label
                    setTextColor(textMain)
                    textSize = 13.5f
                    typeface = Typeface.MONOSPACE
                    setPadding(0, 0, 0, dp(4))
                })
                val found = UsageLogic.countersIn(cand.responseSnippet)
                candCard.addView(bodyText(
                    if (found.isEmpty()) t(
                        "الرد المسجل: لا عدّادات قابلة للقراءة.",
                        "Recorded response: no parseable counters."
                    ) else t(
                        "الرد المسجل يحتوي عدّادات: " +
                            found.take(4).joinToString("، ") {
                                "${it.label}=${it.value}"
                            },
                        "Recorded response contains counters: " +
                            found.take(4).joinToString(", ") {
                                "${it.label}=${it.value}"
                            }
                    ), textMuted, 12f
                ))
                when (val v = UsageLogic.validateCandidate(cand)) {
                    is UsageTemplateValidation.Ok -> {
                        val btn = primaryButton(t(
                            "اعتماد هذا الطلب للعدّادات: $label",
                            "Approve this request for counters: $label"
                        ))
                        btn.setOnClickListener {
                            usageStore.save(v.template)
                            status.text = t(
                                "اتعتمد طلب العدّادات المسجل. اقرأه يدويًا من قسم الاستهلاك.",
                                "Recorded counter request approved. Read it manually from the usage section."
                            )
                            status.setTextColor(turquoise)
                            renderListRef()
                        }
                        candCard.addView(btn)
                    }
                    is UsageTemplateValidation.Locked -> {
                        val btn = primaryButton(t(
                            "طلب مقفل لا يمكن اعتماده: $label",
                            "Locked request, cannot approve: $label"
                        ))
                        btn.isEnabled = false
                        btn.alpha = 0.45f
                        candCard.addView(btn)
                        candCard.addView(banner(
                            if (arabic) v.reasonAr else v.reasonEn,
                            "lock", yellow, warnBg
                        ))
                    }
                }
                approvalLayout.addView(candCard)
            }
        }
        fun renderQosApprovals() {
            approvalLayout.addView(sectionTitle(t(
                "اعتماد طلب حد السرعة QoS المسجل",
                "Approve the recorded QoS speed-limit request"
            )))
            approvalLayout.addView(bodyText(t(
                "جودة الفيديو لا تُفرض من التطبيق داخل تطبيقات أخرى؛ حد السرعة من الراوتر هو الطريق الحقيقي، والمستويات تقريبية فقط.",
                "Video quality cannot be forced by the app inside other apps; a router speed limit is the real path, and levels are approximate only."
            ), textMuted, 12.5f))
            val approvedQos = controlsStore.qosTemplate()
            if (approvedQos != null) {
                approvalLayout.addView(banner(
                    t(
                        "يوجد طلب QoS معتمد: ${approvedQos.method} ${approvedQos.url} — حقل ${approvedQos.rateField}",
                        "An approved QoS request exists: ${approvedQos.method} ${approvedQos.url} — field ${approvedQos.rateField}"
                    ), "check", turquoise, okBg
                ))
                val clearQos = secondaryButton(t(
                    "إلغاء اعتماد QoS", "Revoke QoS approval"
                ))
                clearQos.setOnClickListener {
                    controlsStore.clearQosTemplate()
                    status.text = t(
                        "اتلغى اعتماد QoS. حد السرعة «غير متاح» حتى اعتماد تسجيل حقيقي.",
                        "QoS approval revoked. Speed limit stays “Unavailable” until a real recording is approved."
                    )
                    status.setTextColor(yellow)
                    renderListRef()
                }
                approvalLayout.addView(clearQos)
            }
            val qosCands = QosLogic.qosCandidates(
                LearnModeLogic.snapshot(recorded)
            ).sortedBy { cand ->
                if (QosLogic.validateCandidate(cand) is QosValidation.Ok) 0 else 1
            }
            if (qosCands.isEmpty()) {
                approvalLayout.addView(emptyState(
                    "history",
                    t(
                        "لا طلبات QoS مرشحة بعد. سجّل تحديد سرعة جهاز واحد من صفحة QoS في راوترك أولًا.",
                        "No QoS candidates yet. Record setting one device's speed on your router QoS page first."
                    ),
                    t(
                        "الطلب المسجل الصحيح سيظهر هنا للاعتماد.",
                        "The correct recorded request will appear here for approval."
                    )
                ))
            }
            if (qosCands.size > 10) {
                approvalLayout.addView(bodyText(t(
                    "يُعرض أول 10 مرشحين من ${qosCands.size}، والقابل للاعتماد أولًا.",
                    "Showing first 10 of ${qosCands.size} candidates, approvable first."
                ), textMuted, 12.5f))
            }
            for (cand in qosCands.take(3)) {
                val path = cand.url.substringAfter("://", cand.url)
                    .substringAfter('/', "/" + cand.url)
                val label = "${cand.method} /$path"
                val candCard = cardLayout()
                candCard.addView(TextView(this).apply {
                    text = label
                    setTextColor(textMain); textSize = 13.5f
                    typeface = Typeface.MONOSPACE
                    setPadding(0, 0, 0, dp(4))
                })
                if (!cand.body.isNullOrEmpty()) {
                    candCard.addView(TextView(this).apply {
                        text = cand.body
                        setTextColor(textMuted); textSize = 11f
                        typeface = Typeface.MONOSPACE
                        setPadding(0, 0, 0, dp(6))
                    })
                }
                when (val v = QosLogic.validateCandidate(cand)) {
                    is QosValidation.Ok -> {
                        val btn = primaryButton(t(
                            "اعتماد هذا الطلب لحد السرعة: $label",
                            "Approve this request for speed limit: $label"
                        ))
                        btn.setOnClickListener {
                            controlsStore.saveQosTemplate(v.template)
                            status.text = t(
                                "اتعتمد طلب QoS المسجل. مستويات السرعة التقريبية في تحكم كل جهاز.",
                                "Recorded QoS request approved. Approximate speed levels are in each device's controls."
                            )
                            status.setTextColor(turquoise)
                            renderListRef()
                        }
                        candCard.addView(btn)
                    }
                    is QosValidation.Locked -> {
                        val btn = primaryButton(t(
                            "طلب مقفل لا يمكن اعتماده: $label",
                            "Locked request, cannot approve: $label"
                        ))
                        btn.isEnabled = false; btn.alpha = 0.45f
                        candCard.addView(btn)
                        candCard.addView(banner(
                            if (arabic) v.reasonAr else v.reasonEn,
                            "lock", yellow, warnBg
                        ))
                    }
                }
                approvalLayout.addView(candCard)
            }
        }
        fun renderList() {
            val snap = LearnModeLogic.snapshot(recorded)
            val candidates = LearnModeLogic.candidates(snap)
            val statsCandidates = UsageLogic.statsCandidates(snap)
            val qosCandidates = QosLogic.qosCandidates(snap)
            val sb = StringBuilder()
            sb.append(
                t(
                    "طلبات مسجلة: ${snap.size} — مرشحة للحظر: ${candidates.size} — مرشحة للعدّادات: ${statsCandidates.size} — مرشحة لسرعة QoS: ${qosCandidates.size}\n",
                    "Recorded: ${snap.size} — blocking candidates: ${candidates.size} — counter candidates: ${statsCandidates.size} — QoS speed candidates: ${qosCandidates.size}\n"
                )
            )
            for (r in snap.takeLast(10)) {
                sb.append("${r.method} ${r.url}")
                if (!r.body.isNullOrEmpty()) sb.append("\n  body: ${r.body}")
                sb.append("\n")
            }
            listText.text = sb.toString()
            renderApprovals()
            renderUsageApprovals()
            renderQosApprovals()
        }
        renderListRef = { renderList() }
        renderList()

        lateinit var webView: WebView
        var onAlreadyInUseHook: () -> Unit = {}
        fun addEntry(method: String, url: String, body: String?, ct: String?, src: String, response: String? = null) {
            if (!recording.get()) return
            val plainResponse = response?.let {
                client?.decryptRecordedResponse(it) ?: it
            }
            val entry = LearnModeLogic.record(
                System.currentTimeMillis(), method, url, body, ct, src,
                plainResponse
            )
            synchronized(recorded) {
                if (!recording.get()) return
                LearnModeLogic.addDeduped(recorded, entry)
            }
            if (renderPending.compareAndSet(false, true)) {
                runOnUiThread {
                    android.os.Handler(mainLooper).postDelayed({
                        renderPending.set(false)
                        renderList()
                    }, 250)
                }
            }
        }

        webView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            // Router login pages are desktop-wide and tall: fit the
            // whole page width (no cropped fields) and let the user
            // pinch-zoom or use the zoom buttons (ui7 real-phone fix).
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.setSupportZoom(true)
            settings.builtInZoomControls = true
            settings.displayZoomControls = true
            isVerticalScrollBarEnabled = true
            isHorizontalScrollBarEnabled = true
            // The page must scroll inside the WebView, not drag the
            // outer Learn screen, while the finger is on it.
            setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE ->
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                }
                false
            }
            addJavascriptInterface(object {
                @JavascriptInterface
                fun record(method: String, url: String, body: String, contentType: String) {
                    addEntry(method, url, body.ifEmpty { null },
                        contentType.ifEmpty { null }, "js")
                }

                @JavascriptInterface
                fun recordResponse(method: String, url: String, body: String, contentType: String, response: String) {
                    addEntry(method, url, body.ifEmpty { null },
                        contentType.ifEmpty { null }, "js",
                        response.ifEmpty { null })
                }
            }, "ZyxelLearn")
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?, request: WebResourceRequest?
                ): WebResourceResponse? {
                    if (request != null) {
                        addEntry(
                            request.method ?: "GET",
                            request.url?.toString() ?: "",
                            null, null, "intercept"
                        )
                    }
                    return null
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    view?.evaluateJavascript(LEARN_HOOK_JS, null)
                    // ui8: surface the single-admin-session block
                    // with guidance instead of leaving the user
                    // staring at the router's English error.
                    view?.evaluateJavascript(
                        "(function(){return document.body?" +
                            "document.body.innerText.slice(0,4000):''})()"
                    ) { value ->
                        if (LearnSessionLogic.isAlreadyInUse(value)) {
                            runOnUiThread { onAlreadyInUseHook() }
                        }
                    }
                }
            }
        }

        // Fullscreen router page (ui7): declared here so starting a
        // recording can open it; implemented after webCard exists.
        var fullStopBtn: Button? = null
        var fullHint: TextView? = null
        var openRouterFull: () -> Unit = {}

        // ui8 single-admin-session handling. SPEC documents no
        // logout endpoint, so releasing is LOCAL ONLY (drop
        // sessionkey/AES/cookies, stop app reads) and the UI says
        // so honestly: the router-side session may need a minute
        // to expire, or another open router page closed first.
        var learnBase: String? = null
        var sessionState = LearnSessionLogic.State.APP_SESSION
        var sessionBusy = false
        val sessionLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val sessionText = bodyText("", textMain, 13.5f)
        val retryBtn = secondaryButton(t("إعادة المحاولة", "Retry"))
        val returnBtn = primaryButton(t(
            "رجوع لجلسة التطبيق", "Back to app session"))
        sessionLayout.addView(sessionText)
        val sessionRow = hRow()
        retryBtn.layoutParams = LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ).apply { setMargins(dp(3), dp(4), dp(3), dp(4)) }
        returnBtn.layoutParams = LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ).apply { setMargins(dp(3), dp(4), dp(3), dp(4)) }
        sessionRow.addView(retryBtn)
        sessionRow.addView(returnBtn)
        sessionLayout.addView(sessionRow)

        fun releasedStepText() = t(
            "حرّرنا جلسة التطبيق، دلوقتي ادخل من صفحة الراوتر. التحرير محلي فقط (لا يوجد أمر خروج موثق من الراوتر)، فقد يحتاج الراوتر دقيقة لينهي الجلسة القديمة. لو ظهر «already in use» اقفل أي صفحة راوتر مفتوحة في متصفح أو جهاز تاني واستنى دقيقة ثم اضغط «إعادة المحاولة».",
            "We released the app session; now log in on the router page. The release is local only (no documented router logout), so the router may need a minute to expire the old session. If “already in use” appears, close any router page open in another browser/device, wait a minute, then tap Retry."
        )
        fun showSessionStep(msg: String) {
            sessionText.text = msg
            sessionLayout.visibility = View.VISIBLE
            fullHint?.text = msg
        }
        fun clearWebCookies() {
            try {
                CookieManager.getInstance().removeAllCookies(null)
                CookieManager.getInstance().flush()
            } catch (e: Exception) { /* best effort only */ }
        }
        fun releaseAppSession() {
            learnBase = client?.baseUrl
                ?: credentialStore.load()?.let {
                    ZyxelClient.normalizeBase(it.host)
                } ?: "http://192.168.1.1"
            client?.logout() // local: sessionkey/AES/cookies dropped
            client = null
            lastLive = false
            sessionState = LearnSessionLogic.State.RELEASED_FOR_LEARN
            clearWebCookies()
            webView.clearCache(true)
            webView.clearHistory()
            showSessionStep(releasedStepText())
        }
        fun onAlreadyInUse() {
            sessionState = LearnSessionLogic.nextOnPageText(
                sessionState, "already in use")
            val msg = t(
                "الراوتر لسه بيقول «This username is already in use»: اقفل أي صفحة راوتر مفتوحة في متصفح أو جهاز تاني، واستنى دقيقة لانتهاء الجلسة القديمة، ثم اضغط «إعادة المحاولة» وادخل من صفحة الراوتر.",
                "The router still says “This username is already in use”: close any router page open in another browser/device, wait a minute for the old session to expire, then tap Retry and log in on the router page."
            )
            showSessionStep(msg)
            status.text = msg
            status.setTextColor(yellow)
        }
        fun retryRouterPage() {
            clearWebCookies()
            val base = learnBase ?: client?.baseUrl
                ?: credentialStore.load()?.let {
                    ZyxelClient.normalizeBase(it.host)
                } ?: "http://192.168.1.1"
            learnBase = base
            if (sessionState == LearnSessionLogic.State.ALREADY_IN_USE) {
                sessionState = LearnSessionLogic.State.RELEASED_FOR_LEARN
            }
            showSessionStep(releasedStepText())
            webView.loadUrl(base)
        }
        onAlreadyInUseHook = { onAlreadyInUse() }
        retryBtn.setOnClickListener { retryRouterPage() }
        lateinit var toggleBtnRef: Button
        fun returnToAppSession() {
            if (sessionBusy) return
            if (recording.get()) toggleBtnRef.performClick() // stop+save first
            val creds = sessionCreds ?: credentialStore.load()
            if (creds == null) {
                showLogin(t(
                    "انتهى التسجيل. سجّل دخول التطبيق من جديد.",
                    "Recording finished. Log the app in again."))
                return
            }
            sessionBusy = true
            returnBtn.isEnabled = false
            status.text = t(
                "جارٍ الرجوع لجلسة التطبيق…", "Returning to the app session…")
            status.setTextColor(yellow)
            thread {
                try {
                    val c = ZyxelClient(creds.host)
                    c.login(creds.username, creds.password)
                    val devices = c.readLanHosts()
                    noteDevicesRead(devices)
                    cache.save(devices)
                    runOnUiThread {
                        sessionBusy = false
                        returnBtn.isEnabled = true
                        client = c
                        lastDevices = devices
                        lastLive = true
                        lastSavedAt = System.currentTimeMillis()
                        sessionState = LearnSessionLogic.State.RETURNED
                        sessionLayout.visibility = View.GONE
                        status.text = t(
                            "رجعنا لجلسة التطبيق وتأكدنا بقراءة الأجهزة من الراوتر. تقدر تعتمد المرشح تحت أو ترجع للأجهزة.",
                            "Back on the app session, verified by reading devices from the router. Approve a candidate below or go back to devices.")
                        status.setTextColor(turquoise)
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        sessionBusy = false
                        returnBtn.isEnabled = true
                        val msg = t(
                            "لسه مش قادرين نرجع لجلسة التطبيق (${e.message ?: e.javaClass.simpleName}). غالبًا صفحة الراوتر لسه ماسكة الجلسة: اقفلها أو استنى دقيقة ثم اضغط «رجوع لجلسة التطبيق» تاني.",
                            "Still cannot return to the app session (${e.message ?: e.javaClass.simpleName}). The router page probably still holds the session: close it or wait a minute, then tap Back to app session again.")
                        showSessionStep(msg)
                        status.text = msg
                        status.setTextColor(danger)
                    }
                }
            }
        }
        returnBtn.setOnClickListener { returnToAppSession() }
        val toggleBtn = primaryButton(t("●  ابدأ التسجيل", "●  Start recording"))
        toggleBtnRef = toggleBtn
        toggleBtn.setOnClickListener {
            val nowRecording = !recording.get()
            recording.set(nowRecording)
            if (nowRecording) {
                toggleBtn.text = t("■  أوقف التسجيل واحفظ", "■  Stop recording & save")
                fullStopBtn?.text = toggleBtn.text
                recPill.text = "● " + t("جارٍ التسجيل", "Recording")
                recPill.setTextColor(onYellow)
                recPill.background = rounded(yellow, 999, null)
                status.text = t(
                    "التسجيل شغال. سجّل دخولك واحظر جهازًا واحدًا يدويًا، أو افتح صفحة إحصائيات/استهلاك.",
                    "Recording. Log in and block one device manually, or open a statistics/usage page."
                )
                // ui8: free the single admin session BEFORE the
                // router page tries to log in, or it is rejected
                // as "already in use" (real-phone finding).
                releaseAppSession()
                status.text = releasedStepText()
                status.setTextColor(yellow)
                webView.loadUrl(learnBase ?: "http://192.168.1.1")
                // Login fields must be reachable immediately: open
                // the router page fullscreen when recording starts.
                openRouterFull()
            } else {
                toggleBtn.text = t("●  ابدأ التسجيل", "●  Start recording")
                fullStopBtn?.text = toggleBtn.text
                recPill.text = "○ " + t("لا تسجيل", "Not recording")
                recPill.setTextColor(textDim)
                recPill.background = rounded(grayBg, 999, null)
                val snap = LearnModeLogic.snapshot(recorded)
                learnStore.save(snap)
                status.text = t(
                    "اتحفظ التسجيل محليًا (${snap.size} طلب).",
                    "Recording saved locally (${snap.size} requests)."
                )
                status.setTextColor(turquoise)
                if (!LearnSessionLogic.appMayRead(sessionState)) {
                    showSessionStep(t(
                        "انتهى التسجيل واتحفظ. اضغط «رجوع لجلسة التطبيق» عشان التطبيق يدخل من جديد ويقرأ الأجهزة، أو اعتمد المرشح تحت الأول.",
                        "Recording finished and saved. Tap Back to app session so the app logs in again and reads devices, or approve a candidate below first."))
                }
                renderList()
            }
        }
        root.addView(toggleBtn)
        root.addView(status)
        root.addView(sessionLayout)

        val webCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(surface, 16, stroke)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(420)
            ).apply { setMargins(0, dp(6), 0, dp(6)) }
        }
        webCard.addView(webView)

        // Expand button + fullscreen dialog hosting the SAME WebView
        // (recording, hooks and redaction keep running untouched).
        val expandBtn = yellowButton(t(
            "⛶  تكبير صفحة الراوتر", "⛶  Expand router page"
        ))
        openRouterFull = {
            if (webView.parent !== webCard) {
                // Already fullscreen; nothing to do.
            } else {
                val dialog = Dialog(this)
                dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
                val fullRoot = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(bg)
                    layoutDirection = if (arabic) View.LAYOUT_DIRECTION_RTL
                    else View.LAYOUT_DIRECTION_LTR
                }
                val bar = hRow()
                bar.setPadding(dp(8), dp(8), dp(8), dp(4))
                val closeBtn = secondaryButton(t("✕ إغلاق", "✕ Close")).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    ).apply { setMargins(dp(3), 0, dp(3), 0) }
                }
                val zoomOutBtn = secondaryButton("−").apply {
                    layoutParams = LinearLayout.LayoutParams(
                        dp(56), ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(dp(3), 0, dp(3), 0) }
                    contentDescription = t("تصغير الصفحة", "Zoom out")
                }
                val zoomInBtn = secondaryButton("+").apply {
                    layoutParams = LinearLayout.LayoutParams(
                        dp(56), ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(dp(3), 0, dp(3), 0) }
                    contentDescription = t("تكبير الصفحة", "Zoom in")
                }
                val stopBtn = primaryButton(toggleBtn.text.toString()).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f
                    ).apply { setMargins(dp(3), 0, dp(3), 0) }
                }
                fullStopBtn = stopBtn
                zoomOutBtn.setOnClickListener { webView.zoomOut() }
                zoomInBtn.setOnClickListener { webView.zoomIn() }
                closeBtn.setOnClickListener { dialog.dismiss() }
                stopBtn.setOnClickListener {
                    val wasRecording = recording.get()
                    toggleBtn.performClick()
                    if (wasRecording) dialog.dismiss()
                }
                bar.addView(closeBtn)
                bar.addView(zoomOutBtn)
                bar.addView(zoomInBtn)
                bar.addView(stopBtn)
                fullRoot.addView(bar)
                val retryRow = hRow()
                retryRow.setPadding(dp(8), 0, dp(8), dp(2))
                val fullRetryBtn = secondaryButton(t(
                    "إعادة المحاولة", "Retry")).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    ).apply { setMargins(dp(3), 0, dp(3), 0) }
                }
                fullRetryBtn.setOnClickListener { retryRouterPage() }
                retryRow.addView(fullRetryBtn)
                fullRoot.addView(retryRow)
                val hint = bodyText(
                    if (sessionLayout.visibility == View.VISIBLE)
                        sessionText.text.toString()
                    else t(
                        "مرّر داخل الصفحة للوصول لخانات الدخول، وقرّص أو استخدم + و− للتكبير. التسجيل شغال والأسرار محجوبة.",
                        "Scroll inside the page to reach the login fields; pinch or use + and − to zoom. Recording is on and secrets are redacted."),
                    textMuted, 12.5f)
                hint.setPadding(dp(12), 0, dp(12), dp(6))
                fullHint = hint
                fullRoot.addView(hint)
                webCard.removeView(webView)
                webView.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
                )
                fullRoot.addView(webView)
                dialog.setContentView(fullRoot)
                dialog.setOnKeyListener { _, keyCode, event ->
                    if (keyCode == KeyEvent.KEYCODE_BACK &&
                        event.action == KeyEvent.ACTION_UP) {
                        if (webView.canGoBack()) webView.goBack()
                        else dialog.dismiss()
                        true
                    } else false
                }
                dialog.setOnDismissListener {
                    fullStopBtn = null
                    fullHint = null
                    (webView.parent as? ViewGroup)?.removeView(webView)
                    webView.layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
                    )
                    webCard.addView(webView)
                }
                if (webView.url.isNullOrEmpty()) {
                    val base = learnBase ?: client?.baseUrl
                        ?: credentialStore.load()?.let {
                            ZyxelClient.normalizeBase(it.host)
                        } ?: "http://192.168.1.1"
                    webView.loadUrl(base)
                }
                dialog.show()
                dialog.window?.setLayout(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT
                )
            }
        }
        expandBtn.setOnClickListener { openRouterFull() }
        root.addView(expandBtn)
        root.addView(webCard)

        val clearBtn = secondaryButton(t("امسح التسجيل", "Clear recording"))
        clearBtn.setOnClickListener {
            synchronized(recorded) { recorded.clear() }
            learnStore.clear()
            blockStore.clear()
            usageStore.clear()
            controlsStore.clearQosTemplate()
            lastRouterCounters = emptyList()
            renderList()
            status.text = t("اتمسح التسجيل واتلغى أي اعتماد. الحظر والعدّادات وحد السرعة مقفلون.", "Recording cleared and any approval revoked. Blocking, counters and speed limit are locked.")
            status.setTextColor(textDim)
        }
        val backBtn = secondaryButton(t("رجوع للأجهزة", "Back to devices"))
        backBtn.setOnClickListener {
            webView.stopLoading()
            showDevices(lastDevices, lastLive, lastSavedAt)
        }
        val listColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(sectionTitle(t("التسجيل والاعتماد", "Recording & approval")))
            addView(listText)
            addView(approvalLayout)
            addView(clearBtn)
            addView(backBtn)
            addView(languageButton { showLearnMode() })
        }
        // Whole Learn screen scrolls (ui4 emulator finding): the
        // approval candidates/buttons below the router page must be
        // reachable; a fixed layout squeezed them into a tiny strip.
        root.addView(listColumn)
        setContent(root, "learn")
    }

    companion object {
        // Hooks fetch/XHR/form-submit so request BODIES are captured too
        // (shouldInterceptRequest alone never sees bodies). Password
        // inputs are skipped in JS, and Kotlin redacts again before
        // anything is stored. Observation only: originals still run.
        private const val LEARN_HOOK_JS = """
(function(){
  if (window.__zyxelLearnHooked) return;
  window.__zyxelLearnHooked = true;
  function absUrl(u){ try{ return new URL(String(u||''), location.href).href; }catch(e){ return String(u||''); } }
  function rec(m,u,b,ct){ try{ ZyxelLearn.record(m||'GET', absUrl(u), b?String(b):'', ct||''); }catch(e){} }
  function recResp(m,u,b,ct,resp){ try{ ZyxelLearn.recordResponse(m||'GET', absUrl(u), b?String(b):'', ct||'', resp?String(resp).slice(0,8000):''); }catch(e){} }
  var of = window.fetch;
  if (of) {
    window.fetch = function(input, init){
      try {
        var url = (typeof input === 'string') ? input : (input && input.url);
        var method = (init && init.method) || (input && input.method) || 'GET';
        var body = init && init.body;
        var ct = '';
        try { ct = (init && init.headers && init.headers['Content-Type']) || ''; } catch(e){}
        rec(method, url, (typeof body === 'string') ? body : '', ct);
        var p = of.apply(this, arguments);
        try {
          p.then(function(resp){
            try {
              resp.clone().text().then(function(txt){
                recResp(method, url, (typeof body === 'string') ? body : '', ct, txt);
              }).catch(function(){});
            } catch(e){}
            return resp;
          }).catch(function(){});
        } catch(e){}
        return p;
      } catch(e){}
      return of.apply(this, arguments);
    };
  }
  var xo = XMLHttpRequest.prototype.open;
  var xs = XMLHttpRequest.prototype.send;
  XMLHttpRequest.prototype.open = function(m,u){ this.__zm=m; this.__zu=u; return xo.apply(this, arguments); };
  XMLHttpRequest.prototype.send = function(b){
    var self = this;
    try {
      rec(this.__zm||'GET', this.__zu||'', (typeof b==='string')?b:'', '');
      this.addEventListener('load', function(){
        try {
          var txt = '';
          try { txt = self.responseText || ''; } catch(e){}
          recResp(self.__zm||'GET', self.__zu||'',
                  (typeof b==='string')?b:'', '', txt);
        } catch(e){}
      });
    } catch(e){}
    return xs.apply(this, arguments);
  };
  document.addEventListener('submit', function(ev){
    try {
      var f = ev.target; var parts = [];
      for (var i=0;i<f.elements.length;i++){
        var el = f.elements[i];
        if (!el.name) continue;
        if ((el.type||'').toLowerCase() === 'password') continue;
        parts.push(encodeURIComponent(el.name)+'='+encodeURIComponent(el.value||''));
      }
      rec((f.method||'GET').toUpperCase(), f.action||location.href,
          parts.join('&'), 'application/x-www-form-urlencoded');
    } catch(e){}
  }, true);
})();
"""
    }

    // ---- view helpers (design system) -----------------------------------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun rounded(fill: Int, radiusDp: Int, strokeColor: Int?): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            if (strokeColor != null) setStroke(dp(1), strokeColor)
        }

    private fun column(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(bg)
        setPadding(dp(16), dp(18), dp(16), dp(20))
        layoutDirection = if (arabic) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
    }

    private fun hRow(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutDirection = if (arabic) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
    }

    /** Hero card with a turquoise gradient (home summary / login). */
    private fun gradientCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(
                Color.parseColor("#0E3A41"),
                Color.parseColor("#102E35"),
                Color.parseColor("#0C3833")
            )
        ).apply {
            cornerRadius = dp(22).toFloat()
            setStroke(dp(1), stroke)
        }
        setPadding(dp(16), dp(16), dp(16), dp(16))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, dp(6), 0, dp(6)) }
        layoutDirection = if (arabic) View.LAYOUT_DIRECTION_RTL
        else View.LAYOUT_DIRECTION_LTR
    }

    /** Selectable filter/sort chip, touch target at least 48dp tall. */
    private fun chip(label: String, selected: Boolean, onTap: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            typeface = if (selected) Typeface.DEFAULT_BOLD
            else Typeface.DEFAULT
            setTextColor(if (selected) onYellow else textDim)
            background = rounded(
                if (selected) yellow else surface2, 999,
                if (selected) null else stroke
            )
            minimumHeight = dp(48)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(dp(3), dp(4), dp(3), dp(4)) }
            contentDescription = label
            setOnClickListener { onTap() }
        }

    private fun chipRow(chips: List<Button>): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = if (arabic) View.LAYOUT_DIRECTION_RTL
            else View.LAYOUT_DIRECTION_LTR
        }
        chips.forEach { row.addView(it) }
        return HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutDirection = if (arabic) View.LAYOUT_DIRECTION_RTL
            else View.LAYOUT_DIRECTION_LTR
            addView(row)
        }
    }

    /** Signal bars drawn from a real router value only. */
    private class SignalBarsView(
        context: Context, private val bars: Int, private val color: Int
    ) : View(context) {
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat(); val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
            }
            val barW = w / 7f
            for (i in 0..3) {
                val frac = 0.30f + i * 0.23f
                paint.color = if (i < bars) color
                else Color.parseColor("#33565E")
                val left = i * barW * 1.75f
                canvas.drawRoundRect(
                    RectF(left, h * (1f - frac), left + barW, h),
                    barW * 0.35f, barW * 0.35f, paint
                )
            }
        }
    }

    private fun cardLayout(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(surface, 20, stroke)
        setPadding(dp(16), dp(14), dp(16), dp(14))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, dp(6), 0, dp(6)) }
        layoutDirection = if (arabic) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
    }

    /** Scrollable content + fixed bottom navigation (or none). */
    private fun setContent(content: LinearLayout, nav: String?) {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(bg)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            addView(content)
        }
        setContentView(scaffold(scroll, nav))
    }

    /** Fixed (non-scrolling) content + bottom navigation. */
    private fun setContentFixed(content: LinearLayout, nav: String?) {
        content.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        )
        setContentView(scaffold(content, nav))
    }

    private fun scaffold(content: View, nav: String?): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            layoutDirection = if (arabic) View.LAYOUT_DIRECTION_RTL
            else View.LAYOUT_DIRECTION_LTR
        }
        root.addView(content)
        if (nav != null) root.addView(bottomNav(nav))
        return root
    }

    private fun bottomNav(current: String): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(surface)
            setPadding(dp(6), dp(6), dp(6), dp(8))
            layoutDirection = if (arabic) View.LAYOUT_DIRECTION_RTL
            else View.LAYOUT_DIRECTION_LTR
        }
        val items = listOf(
            Triple("devices", "devices", t("الأجهزة", "Devices")),
            Triple("line", "line", t("الخط", "Line")),
            Triple("wifi", "wifi", t("الواي فاي", "Wi-Fi")),
            Triple("router", "router", t("الراوتر", "Router")),
            Triple("usage", "history", t("الاستهلاك", "Usage")),
            Triple("learn", "learn", t("وضع التعلّم", "Learn"))
        )
        for ((key, icon, label) in items) {
            val selected = key == current
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                minimumHeight = dp(64)
                isClickable = true
                isFocusable = true
                contentDescription = label
                background = if (selected) rounded(yellow, 16, null) else null
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply { setMargins(dp(2), 0, dp(2), 0) }
                setPadding(dp(2), dp(6), dp(2), dp(6))
                setOnClickListener {
                    when (key) {
                        "devices" -> showDevices(lastDevices, lastLive, lastSavedAt)
                        "line" -> showLine()
                        "wifi" -> showWifi()
                        "router" -> showRouter()
                        "usage" -> showUsage()
                        "learn" -> showLearnMode()
                    }
                }
            }
            item.addView(IconView(
                this, icon, if (selected) onYellow else turquoise
            ).apply {
                layoutParams = LinearLayout.LayoutParams(dp(26), dp(26))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
            item.addView(TextView(this).apply {
                text = label
                setTextColor(if (selected) onYellow else textDim)
                textSize = 11.5f
                gravity = Gravity.CENTER
                maxLines = 2
                if (selected) typeface = Typeface.DEFAULT_BOLD
            })
            bar.addView(item)
        }
        return bar
    }

    private fun header(
        icon: String, titleText: String, subtitleText: String, pillView: View?
    ): View {
        val row = hRow()
        row.setPadding(0, 0, 0, dp(8))
        row.addView(iconBadge(icon, turquoise, okBg, 52))
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = dp(12) }
        }
        col.addView(title(titleText))
        col.addView(bodyText(subtitleText, textDim, 13.5f))
        if (pillView != null) col.addView(pillView)
        row.addView(col)
        return row
    }

    private fun livePill(live: Boolean, at: Long): View = pill(
        if (live) "● " + t("حي من الراوتر", "Live from router")
        else "○ " + t("محفوظ", "Saved") + " " + formatTime(at),
        if (live) onTurquoise else textDim,
        if (live) turquoise else grayBg
    )

    private fun iconBadge(kind: String, color: Int, fill: Int, sizeDp: Int): View {
        val badge = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = rounded(fill, 14, null)
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        badge.addView(IconView(this, kind, color).apply {
            val s = (sizeDp * 0.58).toInt()
            layoutParams = LinearLayout.LayoutParams(dp(s), dp(s))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })
        return badge
    }

    private fun pill(text: String, fg: Int, fill: Int): TextView =
        TextView(this).apply {
            this.text = text
            setTextColor(fg)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = rounded(fill, 999, null)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(3), 0, dp(3)) }
        }

    private fun banner(text: String, icon: String, color: Int, fill: Int): View {
        val row = hRow()
        row.background = rounded(fill, 14, null)
        row.setPadding(dp(12), dp(10), dp(12), dp(10))
        row.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, dp(6), 0, dp(6)) }
        row.addView(IconView(this, icon, color).apply {
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })
        row.addView(bodyText(text, textMain, 13.5f).apply {
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = dp(10) }
        })
        return row
    }

    private fun emptyState(icon: String, titleText: String, subtitleText: String): View {
        val cardLayout = cardLayout()
        cardLayout.gravity = Gravity.CENTER_HORIZONTAL
        cardLayout.addView(iconBadge(icon, textMuted, surface2, 56))
        cardLayout.addView(TextView(this).apply {
            text = titleText
            setTextColor(textMain)
            textSize = 15.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(4))
        })
        cardLayout.addView(bodyText(subtitleText, textDim, 13f).apply {
            gravity = Gravity.CENTER
        })
        return cardLayout
    }

    private fun statCard(label: String, value: String?, valueColor: Int): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = rounded(surface2, 14, null)
            setPadding(dp(8), dp(10), dp(8), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { setMargins(dp(3), dp(6), dp(3), dp(6)) }
        }
        box.addView(TextView(this).apply {
            text = value ?: unavailable()
            setTextColor(if (value == null) textMuted else valueColor)
            textSize = if (value == null) 14f else 21f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        })
        box.addView(bodyText(label, textDim, 12f).apply {
            gravity = Gravity.CENTER
        })
        return box
    }

    private fun title(text: String) = TextView(this).apply {
        this.text = text
        setTextColor(yellow)
        textSize = 24f
        typeface = Typeface.DEFAULT_BOLD
        setPadding(0, 0, 0, dp(2))
    }

    private fun bodyText(text: String, color: Int, size: Float) = TextView(this).apply {
        this.text = text
        setTextColor(color)
        textSize = size
        setLineSpacing(0f, 1.15f)
    }

    private fun subtitle(text: String) = bodyText(text, textDim, 14f).apply {
        setPadding(0, 0, 0, dp(10))
    }

    private fun sectionTitle(text: String): View {
        val row = hRow()
        row.setPadding(0, dp(10), 0, dp(6))
        row.addView(View(this).apply {
            background = rounded(yellow, 2, null)
            layoutParams = LinearLayout.LayoutParams(dp(4), dp(20))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })
        row.addView(TextView(this).apply {
            this.text = text
            setTextColor(yellow)
            textSize = 15.5f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) }
        })
        return row
    }

    /** Label/value row; missing values are quiet «غير متاح». */
    private fun field(label: String, value: String?, mono: Boolean = false): View {
        val row = hRow()
        row.setPadding(0, dp(5), 0, dp(5))
        row.addView(bodyText(label, textDim, 13.5f).apply {
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        })
        row.addView(TextView(this).apply {
            text = value ?: unavailable()
            setTextColor(if (value == null) textMuted else textMain)
            textSize = 14.5f
            if (value == null) setTypeface(Typeface.DEFAULT, Typeface.ITALIC)
            if (mono && value != null) typeface = Typeface.MONOSPACE
            gravity = if (arabic) Gravity.LEFT else Gravity.RIGHT
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f
            ).apply { marginStart = dp(10) }
        })
        // Keep the full "label: value" readable for accessibility.
        row.contentDescription = "$label: ${value ?: unavailable()}"
        return row
    }

    private fun statusText(initial: String?) = TextView(this).apply {
        text = initial ?: ""
        setTextColor(if (initial == null) textDim else danger)
        textSize = 14f
        setPadding(0, dp(4), 0, dp(4))
    }

    private class LabeledInput(
        val layout: LinearLayout, val edit: EditText, val error: TextView,
        private val normalBg: GradientDrawable, private val errorBg: GradientDrawable
    ) {
        fun setError(message: String?) {
            error.text = message ?: ""
            error.visibility = if (message == null) View.GONE else View.VISIBLE
            edit.background = if (message == null) normalBg else errorBg
        }
    }

    private fun labeledInput(
        label: String, hint: String, value: String, type: Int
    ): LabeledInput {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = if (arabic) View.LAYOUT_DIRECTION_RTL
            else View.LAYOUT_DIRECTION_LTR
            setPadding(0, dp(4), 0, dp(0))
        }
        layout.addView(TextView(this).apply {
            text = label
            setTextColor(textMain)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(4))
        })
        val normalBg = rounded(surface2, 14, stroke)
        val errorBg = rounded(surface2, 14, danger)
        val edit = EditText(this).apply {
            this.hint = hint
            setText(value)
            inputType = type
            setTextColor(textMain)
            setHintTextColor(textMuted)
            textSize = 16f
            minimumHeight = dp(52)
            background = normalBg
            setPadding(dp(14), dp(10), dp(14), dp(10))
            textDirection = if (arabic) View.TEXT_DIRECTION_RTL else View.TEXT_DIRECTION_LTR
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            contentDescription = label
        }
        layout.addView(edit)
        val error = TextView(this).apply {
            setTextColor(danger)
            textSize = 13f
            visibility = View.GONE
            setPadding(0, dp(4), 0, 0)
        }
        layout.addView(error)
        return LabeledInput(layout, edit, error, normalBg, errorBg)
    }

    private fun baseButton(text: String, fill: Int, fg: Int, strokeColor: Int?) =
        Button(this).apply {
            this.text = text
            isAllCaps = false
            background = rounded(fill, 16, strokeColor)
            setTextColor(fg)
            textSize = 15.5f
            minimumHeight = dp(54)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(6), 0, dp(6)) }
        }

    private fun primaryButton(text: String) =
        baseButton(text, turquoise, onTurquoise, null).apply {
            typeface = Typeface.DEFAULT_BOLD
            textSize = 16f
        }

    private fun yellowButton(text: String) =
        baseButton(text, yellow, onYellow, null).apply {
            typeface = Typeface.DEFAULT_BOLD
            textSize = 16f
        }

    private fun secondaryButton(text: String) =
        baseButton(text, surface2, yellow, stroke)

    private fun ghostButton(text: String) =
        baseButton(text, surface2, turquoise, null).apply {
            minimumHeight = dp(48)
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
        }

    private fun languageButton(refresh: () -> Unit) = secondaryButton(
        if (arabic) "English" else "العربية"
    ).apply {
        setOnClickListener {
            arabic = !arabic
            getSharedPreferences("zyxel_ui", MODE_PRIVATE)
                .edit().putBoolean("arabic", arabic).apply()
            refresh()
        }
    }

    private fun showBusy(message: String) {
        val root = column()
        root.gravity = Gravity.CENTER_HORIZONTAL
        root.addView(iconBadge("router", turquoise, okBg, 64))
        root.addView(title(t("التحكم في راوتر Zyxel", "Zyxel Router Control")).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(8))
        })
        root.addView(ProgressBar(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(52), dp(52))
        })
        root.addView(bodyText(message, textDim, 15f).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(6))
        })
        root.addView(bodyText(t(
            "القراءة من الراوتر في الخلفية — الشاشة لن تتجمد.",
            "Reading from the router in the background — the screen will not freeze."
        ), textMuted, 12.5f).apply { gravity = Gravity.CENTER })
        cache.load()?.let { cached ->
            root.addView(sectionTitle(cacheLabel(cached.savedAtMillis)))
            cached.devices.forEach { root.addView(deviceCard(it, interactive = false)) }
        }
        setContent(root, null)
    }

    private fun cacheLabel(savedAt: Long): String {
        val whenText = if (savedAt > 0) formatTime(savedAt) else unavailable()
        return t(
            "آخر بيانات محفوظة من الراوتر — $whenText",
            "Last saved router data — $whenText"
        )
    }

    private fun formatTime(millis: Long): String =
        if (millis > 0)
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(millis))
        else unavailable()

    /**
     * Simple icons drawn in code (no external images): router,
     * devices, line gauge, Wi-Fi arcs, learn target, lock, check,
     * alert, history clock, ethernet nodes.
     */
    private class IconView(
        context: Context, private val kind: String, color: Int
    ) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.FILL
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            paint.strokeWidth = w * 0.085f
            fun x(f: Float) = w * f
            fun y(f: Float) = h * f
            when (kind) {
                "router" -> {
                    canvas.drawLine(x(0.30f), y(0.52f), x(0.18f), y(0.14f), paint)
                    canvas.drawLine(x(0.70f), y(0.52f), x(0.82f), y(0.14f), paint)
                    canvas.drawCircle(x(0.18f), y(0.12f), w * 0.045f, fillPaint)
                    canvas.drawCircle(x(0.82f), y(0.12f), w * 0.045f, fillPaint)
                    canvas.drawRoundRect(
                        RectF(x(0.10f), y(0.52f), x(0.90f), y(0.84f)),
                        w * 0.10f, w * 0.10f, paint
                    )
                    canvas.drawCircle(x(0.28f), y(0.68f), w * 0.05f, fillPaint)
                    canvas.drawCircle(x(0.48f), y(0.68f), w * 0.05f, fillPaint)
                    canvas.drawLine(x(0.66f), y(0.68f), x(0.80f), y(0.68f), paint)
                }
                "devices" -> {
                    canvas.drawRoundRect(
                        RectF(x(0.30f), y(0.08f), x(0.70f), y(0.92f)),
                        w * 0.10f, w * 0.10f, paint
                    )
                    canvas.drawLine(x(0.44f), y(0.82f), x(0.56f), y(0.82f), paint)
                    canvas.drawCircle(x(0.50f), y(0.40f), w * 0.07f, fillPaint)
                }
                "line" -> {
                    val path = Path().apply {
                        moveTo(x(0.08f), y(0.72f))
                        lineTo(x(0.34f), y(0.72f))
                        lineTo(x(0.46f), y(0.30f))
                        lineTo(x(0.60f), y(0.86f))
                        lineTo(x(0.70f), y(0.58f))
                        lineTo(x(0.92f), y(0.58f))
                    }
                    canvas.drawPath(path, paint)
                }
                "wifi" -> {
                    for ((r, top) in listOf(0.78f to 0.18f, 0.56f to 0.34f, 0.34f to 0.50f)) {
                        canvas.drawArc(
                            RectF(x(0.5f - r / 2), y(top), x(0.5f + r / 2), y(top + r)),
                            205f, 130f, false, paint
                        )
                    }
                    canvas.drawCircle(x(0.50f), y(0.80f), w * 0.07f, fillPaint)
                }
                "learn" -> {
                    canvas.drawCircle(x(0.50f), y(0.50f), w * 0.38f, paint)
                    canvas.drawCircle(x(0.50f), y(0.50f), w * 0.22f, paint)
                    canvas.drawCircle(x(0.50f), y(0.50f), w * 0.07f, fillPaint)
                }
                "lock" -> {
                    canvas.drawArc(
                        RectF(x(0.30f), y(0.10f), x(0.70f), y(0.58f)),
                        180f, 180f, false, paint
                    )
                    canvas.drawRoundRect(
                        RectF(x(0.20f), y(0.42f), x(0.80f), y(0.90f)),
                        w * 0.10f, w * 0.10f, paint
                    )
                    canvas.drawCircle(x(0.50f), y(0.66f), w * 0.07f, fillPaint)
                }
                "check" -> {
                    val path = Path().apply {
                        moveTo(x(0.16f), y(0.54f))
                        lineTo(x(0.42f), y(0.80f))
                        lineTo(x(0.86f), y(0.24f))
                    }
                    canvas.drawPath(path, paint)
                }
                "alert" -> {
                    val path = Path().apply {
                        moveTo(x(0.50f), y(0.12f))
                        lineTo(x(0.90f), y(0.86f))
                        lineTo(x(0.10f), y(0.86f))
                        close()
                    }
                    canvas.drawPath(path, paint)
                    canvas.drawLine(x(0.50f), y(0.42f), x(0.50f), y(0.64f), paint)
                    canvas.drawCircle(x(0.50f), y(0.76f), w * 0.045f, fillPaint)
                }
                "history" -> {
                    canvas.drawCircle(x(0.50f), y(0.52f), w * 0.38f, paint)
                    canvas.drawLine(x(0.50f), y(0.52f), x(0.50f), y(0.30f), paint)
                    canvas.drawLine(x(0.50f), y(0.52f), x(0.68f), y(0.62f), paint)
                }
                "ethernet" -> {
                    canvas.drawCircle(x(0.50f), y(0.22f), w * 0.10f, paint)
                    canvas.drawCircle(x(0.22f), y(0.78f), w * 0.10f, paint)
                    canvas.drawCircle(x(0.78f), y(0.78f), w * 0.10f, paint)
                    canvas.drawLine(x(0.50f), y(0.32f), x(0.50f), y(0.52f), paint)
                    canvas.drawLine(x(0.26f), y(0.52f), x(0.74f), y(0.52f), paint)
                    canvas.drawLine(x(0.26f), y(0.52f), x(0.24f), y(0.68f), paint)
                    canvas.drawLine(x(0.74f), y(0.52f), x(0.76f), y(0.68f), paint)
                }
                else -> canvas.drawCircle(x(0.50f), y(0.50f), w * 0.30f, paint)
            }
        }
    }
}
