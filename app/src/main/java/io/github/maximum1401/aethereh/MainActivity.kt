package io.github.maximum1401.aethereh

import android.app.Activity
import android.app.AlertDialog
import android.content.*
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.MediaStore
import android.telephony.TelephonyManager
import android.text.InputFilter
import android.text.TextUtils
import android.net.VpnService
import android.os.*
import android.view.Gravity
import android.view.View
import android.widget.*
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("s", MODE_PRIVATE) }
    private var status: TextView? = null
    private var power: Button? = null
    private var log: TextView? = null
    private var inSettings = false
    private var testFirst = false
    private var noteButton: Button? = null
    private var banner: View? = null
    private var noteText: TextView? = null
    private var bannerShownAt = 0L
    private val didban by lazy { Didban(File(filesDir, "outbox")) }

    private val refresh = object : Runnable {
        override fun run() {
            status?.text = AetherService.status
            noteButton?.text = noteTitle()
            updateBanner()
            power?.text = if (AetherService.running) "قطع" else "اتصال"
            power?.background = shape(if (AetherService.connected) "#22C55E" else if (AetherService.running) "#F59E0B" else "#3B82F6", 400f)
            log?.text = synchronized(AetherService.logs) { AetherService.logs.takeLast(30).joinToString("\n") }
            ui.postDelayed(this, 1000)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun shape(color: String, radius: Float) = GradientDrawable().apply { setColor(Color.parseColor(color)); cornerRadius = dp(radius.toInt()).toFloat() }
    private fun text(s: String, size: Float, color: String = "#E2E8F0") = TextView(this).apply { text = s; textSize = size; setTextColor(Color.parseColor(color)) }
    private fun button(s: String, action: () -> Unit) = Button(this).apply {
        text = s; isAllCaps = false; setTextColor(Color.WHITE); background = shape("#1E293B", 14f); setOnClickListener { action() }
    }
    private fun toggle(s: String, key: String, default: Boolean, changed: (Boolean) -> Unit = {}) = Switch(this).apply {
        text = s; textSize = 15f; setTextColor(Color.parseColor("#E2E8F0")); isChecked = prefs.getBoolean(key, default)
        val on = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        thumbTintList = ColorStateList(on, intArrayOf(Color.parseColor("#22C55E"), Color.parseColor("#94A3B8")))
        trackTintList = ColorStateList(on, intArrayOf(Color.parseColor("#8022C55E"), Color.parseColor("#80475569")))
        setOnCheckedChangeListener { _, v -> prefs.edit().putBoolean(key, v).apply(); changed(v) }
    }

    private fun page(vararg views: View) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; layoutDirection = View.LAYOUT_DIRECTION_RTL
            gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(20), dp(20), dp(20), dp(20))
        }
        views.forEach {
            val lp = it.layoutParams as? LinearLayout.LayoutParams ?: LinearLayout.LayoutParams(-1, -2)
            lp.topMargin = dp(12); box.addView(it, lp)
        }
        setContentView(ScrollView(this).apply { fitsSystemWindows = true; setBackgroundColor(Color.parseColor("#0F172A")); addView(box) })
    }

    private fun apply() {
        if (AetherService.running) startService(Intent(this, AetherService::class.java).setAction("apply"))
    }

    /** کارت انتخاب هدف */
    private fun goal(ai: Boolean, title: String, about: String): View {
        val on = prefs.getBoolean("ai", false) == ai
        return Button(this).apply {
            text = (if (on) "✓ " else "") + title + "\n" + about
            isAllCaps = false; textSize = 13f
            setTextColor(Color.parseColor(if (on) "#FFFFFF" else "#94A3B8"))
            background = shape(if (on) "#14532D" else "#1E293B", 18f).apply {
                setStroke(dp(2), Color.parseColor(if (on) "#22C55E" else "#334155"))
            }
            setPadding(dp(8), dp(14), dp(8), dp(14))
            setOnClickListener {
                if (!on) { prefs.edit().putBoolean("ai", ai).apply(); apply(); home() }
            }
            layoutParams = LinearLayout.LayoutParams(0, -1, 1f).apply { marginStart = dp(4); marginEnd = dp(4) }
        }
    }

    private fun home() {
        inSettings = false
        status = text("", 18f).apply { gravity = Gravity.CENTER }
        power = Button(this).apply {
            textSize = 24f; setTextColor(Color.WHITE); setOnClickListener { connectOrStop() }
            layoutParams = LinearLayout.LayoutParams(dp(180), dp(180))
        }
        log = text("", 10f, "#94A3B8").apply { textDirection = View.TEXT_DIRECTION_LTR }
        val goals = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; layoutDirection = View.LAYOUT_DIRECTION_RTL
            addView(goal(false, "🎬 وب و یوتیوب", "سریع‌تر"))
            addView(goal(true, "🌍 خارج", "هوش مصنوعی"))
        }
        val views = mutableListOf<View>(noteBanner().also { banner = it }, text("Aether EH", 26f), goals, power!!, status!!,
            button("⏭ روش بعدی (اگر کند است)") {
                if (AetherService.running) startService(Intent(this, AetherService::class.java).setAction("next"))
                else Toast.makeText(this, "اول وصل شوید", Toast.LENGTH_SHORT).show()
            },
            button("⚡ تست روش‌ها و اتصال به بهترین") { testAndConnect() },
            row(button(noteTitle()) { showNote() }.also { noteButton = it },
                button("📤 ارسال گزارش و نظر") { sendReport() }.also { send ->
                    // راه کمکی برای وقتی که اصلاً وصل نمی‌شود و ارسال ممکن نیست
                    send.setOnLongClickListener { saveLog(); true }
                }),
            button("تنظیمات") { settings() })
        if (!getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName))
            views += button("⚠️ برای قطع نشدن، محدودیت باتری را بردارید") { battery() }
        views += log!!
        page(*views.toTypedArray())
    }

    private fun battery() {
        runCatching { startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
    }

    private fun settings() {
        inSettings = true
        status = null; power = null; log = null
        val ai = prefs.getBoolean("ai", false)
        val fixed = prefs.getString("fixed", "")!!
        val shown = if (AetherService.allModes(ai).any { it.first == fixed }) fixed else "خودکار"
        page(text("تنظیمات", 24f),
            button("روش اتصال: $shown") { pickMode() },
            text("کشور خروجی و UDP (تماس صوتی) خودکار تنظیم می‌شوند.", 13f, "#94A3B8"),
            button("برنامه‌های خارج از VPN") { pickApps() },
            button("خاموش کردن بهینه‌سازی باتری (برای قطع نشدن)") { battery() },
            toggle("شمارش کاربران متصل (ناشناس)", "count", true),
            text("هر ۵ دقیقه یک کد تصادفی روزانه از داخل تونل فرستاده می‌شود. نام، شماره و IP گوشی ذخیره نمی‌شود.", 12f, "#94A3B8"),
            toggle("اعلان خودکار نسخه‌ی تازه", "autoUpdate", true) { Updater.schedule(this, it) },
            toggle("بررسی آپدیت بدون تونل هم مجاز باشد", "directUpdate", true),
            button("بررسی آپدیت") { Updater.check(this) },
            text("نسخه ${BuildConfig.VERSION_NAME}", 13f, "#94A3B8"),
            button("بازگشت") { home() })
    }

    private fun restartNote() {
        if (AetherService.running) Toast.makeText(this, "از اتصال بعدی اعمال می‌شود", Toast.LENGTH_SHORT).show()
    }

    private fun pickMode() {
        val list = AetherService.allModes(prefs.getBoolean("ai", false))
        val names = listOf("خودکار") + list.map { it.first }
        AlertDialog.Builder(this).setItems(names.toTypedArray()) { _, n ->
            prefs.edit().putString("fixed", if (n == 0) "" else names[n]).apply(); apply(); settings()
        }.show()
    }

    private fun pickApps() {
        val apps = packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.activityInfo.packageName to it.loadLabel(packageManager).toString() }
            .distinctBy { it.first }.filter { it.first != packageName }.sortedBy { it.second.lowercase() }
        val chosen = HashSet(prefs.getStringSet("bypass", emptySet())!!)
        AlertDialog.Builder(this)
            .setMultiChoiceItems(apps.map { it.second }.toTypedArray(), BooleanArray(apps.size) { apps[it].first in chosen }) { _, n, on ->
                if (on) chosen.add(apps[n].first) else chosen.remove(apps[n].first)
            }
            .setPositiveButton("ذخیره") { _, _ -> prefs.edit().putStringSet("bypass", chosen).apply(); restartNote() }
            .setNegativeButton("لغو", null).show()
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; layoutDirection = View.LAYOUT_DIRECTION_RTL
        views.forEach { addView(it, LinearLayout.LayoutParams(0, -1, 1f).apply { marginStart = dp(3); marginEnd = dp(3) }) }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun logLines() = synchronized(AetherService.logs) { AetherService.logs.toList() }

    private fun saveLog() {
        val lines = logLines()
        thread {
            val message = runCatching {
                val name = "aether-log-" + SimpleDateFormat("MMdd-HHmmss", Locale.US).format(Date()) + ".txt"
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)!!
                contentResolver.openOutputStream(uri)!!.bufferedWriter().use { out ->
                    lines.forEach { out.write(Didban.redact(it)); out.newLine() }
                }
                "در پوشه‌ی Download ذخیره شد: $name"
            }.getOrElse { "ذخیره نشد: ${it.message}" }
            runOnUiThread { toast(message) }
        }
    }

    private var lastSync = 0L

    /** با باز شدن برنامه، حتی پیش از اتصال: توضیحات تازه را می‌گیرد و پیام‌های منتظر را می‌فرستد */
    private fun syncDidban() {
        val now = System.currentTimeMillis()
        if (now - lastSync < 60_000) return
        lastSync = now
        val port = if (AetherService.connected) AetherService.port else null
        thread {
            didban.note(port)?.let { (text, updated) -> prefs.edit().putString("note", text).putLong("noteAt", updated).apply() }
            if (didban.pending() > 0) didban.flush(port)
        }
    }

    private fun noteTitle(): String {
        val fresh = prefs.getLong("noteAt", 0) > prefs.getLong("noteSeen", 0) && prefs.getString("note", "")!!.isNotBlank()
        return if (fresh) "📢 توضیحات ●" else "📢 توضیحات"
    }

    private fun showNote() {
        fun open() {
            val note = prefs.getString("note", "")!!
            prefs.edit().putLong("noteSeen", prefs.getLong("noteAt", 0)).apply()
            val message = note.ifBlank { "فعلاً توضیحی نیست" }
            AlertDialog.Builder(this).setTitle("توضیحات").setMessage(message).setPositiveButton("بستن", null).show()
        }
        toast("در حال دریافت…")
        val port = if (AetherService.connected) AetherService.port else null
        thread {
            val fetched = didban.note(port)
            runOnUiThread {
                if (fetched != null) prefs.edit().putString("note", fetched.first).putLong("noteAt", fetched.second).apply()
                if (!isFinishing && !isDestroyed) open()
            }
        }
    }

    private fun input(hint: String, max: Int) = EditText(this).apply {
        this.hint = hint; minLines = 3; gravity = Gravity.TOP or Gravity.RIGHT
        filters = arrayOf(InputFilter.LengthFilter(max))
    }

    /** پیام‌ها در صف می‌روند؛ اگر وصل است همین حالا، وگرنه بعد از اولین اتصال */
    private fun sendReport() {
        val box = input("نظر یا توضیح مشکل (اختیاری)", Didban.FEEDBACK_MAX)
        AlertDialog.Builder(this).setTitle("ارسال گزارش و نظر")
            .setMessage("نوشته‌ی شما، گزارش کامل اتصال، نسخه‌ی برنامه و اندروید، و نوع اینترنت برای سازنده فرستاده می‌شود. " +
                "نشانی‌های IP و شناسه‌ی دستگاه پوشانده می‌شوند." +
                (if (AetherService.connected) "" else "\nچون وصل نیستید، مستقیم از اینترنت خودتان فرستاده می‌شود؛ " +
                    "اپراتور محتوا را نمی‌بیند ولی ممکن است بفهمد با سرور برنامه تماس گرفته‌اید."))
            .setView(box)
            .setPositiveButton("ارسال") { _, _ ->
                val message = box.text.toString().trim()
                val header = "نسخه ${BuildConfig.VERSION_NAME} | Android ${Build.VERSION.RELEASE} | ${networkName()} | " +
                    (if (prefs.getBoolean("ai", false)) "خارج" else "وب") +
                    " | روش: ${prefs.getString("fixed", "")!!.ifEmpty { "خودکار" }}\n" + message
                val lines = logLines()
                val online = AetherService.connected
                val port = AetherService.port
                toast("در حال ارسال…")
                thread {
                    val result = runCatching {
                        if (message.isNotEmpty()) didban.queue("feedback", message, BuildConfig.VERSION_NAME)
                        Didban.reports(header, lines).forEach { didban.queue("report", it, BuildConfig.VERSION_NAME) }
                        didban.flush(if (online) port else null)
                        val code = didban.lastCode
                        when {
                            didban.pending() == 0 -> "فرستاده شد. سپاس"
                            code == 0 -> "به سرور نرسید؛ ذخیره شد و دوباره امتحان می‌شود"
                            didban.pending("feedback") == 0 && message.isNotEmpty() ->
                                "نظر رسید ولی گزارش نه (کد $code)؛ ذخیره شد"
                            else -> "سرور نپذیرفت (کد $code)؛ ذخیره شد"
                        }
                    }.getOrElse { "ذخیره نشد: ${it.message}" }
                    runOnUiThread { toast(result) }
                }
            }
            .setNegativeButton("لغو", null).show()
    }

    /** کارت «توضیحات» بالای صفحه‌ی اصلی: تا بستن یا ۴۰ ثانیه */
    private fun noteBanner() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; layoutDirection = View.LAYOUT_DIRECTION_RTL
        setPadding(dp(16), dp(10), dp(16), dp(14))
        background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0xFF4C1D95.toInt(), 0xFF155E75.toInt()))
            .apply { cornerRadius = dp(16).toFloat(); setStroke(dp(1), 0xFFA78BFA.toInt()) }
        val close = TextView(context).apply {
            text = "✕"; textSize = 18f; setTextColor(Color.WHITE); setPadding(dp(12), dp(2), dp(4), dp(6))
            setOnClickListener { dismissNote() }
        }
        val title = TextView(context).apply { text = "📢 توضیحات"; textSize = 14f; setTextColor(0xFFE9D5FF.toInt()) }
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(title, LinearLayout.LayoutParams(0, -2, 1f))
            addView(close)
        })
        val body = TextView(context).apply {
            textSize = 15f; setTextColor(Color.WHITE); gravity = Gravity.RIGHT
            maxLines = 6; ellipsize = TextUtils.TruncateAt.END
            setOnClickListener { showNote() }
        }
        noteText = body
        addView(body)
        visibility = View.GONE
    }

    private fun dismissNote() {
        prefs.edit().putLong("noteSeen", prefs.getLong("noteAt", 0)).apply()
        banner?.visibility = View.GONE
        bannerShownAt = 0
    }

    private fun updateBanner() {
        val card = banner ?: return
        if (inSettings) return      // کارتِ دیده‌نشده خوانده‌شده حساب نشود
        val note = prefs.getString("note", "")!!
        val fresh = prefs.getLong("noteAt", 0) > prefs.getLong("noteSeen", 0) && note.isNotBlank()
        if (!fresh) { card.visibility = View.GONE; bannerShownAt = 0; return }
        if (bannerShownAt == 0L) bannerShownAt = System.currentTimeMillis()
        noteText?.text = note
        card.visibility = View.VISIBLE
        if (System.currentTimeMillis() - bannerShownAt > 40_000) dismissNote()
    }

    private fun networkName(): String = runCatching {
        val cm = getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)!!
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))
            "دیتا " + getSystemService(TelephonyManager::class.java).networkOperatorName
        else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) "وای‌فای" else "شبکه‌ی دیگر"
    }.getOrDefault("نامعلوم")

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        home()
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 2)
        val auto = prefs.getBoolean("autoUpdate", true)
        Updater.schedule(this, auto)
        if (intent.getBooleanExtra("update", false)) Updater.check(this) else if (auto) Updater.check(this, true)
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); if (intent.getBooleanExtra("update", false)) Updater.check(this) }

    private fun connectOrStop() {
        if (AetherService.running) { startService(Intent(this, AetherService::class.java).setAction("stop")); return }
        testFirst = false
        askAndStart()
    }

    private fun testAndConnect() {
        val why = if (AetherService.running) "اول قطع کنید" else null
        if (why != null) { Toast.makeText(this, why, Toast.LENGTH_SHORT).show(); return }
        testFirst = true
        askAndStart()
    }

    private fun askAndStart() {
        val ask = VpnService.prepare(this)
        if (ask != null) startActivityForResult(ask, 1) else start()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        if (code == 1 && result == RESULT_OK) start()
    }

    private fun start() {
        startForegroundService(Intent(this, AetherService::class.java).setAction(if (testFirst) "test" else null))
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { if (inSettings) home() else super.onBackPressed() }

    override fun onResume() { super.onResume(); if (!inSettings) home(); ui.post(refresh); syncDidban() }
    override fun onPause() { ui.removeCallbacks(refresh); bannerShownAt = 0; super.onPause() }
}
