package io.github.maximum1401.aethereh

import android.app.Activity
import android.app.AlertDialog
import android.content.*
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.provider.MediaStore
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
    private var scroller: ScrollView? = null
    private var inSettings = false
    private var testFirst = false
    private var noteButton: Button? = null
    private var noteDialog: AlertDialog? = null
    private var updateBox: Button? = null
    private var stateWord: TextView? = null
    private var methods: LinearLayout? = null
    private var methodsShown = ""
    private var lastUpdateTry = 0L
    private val didban by lazy { Didban(File(filesDir, "outbox")) }

    private val refresh = object : Runnable {
        override fun run() {
            showState()
            showMethods()
            noteButton?.text = noteTitle()
            noteDialog?.takeIf { it.isShowing }?.setMessage(noteMessage())
            updateNotice()
            power?.text = if (!AetherService.running) "اتصال" else if (AetherService.connected) "قطع کردن" else "لغو"
            power?.background = shape(if (AetherService.connected) "#22C55E" else if (AetherService.running) "#F59E0B" else "#3B82F6", 400f)
            ui.postDelayed(this, 1000)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun shape(color: String, radius: Float) = GradientDrawable().apply { setColor(Color.parseColor(color)); cornerRadius = dp(radius.toInt()).toFloat() }
    private fun text(s: String, size: Float, color: String = "#1E293B") = TextView(this).apply { text = s; textSize = size; setTextColor(Color.parseColor(color)) }
    private fun button(s: String, action: () -> Unit) = Button(this).apply {
        text = s; isAllCaps = false; setTextColor(Color.parseColor("#1E3A8A")); setOnClickListener { action() }
        background = shape("#FFFFFF", 14f).apply { setStroke(dp(1), Color.parseColor("#93C5FD")) }
    }
    private fun toggle(s: String, key: String, default: Boolean, changed: (Boolean) -> Unit = {}) = Switch(this).apply {
        text = s; textSize = 15f; setTextColor(Color.parseColor("#1E293B")); isChecked = prefs.getBoolean(key, default)
        val on = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        thumbTintList = ColorStateList(on, intArrayOf(Color.parseColor("#22C55E"), Color.parseColor("#94A3B8")))
        trackTintList = ColorStateList(on, intArrayOf(Color.parseColor("#8022C55E"), Color.parseColor("#80CBD5E1")))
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
        val scroll = ScrollView(this).apply { fitsSystemWindows = true; setBackgroundColor(Color.parseColor("#EFF6FF")); addView(box) }
        scroller = scroll
        setContentView(scroll)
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
            setTextColor(Color.parseColor(if (on) "#14532D" else "#475569"))
            background = shape(if (on) "#DCFCE7" else "#FFFFFF", 18f).apply {
                setStroke(dp(2), Color.parseColor(if (on) "#22C55E" else "#CBD5E1"))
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
        status = text("", 14f, "#475569").apply { gravity = Gravity.CENTER }
        stateWord = text("", 26f).apply {
            gravity = Gravity.CENTER; typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding(0, dp(8), 0, dp(8))
        }
        methods = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; layoutDirection = View.LAYOUT_DIRECTION_RTL
            background = shape("#FFFFFF", 16f); setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        methodsShown = ""
        power = Button(this).apply {
            textSize = 24f; setTextColor(Color.WHITE); setOnClickListener { connectOrStop() }
        }
        // کوچک و کنار دکمه‌ی اتصال
        val next = Button(this).apply {
            text = "⏭\nروش بعدی"; textSize = 10f; isAllCaps = false; setTextColor(Color.WHITE)
            background = shape("#64748B", 400f); setPadding(0, 0, 0, 0)
            setOnClickListener {
                if (AetherService.running) startService(Intent(this@MainActivity, AetherService::class.java).setAction("next"))
                else Toast.makeText(this@MainActivity, "اول وصل شوید", Toast.LENGTH_SHORT).show()
            }
        }
        val powerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            addView(View(context), LinearLayout.LayoutParams(dp(76), 1))     // تا دکمه‌ی اتصال وسط بماند
            addView(power, LinearLayout.LayoutParams(dp(170), dp(170)))
            addView(next, LinearLayout.LayoutParams(dp(64), dp(64)).apply { marginStart = dp(12) })
        }
        // زیر دکمه‌ی اتصال، زرد
        val test = Button(this).apply {
            text = "⚡ تست و اتصال به بهترین"
            textSize = 16f; isAllCaps = false; setTextColor(Color.parseColor("#422006"))
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            background = shape("#FACC15", 28f)
            setOnClickListener { testAndConnect() }
            layoutParams = LinearLayout.LayoutParams(-2, dp(54))
            setPadding(dp(28), 0, dp(28), 0)
        }
        val update = button("") { openUpdate() }.apply {
            background = shape("#2563EB", 16f); setTextColor(Color.WHITE); visibility = View.GONE
        }
        updateBox = update
        val goals = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; layoutDirection = View.LAYOUT_DIRECTION_RTL
            addView(goal(false, "🎬 یوتیوب و شبکه‌ها", "تلگرام، اینستاگرام، وب"))
            addView(goal(true, "🤖 هوش مصنوعی", "Gemini و دیگر سایت‌ها"))
        }
        val views = mutableListOf<View>(update, text("Aether EH", 26f, "#1D4ED8"), goals, stateWord!!, powerRow, test, status!!,
            row(button(noteTitle()) { showNote() }.also { noteButton = it },
                button("📤 ارسال گزارش و نظر") { sendReport() }.also { send ->
                    // راه کمکی برای وقتی که اصلاً وصل نمی‌شود و ارسال ممکن نیست
                    send.setOnLongClickListener { saveLog(); true }
                }),
            button("تنظیمات") { settings() })
        if (!getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName))
            views += button("⚠️ برای قطع نشدن، محدودیت باتری را بردارید") { battery() }
        views += methods!!       // فهرست روش‌ها زیر همه‌ی دکمه‌ها
        page(*views.toTypedArray())
    }

    /** کلمه‌ی بزرگِ وضعیت و زیر آن جزئیات */
    private fun showState() {
        val detail = AetherService.status
        val testing = AetherService.running && AetherService.testing
        val (word, ink, paper) = when {
            AetherService.connected -> Triple("✔ متصل", "#166534", "#DCFCE7")
            testing -> Triple("⏳ در حال تست…", "#92400E", "#FEF3C7")
            AetherService.running -> Triple("⏳ در حال اتصال…", "#92400E", "#FEF3C7")
            else -> Triple("✖ قطع", "#991B1B", "#FEE2E2")
        }
        stateWord?.apply { text = word; setTextColor(Color.parseColor(ink)); background = shape(paper, 20f) }
        val rest = detail.removePrefix("متصل: ").removePrefix("در حال اتصال: ")
        status?.text = if (rest == "قطع" || rest == "در حال اتصال") "" else rest
    }

    /** همه‌ی روش‌ها در سه گروه، با نتیجه‌شان روی همین اینترنت؛ لمس = انتخاب دستی */
    private fun showMethods() {
        val box = methods ?: return
        val ai = prefs.getBoolean("ai", false)
        val line = Phone.netKey(this) ?: ""
        val net = AetherService.netFor(line, ai)
        val fixed = prefs.getString(AetherService.fixedKey(net), "")!!
            .takeIf { name -> AetherService.allModes(ai).any { it.first == name } } ?: ""
        val testing = AetherService.running && AetherService.testing
        val testingName = if (testing) AetherService.current else ""
        fun markOf(name: String, group: Boolean) = prefs.getString(AetherService.markKey(name, AetherService.netFor(line, group)), "")!!
        val spareNames = AetherService.FALLBACKS.map { it.first }
        // ترتیب هر گروه همان ترتیب امتحان «خودکار» است و با انتخاب دستی جابه‌جا نمی‌شود
        val plan = AetherService.plan.takeIf { AetherService.running && !testing && it.first == net }?.second
            ?: AetherService.tryOrder(prefs, net, ai)
        fun sorted(group: Boolean) = (if (group == ai) plan else AetherService.tryOrder(prefs, AetherService.netFor(line, group), group))
            .filter { it !in spareNames }
        fun shaky(name: String, group: Boolean) = AetherService.penaltyOf(prefs, name, AetherService.netFor(line, group)) > 0
        // جای گروه‌ها همیشه ثابت است
        val groups = listOf(false, true).map { it to sorted(it) }
        val spare = plan.filter { it in spareNames }
        val title = "روش‌ها روی «" + Phone.internet(this) + "»"
        val now = "$title|$net|$fixed|$testing|$testingName|" +
            groups.joinToString { g -> g.second.joinToString { "$it=${markOf(it, g.first)}${shaky(it, g.first)}" } } +
            spare.joinToString { "$it=${markOf(it, ai)}" } + plan.joinToString()
        if (now == methodsShown) return      // هر ثانیه از نو ساخته نشود
        methodsShown = now
        box.removeAllViews()
        box.addView(text("$title  ▾\n(اگر نام اینترنت درست نیست، اینجا بزنید)", 14f, "#1D4ED8").apply {
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setOnClickListener { chooseInternet { methodsShown = ""; showMethods() } }
        })
        box.addView(text("شماره = ترتیب امتحان «خودکار» در همان گروه", 12f, "#64748B"))
        fun header(label: String) = box.addView(text(label, 13f, "#475569").apply {
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            background = shape("#F1F5F9", 8f); setPadding(dp(8), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }
        })
        fun line(icon: String, color: String, label: String, chosen: Boolean, pick: String, group: Boolean) {
            val s = android.text.SpannableString("$icon  $label" + if (chosen) "   ◀ انتخاب شما" else "")
            s.setSpan(android.text.style.ForegroundColorSpan(Color.parseColor(color)), 0, icon.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            box.addView(TextView(this).apply {
                text = s; textSize = 15f; setTextColor(Color.parseColor("#1E293B"))
                setPadding(dp(6), dp(9), dp(6), dp(9))
                if (chosen) background = shape("#DBEAFE", 10f)
                setOnClickListener { choose(pick, group, testing) }
            })
        }
        fun method(name: String, group: Boolean) {
            val turn = (if (name in spare) spare else groups.first { it.first == group }.second).indexOf(name) + 1
            val number = if (turn > 0) turn.toString().map { '۰' + (it - '0') }.joinToString("") + ". " else ""
            val shown = "$number\u2068$name\u2069" + if (shaky(name, group)) " (ناپایدار)" else ""
            val mark = markOf(name, group)
            val kb = mark.substringAfter('|', "-1").toLongOrNull() ?: -1L
            val chosen = group == ai && name == fixed
            when {
                name == testingName -> line("⏳", "#F59E0B", "$shown — در حال تست", chosen, name, group)
                mark.startsWith("ok") -> line("✔", "#16A34A", shown + if (kb >= 0) " — \u2068$kb KB/s\u2069" else "", chosen, name, group)
                mark == "no" -> line("✖", "#DC2626", "$shown — وصل نشد", chosen, name, group)
                mark == "refused" -> line("✖", "#DC2626", "$shown — هوش مصنوعی را باز نکرد", chosen, name, group)
                else -> line("○", "#94A3B8", "$shown — تست نشده", chosen, name, group)
            }
        }
        line("✦", "#2563EB", "خودکار (پیشنهادی)", fixed.isEmpty(), "", ai)
        groups.forEach { (group, names) ->
            header(if (group) "🤖 هوش مصنوعی" else "🎬 یوتیوب و شبکه‌ها (سریع)")
            names.forEach { method(it, group) }
        }
        header("🛟 زاپاس (کندتر؛ وقتی بقیه وصل نشدند)")
        spare.forEach { method(it, ai) }
    }

    /** لمس یک روش: اگر از گروه دیگر است، دکمه‌ی هدف هم همراهش عوض می‌شود */
    private fun choose(pick: String, group: Boolean, testing: Boolean) {
        if (testing) { toast("تا پایان تست صبر کنید"); return }
        val switched = group != prefs.getBoolean("ai", false)
        val key = AetherService.fixedKey(AetherService.netFor(Phone.netKey(this) ?: "", group))
        prefs.edit().putBoolean("ai", group).putString(key, pick).apply()
        apply()
        if (switched) {
            val at = scroller?.scrollY ?: 0
            home(); showMethods()
            scroller?.post { scroller?.scrollTo(0, at) }
        } else showMethods()
        toast(if (pick.isEmpty()) "انتخاب خودکار" else "روی این اینترنت فقط با $pick وصل می‌شود")
    }

    private fun battery() {
        runCatching { startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
    }

    private fun settings() {
        inSettings = true
        status = null; power = null; updateBox = null; stateWord = null; methods = null
        page(text("تنظیمات", 24f),
            text("کشور خروجی و UDP (تماس صوتی) خودکار تنظیم می‌شوند.", 13f, "#64748B"),
            button("برنامه‌های خارج از VPN") { pickApps() },
            button("خاموش کردن بهینه‌سازی باتری (برای قطع نشدن)") { battery() },
            toggle("اعلان خودکار نسخه‌ی تازه", "autoUpdate", true) { Updater.schedule(this, it) },
            toggle("بررسی آپدیت بدون تونل هم مجاز باشد", "directUpdate", true),
            button("بررسی آپدیت") { Updater.check(this) },
            text("نسخه ${BuildConfig.VERSION_NAME}", 13f, "#64748B"),
            button("بازگشت") { home() })
    }

    private fun restartNote() {
        if (AetherService.running) Toast.makeText(this, "از اتصال بعدی اعمال می‌شود", Toast.LENGTH_SHORT).show()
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
    private fun syncDidban(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastSync < 60_000) return
        lastSync = now
        val port = if (AetherService.connected) AetherService.port else null
        thread {
            val got = didban.note(port)
            if (got != null) prefs.edit().putString("note", got.first).putLong("noteAt", got.second).apply()
            else AetherService.log("توضیحات گرفته نشد" + if (port == null) " (مستقیم: ${didban.trail})" else "")
            if (didban.pending() > 0) didban.flush(port)
            Phone.learn(this, didban)
        }
    }

    private var wasConnected = false

    /** کادر «آپدیت»؛ اگر پیش از اتصال بررسی نشد، بعد از وصل شدن دوباره */
    private fun updateNotice() {
        val connected = AetherService.connected
        if (connected && !wasConnected) {
            syncDidban(true)
            if (prefs.getBoolean("autoUpdate", true)) checkUpdate()
        }
        wasConnected = connected
        val box = updateBox ?: return
        val version = prefs.getInt("updateVersion", 0)
        // صفحه‌ی بزرگ آپدیت خودکار، یک بار در هر بار باز شدن برنامه
        if (version > BuildConfig.VERSION_CODE && version != Updater.shown && !AetherService.testing &&
            prefs.getBoolean("autoUpdate", true))
            Updater.prompt(this, version, prefs.getString("updateUrl", "")!!)
        box.visibility = if (version > BuildConfig.VERSION_CODE) View.VISIBLE else View.GONE
        box.text = "⬆️ نسخه‌ی $version آماده است — برای دانلود و نصب بزنید"
    }

    private fun checkUpdate() {
        val now = System.currentTimeMillis()
        if (now - lastUpdateTry < 20_000) return
        lastUpdateTry = now
        Updater.refresh(applicationContext)
    }

    private fun openUpdate() {
        Updater.prompt(this, prefs.getInt("updateVersion", 0), prefs.getString("updateUrl", "")!!)
    }

    private fun noteTitle(): String {
        val fresh = prefs.getLong("noteAt", 0) > prefs.getLong("noteSeen", 0) && prefs.getString("note", "")!!.isNotBlank()
        return if (fresh) "📢 توضیحات ●" else "📢 توضیحات"
    }

    private var noteFetching = false

    private fun noteMessage(): String {
        val note = prefs.getString("note", "")!!
        return when {
            note.isNotBlank() -> note
            noteFetching -> "در حال دریافت توضیحات…"
            prefs.contains("note") -> "فعلاً توضیحی نیست"
            else -> "هنوز دریافت نشده؛ بعد از اتصال دوباره امتحان می‌شود."
        }
    }

    /** اول پنجره با متن ذخیره‌شده باز می‌شود، بعد متن تازه جای آن را می‌گیرد */
    private fun showNote() {
        noteFetching = true
        noteDialog?.dismiss()
        noteDialog = AlertDialog.Builder(this).setTitle("📢 توضیحات").setMessage(noteMessage())
            .setPositiveButton("بستن") { _, _ -> prefs.edit().putLong("noteSeen", prefs.getLong("noteAt", 0)).apply() }
            .show()
        val port = if (AetherService.connected) AetherService.port else null
        thread {
            val fetched = didban.note(port)
            if (fetched != null) prefs.edit().putString("note", fetched.first).putLong("noteAt", fetched.second).apply()
            else AetherService.log("توضیحات گرفته نشد" + if (port == null) " (مستقیم: ${didban.trail})" else "")
            runOnUiThread {
                noteFetching = false
                noteDialog?.takeIf { it.isShowing }?.setMessage(noteMessage())
            }
        }
    }

    private fun input(hint: String, max: Int) = EditText(this).apply {
        this.hint = hint; minLines = 3; gravity = Gravity.TOP or Gravity.RIGHT
        filters = arrayOf(InputFilter.LengthFilter(max))
    }

    private fun chooseInternet(done: () -> Unit) {
        val choices = listOf("تشخیص خودکار") + Phone.COMPANIES
        AlertDialog.Builder(this).setTitle("اینترنت شما کدام است؟").setItems(choices.toTypedArray()) { _, n ->
            Phone.choose(this, if (n == 0) null else choices[n])
            done()
        }.show()
    }

    /** پیام‌ها در صف می‌روند؛ اگر وصل است همین حالا، وگرنه بعد از اولین اتصال */
    private fun sendReport() {
        val box = input("نظر یا توضیح مشکل (اختیاری)", Didban.FEEDBACK_MAX - 120)
        val isp = button("") {}
        fun showInternet() { isp.text = "📶 اینترنت شما: " + Phone.internet(this) + "\n(برای تغییر اینجا بزنید ▾)" }
        showInternet()
        isp.setOnClickListener { chooseInternet { showInternet() } }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(isp); addView(box)
        }
        AlertDialog.Builder(this).setTitle("ارسال گزارش و نظر")
            .setMessage("نوشته‌ی شما، گزارش کامل اتصال، مدل گوشی، نسخه‌ی برنامه و اندروید، و نوع اینترنت برای سازنده فرستاده می‌شود. " +
                "نشانی‌های IP و شناسه‌ی دستگاه پوشانده می‌شوند." +
                (if (AetherService.connected) "" else "\nچون وصل نیستید، مستقیم از اینترنت خودتان فرستاده می‌شود؛ " +
                    "اپراتور محتوا را نمی‌بیند ولی ممکن است بفهمد با سرور برنامه تماس گرفته‌اید."))
            .setView(form)
            .setPositiveButton("ارسال") { _, _ ->
                val message = box.text.toString().trim()
                val phone = Phone.name()
                val internet = Phone.internet(this)
                val header = "نسخه ${BuildConfig.VERSION_NAME} | Android ${Build.VERSION.RELEASE} | گوشی: $phone | " +
                    "اینترنت: $internet | " + (if (prefs.getBoolean("ai", false)) "هوش مصنوعی" else "عمومی") +
                    " | روش: ${prefs.getString(AetherService.fixedKey(AetherService.netFor(Phone.netKey(this) ?: "",
                        prefs.getBoolean("ai", false))), "")!!.ifEmpty { "خودکار" }}\n" +
                    message + "\n" + (prefs.getString("lastTest@" + AetherService.netFor(Phone.netKey(this) ?: "",
                        prefs.getBoolean("ai", false)), null) ?: prefs.getString("lastTest", ""))
                val lines = logLines()
                val online = AetherService.connected
                val port = AetherService.port
                toast("در حال ارسال…")
                thread {
                    val result = runCatching {
                        if (message.isNotEmpty()) didban.queue("feedback", "$message\n— $phone، $internet", BuildConfig.VERSION_NAME)
                        Didban.reports(header, lines).forEach { didban.queue("report", it, BuildConfig.VERSION_NAME) }
                        didban.flush(if (online) port else null)
                        val code = didban.lastCode
                        when {
                            didban.pending() == 0 -> "فرستاده شد. سپاس"
                            code == 0 -> "به سرور نرسید؛ ذخیره شد و دوباره امتحان می‌شود"
                            didban.pending("feedback") == 0 && message.isNotEmpty() ->
                                "نظر رسید ولی گزارش نه (کد $code)؛ ذخیره شد"
                            else -> "سرور نپذیرفت (کد $code)؛ ذخیره شد"
                        }.also { if (didban.pending() > 0) AetherService.log("ارسال ناموفق: کد $code ${didban.trail}") }
                    }.getOrElse { "ذخیره نشد: ${it.message}" }
                    runOnUiThread { toast(result) }
                }
            }
            .setNegativeButton("لغو", null).show()
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        home()
        if (b == null) { Updater.shown = 0; showNote() }
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 2)
        val auto = prefs.getBoolean("autoUpdate", true)
        Updater.schedule(this, auto)
        if (intent.getBooleanExtra("update", false)) Updater.check(this) else if (auto) checkUpdate()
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
    override fun onPause() { ui.removeCallbacks(refresh); super.onPause() }
    override fun onDestroy() { noteDialog?.dismiss(); Updater.close(this); super.onDestroy() }
}
