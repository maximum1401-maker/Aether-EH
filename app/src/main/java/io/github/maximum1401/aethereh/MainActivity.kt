package io.github.maximum1401.aethereh

import android.app.Activity
import android.app.AlertDialog
import android.content.*
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.VpnService
import android.os.*
import android.view.Gravity
import android.view.View
import android.widget.*

class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("s", MODE_PRIVATE) }
    private var status: TextView? = null
    private var power: Button? = null
    private var log: TextView? = null
    private var inSettings = false

    private val refresh = object : Runnable {
        override fun run() {
            status?.text = AetherService.status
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

    private fun home() {
        inSettings = false
        status = text("", 18f).apply { gravity = Gravity.CENTER }
        power = Button(this).apply {
            textSize = 24f; setTextColor(Color.WHITE); setOnClickListener { connectOrStop() }
            layoutParams = LinearLayout.LayoutParams(dp(180), dp(180))
        }
        log = text("", 10f, "#94A3B8").apply { textDirection = View.TEXT_DIRECTION_LTR }
        page(text("Aether EH", 26f), power!!, status!!,
            toggle("حالت هوش مصنوعی (آلمان و هلند)", "ai", false) { restartNote() },
            button("اتصال دوباره") {
                if (AetherService.running) startService(Intent(this, AetherService::class.java).setAction("reconnect"))
            },
            button("تنظیمات") { settings() },
            button("کپی گزارش") { copyLog() }, log!!)
    }

    private fun settings() {
        inSettings = true
        status = null; power = null; log = null
        page(text("تنظیمات", 24f),
            button("روش اتصال: " + (prefs.getString("fixed", "")!!.ifEmpty { "خودکار" })) { pickMode() },
            button("برنامه‌های خارج از VPN") { pickApps() },
            toggle("خروجی غیر از ایران", "notIR", true) { restartNote() },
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
        val list = if (prefs.getBoolean("ai", false)) AetherService.AI_MODES else AetherService.MODES
        val names = listOf("خودکار") + list.map { it.first }
        AlertDialog.Builder(this).setItems(names.toTypedArray()) { _, n ->
            prefs.edit().putString("fixed", if (n == 0) "" else names[n]).apply(); restartNote(); settings()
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

    private fun copyLog() {
        val all = synchronized(AetherService.logs) { AetherService.logs.joinToString("\n") }
        val clean = all.replace(Regex("""\b(?!127\.)(\d{1,3}\.){3}\d{1,3}\b"""), "x.x.x.x")
            .replace(Regex("""[A-Za-z0-9+/=_-]{32,}"""), "***")
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("log", clean))
        Toast.makeText(this, "کپی شد", Toast.LENGTH_SHORT).show()
    }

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
        val ask = VpnService.prepare(this)
        if (ask != null) startActivityForResult(ask, 1) else start()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        if (code == 1 && result == RESULT_OK) start()
    }

    private fun start() { startForegroundService(Intent(this, AetherService::class.java)) }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { if (inSettings) home() else super.onBackPressed() }

    override fun onResume() { super.onResume(); ui.post(refresh) }
    override fun onPause() { ui.removeCallbacks(refresh); super.onPause() }
}
