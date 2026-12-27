package io.github.maximum1401.aethereh

import android.app.*
import android.app.job.*
import android.content.*
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.*
import kotlin.concurrent.thread

object Updater {
    private const val API = "https://api.github.com/repos/maximum1401-maker/Aether-EH/releases/latest"

    private fun <T> fetch(ctx: Context, url: String, use: (HttpURLConnection) -> T): T {
        fun open(proxy: Proxy): T {
            val c = URL(url).openConnection(proxy) as HttpURLConnection
            c.connectTimeout = 15000; c.readTimeout = 30000
            try { check(c.responseCode == 200) { "HTTP ${c.responseCode}" }; return use(c) } finally { c.disconnect() }
        }
        if (AetherService.connected)
            return open(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", AetherService.port)))
        check(ctx.getSharedPreferences("s", Context.MODE_PRIVATE).getBoolean("directUpdate", true)) { "اول وصل شوید" }
        return open(Proxy.NO_PROXY)
    }

    /** نسخه‌ی تازه‌تر و آدرس APK، یا null */
    private fun latest(ctx: Context): Pair<Int, String>? {
        val json = JSONObject(fetch(ctx, API) { it.inputStream.bufferedReader().readText() })
        val version = json.getString("tag_name").removePrefix("v").toInt()
        val assets = json.getJSONArray("assets")
        val url = (0 until assets.length()).map { assets.getJSONObject(it).getString("browser_download_url") }
            .firstOrNull { it.endsWith(".apk") }
        return if (version > BuildConfig.VERSION_CODE && url != null) version to url else null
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
            else a.runOnUiThread {
                if (!a.isFinishing && !a.isDestroyed) AlertDialog.Builder(a).setTitle("نسخه‌ی ${found.first} آماده است")
                    .setPositiveButton("دانلود و نصب") { _, _ -> install(a, found.second) }
                    .setNegativeButton("بعداً", null).show()
            }
        } catch (e: Exception) { if (!silent) toast(a, "بررسی آپدیت نشد: ${e.message}") }
    }

    private fun install(a: Activity, url: String) = thread {
        try {
            toast(a, "در حال دانلود...")
            val f = File(a.cacheDir, "update.apk")
            fetch(a, url) { c -> f.outputStream().use { c.inputStream.copyTo(it) } }
            // امضا را خود اندروید هنگام نصب بررسی می‌کند
            val info = a.packageManager.getPackageArchiveInfo(f.path, 0)
            check(info?.packageName == a.packageName) { "فایل APK نامعتبر است" }
            val uri = FileProvider.getUriForFile(a, "${a.packageName}.files", f)
            a.runOnUiThread {
                a.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            }
        } catch (e: Exception) { toast(a, "دانلود نشد: ${e.message}") }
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
