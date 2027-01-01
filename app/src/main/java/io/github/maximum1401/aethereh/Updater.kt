package io.github.maximum1401.aethereh

import android.app.*
import android.app.job.*
import android.content.*
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.*
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

object Updater {
    private const val API = "https://api.github.com/repos/maximum1401-maker/Aether-EH/releases/latest"

    private const val SITE = "https://github.com/maximum1401-maker/Aether-EH/releases"

    private fun <T> fetch(ctx: Context, url: String, use: (HttpURLConnection) -> T): T {
        fun open(proxy: Proxy): T {
            val c = URL(url).openConnection(proxy) as HttpURLConnection
            c.connectTimeout = 10000; c.readTimeout = 30000
            try { check(c.responseCode == 200) { "HTTP ${c.responseCode}" }; return use(c) } finally { c.disconnect() }
        }
        if (AetherService.connected)
            return open(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", AetherService.port)))
        check(ctx.getSharedPreferences("s", Context.MODE_PRIVATE).getBoolean("directUpdate", true)) { "اول وصل شوید" }
        // پیش از اتصال: اول با سلام تکه‌تکه، بعد ساده
        return runCatching { Fragmenter().use { open(it.proxy) } }.getOrElse { open(Proxy.NO_PROXY) }
    }

    private fun apk(assets: List<String>) = assets.firstOrNull { it.endsWith(".apk") }

    /** نسخه‌ی تازه‌تر و آدرس APK، یا null */
    private fun latest(ctx: Context): Pair<Int, String>? {
        val (version, url) = runCatching {
            val json = JSONObject(fetch(ctx, API) { it.inputStream.bufferedReader().readText() })
            val assets = json.getJSONArray("assets")
            json.getString("tag_name").removePrefix("v").toInt() to
                apk((0 until assets.length()).map { assets.getJSONObject(it).getString("browser_download_url") })
        }.getOrElse { first ->
            // سقف درخواست API برای اینترنت‌های اشتراکی زود پر می‌شود؛ از خود صفحه خوانده شود
            runCatching {
                val tag = fetch(ctx, "$SITE/latest") { it.inputStream.close(); it.url.path.substringAfterLast('/') }
                val page = fetch(ctx, "$SITE/expanded_assets/$tag") { it.inputStream.bufferedReader().readText() }
                tag.removePrefix("v").toInt() to apk(Regex("""href="(/[^"]+\.apk)"""").findAll(page)
                    .map { "https://github.com" + it.groupValues[1] }.toList())
            }.getOrElse { throw first }
        }
        val result = if (version > BuildConfig.VERSION_CODE && url != null) version to url else null
        ctx.getSharedPreferences("s", Context.MODE_PRIVATE).edit()
            .putInt("updateVersion", result?.first ?: 0).putString("updateUrl", result?.second ?: "").apply()
        return result
    }

    /** بررسی بی‌صدا؛ کادر صفحه‌ی اصلی از نتیجه‌اش خبر می‌دهد */
    fun refresh(ctx: Context) = thread {
        runCatching { latest(ctx) }.onFailure { AetherService.log("بررسی آپدیت نشد: ${it.javaClass.simpleName} ${it.message}") }
    }

    fun notifyIfNew(ctx: Context) {
        val (version, _) = runCatching { latest(ctx) }.getOrNull() ?: return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("update", "آپدیت", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(ctx, 2, Intent(ctx, MainActivity::class.java).putExtra("update", true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        nm.notify(2, Notification.Builder(ctx, "update").setContentTitle("نسخه‌ی $version آماده است")
            .setContentText("برای دانلود و نصب بزنید").setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentIntent(open).setAutoCancel(true).setOnlyAlertOnce(true).build())
    }

    fun schedule(ctx: Context, on: Boolean) {
        val js = ctx.getSystemService(JobScheduler::class.java)
        if (!on) js.cancel(7)
        else if (js.getPendingJob(7) == null) js.schedule(JobInfo.Builder(7, ComponentName(ctx, UpdateJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPeriodic(12 * 3600_000L).build())
    }

    fun check(a: Activity, silent: Boolean = false) = thread {
        try {
            val found = latest(a)
            if (found == null) { if (!silent) toast(a, "همین نسخه تازه‌ترین است") }
            else a.runOnUiThread { prompt(a, found.first, found.second) }
        } catch (e: Exception) { if (!silent) toast(a, "بررسی آپدیت نشد: ${e.message}") }
    }

    /** نسخه‌ای که صفحه‌اش در این اجرا نشان داده شده */
    @Volatile var shown = 0
    private var dialog: Dialog? = null

    fun close(a: Activity) {
        dialog?.takeIf { it.ownerActivity === a }?.let { it.dismiss(); dialog = null }
    }

    /** صفحه‌ی بزرگ آپدیت با نوار پیشرفت دانلود */
    fun prompt(a: Activity, version: Int, url: String) {
        if (url.isEmpty() || a.isFinishing || a.isDestroyed || dialog?.isShowing == true && dialog?.ownerActivity === a) return
        shown = version
        fun dp(v: Int) = (v * a.resources.displayMetrics.density).toInt()
        fun label(s: String, size: Float, color: String) = TextView(a).apply {
            text = s; textSize = size; gravity = Gravity.CENTER; setTextColor(Color.parseColor(color))
        }
        fun button(s: String, fill: String, ink: String) = Button(a).apply {
            text = s; isAllCaps = false; textSize = 18f; setTextColor(Color.parseColor(ink))
            background = GradientDrawable().apply { setColor(Color.parseColor(fill)); cornerRadius = dp(28).toFloat() }
        }
        val info = label("برای دریافت بهبودهای تازه، دانلود و نصب کنید.\nتنظیمات و حافظه‌ی برنامه می‌ماند.", 16f, "#475569")
        val bar = ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; visibility = View.GONE; scaleY = 3f
        }
        val amount = label("", 22f, "#1D4ED8").apply { visibility = View.GONE }
        val go = button("⬇️ دانلود و نصب", "#2563EB", "#FFFFFF")
        val later = button("بعداً", "#E2E8F0", "#1E293B")
        val page = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL; layoutDirection = View.LAYOUT_DIRECTION_RTL; gravity = Gravity.CENTER
            fitsSystemWindows = true; setBackgroundColor(Color.parseColor("#EFF6FF"))
            setPadding(dp(32), dp(32), dp(32), dp(32))
        }
        listOf(label("⬆️", 64f, "#1D4ED8"), label("نسخه‌ی $version آماده است", 26f, "#1D4ED8"), info, bar, amount, go, later)
            .forEach {
                page.addView(it, LinearLayout.LayoutParams(-1, if (it is Button) dp(60) else -2).apply { topMargin = dp(18) })
            }
        val d = Dialog(a, android.R.style.Theme_Material_Light_NoActionBar)
        d.setOwnerActivity(a)
        d.setContentView(page)
        var cancelled = AtomicBoolean(false)
        var file: File? = null
        d.setOnDismissListener { cancelled.set(true) }
        later.setOnClickListener { d.dismiss() }
        go.setOnClickListener {
            file?.let { ready -> open(a, ready); return@setOnClickListener }
            val stop = AtomicBoolean(false)
            cancelled = stop
            d.setCancelable(false)      // دکمه‌ی برگشت دانلود را ناخواسته قطع نکند
            go.visibility = View.GONE; later.text = "لغو"
            bar.visibility = View.VISIBLE; amount.visibility = View.VISIBLE
            bar.isIndeterminate = true; amount.text = "در حال اتصال…"
            download(a, url, stop, { done, total ->
                a.runOnUiThread {
                    bar.isIndeterminate = total <= 0
                    if (total > 0) bar.progress = (done * 100 / total).toInt()
                    val mb = { n: Long -> String.format(Locale.US, "%.1f", n / 1048576.0) }
                    amount.text = if (total > 0) "${done * 100 / total}%   (\u2068${mb(done)} / ${mb(total)} MB\u2069)"
                        else "\u2068${mb(done)} MB\u2069"
                }
            }) { ready, error ->
                a.runOnUiThread {
                    if (!d.isShowing) return@runOnUiThread
                    d.setCancelable(true)
                    go.visibility = View.VISIBLE; later.text = "بعداً"
                    if (ready != null) {
                        file = ready; bar.progress = 100; bar.isIndeterminate = false
                        amount.text = "دانلود کامل شد ✔"
                        info.text = "اگر گوشی اجازه‌ی «نصب از این منبع» خواست، روشن کنید و برگردید و دوباره «نصب» را بزنید."
                        go.text = "📦 نصب"
                        open(a, ready)
                    } else {
                        bar.visibility = View.GONE
                        amount.text = "دانلود نشد: $error"
                        go.text = "تلاش دوباره"
                    }
                }
            }
        }
        dialog = d
        d.show()
    }

    private fun download(a: Activity, url: String, stop: AtomicBoolean, progress: (Long, Long) -> Unit,
                         finished: (File?, String?) -> Unit) = thread {
        try {
            val f = File(a.cacheDir, "update.apk")
            fetch(a, url) { c ->
                val total = c.contentLengthLong
                var done = 0L
                var told = 0L
                f.outputStream().use { out ->
                    val input = c.inputStream
                    val buffer = ByteArray(65536)
                    while (true) {
                        val n = input.read(buffer)
                        check(!stop.get()) { "لغو شد" }
                        if (n < 0) break
                        out.write(buffer, 0, n); done += n
                        if (System.currentTimeMillis() - told > 200) { told = System.currentTimeMillis(); progress(done, total) }
                    }
                }
                check(total <= 0 || done == total) { "دانلود ناقص ماند" }
                progress(done, total)
            }
            // امضا را خود اندروید هنگام نصب بررسی می‌کند
            val info = a.packageManager.getPackageArchiveInfo(f.path, 0)
            check(info?.packageName == a.packageName) { "فایل APK نامعتبر است" }
            if (!stop.get()) finished(f, null)
        } catch (e: Exception) { if (!stop.get()) finished(null, e.message) }
    }

    private fun open(a: Activity, f: File) {
        try {
            val uri = FileProvider.getUriForFile(a, "${a.packageName}.files", f)
            a.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: Exception) { toast(a, "نصب باز نشد: ${e.message}") }
    }

    private fun toast(a: Activity, s: String) = a.runOnUiThread { Toast.makeText(a, s, Toast.LENGTH_LONG).show() }
}

class UpdateJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        thread { Updater.notifyIfNew(applicationContext); jobFinished(params, false) }
        return true
    }
    override fun onStopJob(params: JobParameters) = false
}
