package io.github.maximum1401.aethereh

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.*
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import hev.htproxy.TProxyService
import java.io.File
import java.net.*
import java.net.Proxy
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.thread

class AetherService : VpnService() {
    companion object {
        @Volatile var status = "قطع"
        @Volatile var running = false
        @Volatile var connected = false
        @Volatile var port = 1819
        @Volatile private var session = 0
        @Volatile private var kick = false
        private var worker: Thread? = null
        val logs = ArrayDeque<String>()
        fun log(s: String) = synchronized(logs) {
            logs.addLast(SimpleDateFormat("HH:mm:ss ", Locale.US).format(Date()) + s)
            while (logs.size > 300) logs.removeFirst()
        }
        val MODES = listOf(
            "MASQUE HTTP/3" to "--masque", "MASQUE HTTP/2" to "--masque --http2 --fragment",
            "WireGuard" to "--wg", "Gool" to "--gool")
        val AI_MODES = listOf(
            "Psiphon آلمان" to "--masque --http2 --fragment --psiphon --psiphon-region DE",
            "آلمان تک‌لایه" to "--masque --handshake-via DE", "هلند تک‌لایه" to "--masque --handshake-via NL",
            "Gool" to "--gool")
    }

    private var core: Process? = null
    private var tun: ParcelFileDescriptor? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "reconnect" -> { if (running) kick = true else stopSelf(); return START_NOT_STICKY }
            "stop" -> { shutdown(); return START_NOT_STICKY }
        }
        if (running) return START_STICKY
        // intent خالی یعنی سیستم سرویس را دوباره راه انداخته است
        val prefs = getSharedPreferences("s", MODE_PRIVATE)
        running = true
        foreground("در حال اتصال")
        val list = if (prefs.getBoolean("ai", false)) AI_MODES else MODES
        val fixed = list.filter { it.first == prefs.getString("fixed", "") }
        val id = ++session
        val previous = worker
        watchNetwork()
        worker = thread { runCatching { previous?.join() }; loop(id, fixed.ifEmpty { list }) }
        return START_STICKY
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, AetherService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "vpn").setContentTitle("Aether EH").setContentText(text)
            .setSmallIcon(android.R.drawable.ic_lock_lock).setContentIntent(open).setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "قطع اتصال", stop).build()).build()
    }

    private fun foreground(text: String) {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("vpn", "VPN", NotificationManager.IMPORTANCE_LOW))
        if (Build.VERSION.SDK_INT >= 34)
            startForeground(1, notification(text), ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
        else startForeground(1, notification(text))
    }

    private fun show(id: Int, text: String) {
        if (id != session) return
        status = text
        getSystemService(NotificationManager::class.java).notify(1, notification(text))
    }

    private fun watchNetwork() {
        if (netCallback != null) return
        var last: Network? = null
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (last != null && last != network) { log("شبکه عوض شد"); kick = true }
                last = network
            }
        }
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(cb)
        netCallback = cb
    }

    private fun unwatchNetwork() {
        netCallback?.let { runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } }
        netCallback = null
    }

    private fun loop(id: Int, modes: List<Pair<String, String>>) {
        val prefs = getSharedPreferences("s", MODE_PRIVATE)
        var i = modes.indexOfFirst { it.first == prefs.getString("last", "") }.coerceAtLeast(0)
        var retries = 0
        var lastUpdateCheck = 0L
        if (Os.sysconf(OsConstants._SC_PAGESIZE) > 4096) log("هشدار: صفحه‌ی ۱۶ کیلوبایتی؛ Psiphon شاید اجرا نشود")
        while (id == session) {
            val (name, args) = modes[i % modes.size]
            try {
                kick = false
                port = if ("--psiphon " in args) 1821 else 1819
                show(id, "در حال اتصال: $name")
                log("روش: $name")
                startCore(id, args)
                val deadline = System.currentTimeMillis() + 120_000
                var ok = false
                while (id == session && !ok && !kick && core?.isAlive == true && System.currentTimeMillis() < deadline) {
                    Thread.sleep(2000); ok = probe()
                }
                if (ok && id == session) {
                    prefs.edit().putString("last", name).apply()
                    startTun(id)
                    connected = true
                    retries = 2
                    show(id, "متصل: $name")
                    var fails = 0
                    var ticks = 0
                    while (id == session && !kick && fails < 3 && core?.isAlive == true) {
                        Thread.sleep(2000)
                        if (++ticks >= (if (fails == 0) 7 else 2)) { ticks = 0; fails = if (probe()) 0 else fails + 1 }
                        if (prefs.getBoolean("autoUpdate", true) && System.currentTimeMillis() - lastUpdateCheck > 6 * 3600_000L) {
                            lastUpdateCheck = System.currentTimeMillis()
                            thread { Updater.notifyIfNew(applicationContext) }
                        }
                    }
                    log(if (kick) "اتصال دوباره" else "قطع شد (خطای تست: $fails، هسته: ${core?.isAlive})")
                } else if (id == session) log("$name وصل نشد")
                connected = false
                stopCore()
                // روشی که وصل بوده دو بار دیگر امتحان می‌شود، بعد نوبت بعدی است
                if (retries > 0) retries-- else if (!kick) i++
            } catch (e: InterruptedException) {
                break
            } catch (e: SecurityException) {
                fail(id, e); break
            } catch (e: Exception) {
                log("خطا: $e"); stopCore()
                if (e.message == "اجازه‌ی VPN داده نشده") { fail(id, e); break }
                i++
                try { Thread.sleep(5000) } catch (x: InterruptedException) { break }
            }
        }
    }

    private fun fail(id: Int, e: Exception) {
        if (id != session) return
        log("خطا: $e"); shutdown(); status = "خطا: ${e.message}"
    }

    @Synchronized
    private fun startCore(id: Int, args: String) {
        if (id != session) return
        val lib = applicationInfo.nativeLibraryDir
        val cmd = mutableListOf("$lib/libaether.so")
        cmd += args.split(" ")
        cmd += listOf("-4", "--scan", "balanced", "--quick-reconnect", "--bind", "127.0.0.1:1819",
            "--config", "${filesDir}/aether.toml")
        if ("--psiphon " in args) cmd += listOf("--psiphon-bind", "127.0.0.1:1821")
        else if (getSharedPreferences("s", MODE_PRIVATE).getBoolean("notIR", true)) cmd += listOf("--exit-loc", "!IR")
        if ("--psiphon " in args || "--handshake-via" in args) cmd += listOf("--psiphon-bin", "$lib/libpsiphon.so")
        val pb = ProcessBuilder(cmd).directory(filesDir).redirectErrorStream(true)
        pb.environment()["HOME"] = filesDir.path
        pb.environment()["TMPDIR"] = cacheDir.path
        val p = pb.start()
        p.outputStream.close()
        core = p
        thread { runCatching { p.inputStream.bufferedReader().forEachLine { log(it) } } }
    }

    @Synchronized
    private fun stopCore() {
        core?.let { it.destroy(); runCatching { it.waitFor(3, java.util.concurrent.TimeUnit.SECONDS); it.destroyForcibly() } }
        core = null
    }

    private fun probe(): Boolean = listOf("https://www.gstatic.com/generate_204", "https://cp.cloudflare.com/generate_204").any { url ->
        runCatching {
            val c = URL(url).openConnection(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))) as HttpsURLConnection
            c.connectTimeout = 6000; c.readTimeout = 6000
            try { c.responseCode == 204 } finally { c.disconnect() }
        }.getOrDefault(false)
    }

    @Synchronized
    private fun startTun(id: Int) {
        if (id != session) return
        if (tun == null) {
            val b = Builder().setSession("Aether EH").setMtu(8500)
                .addAddress("198.18.0.1", 32).addRoute("0.0.0.0", 0)
                .addAddress("fc00::1", 128).addRoute("::", 0)
                .addDnsServer("198.18.0.2")
                .addDisallowedApplication(packageName)
            getSharedPreferences("s", MODE_PRIVATE).getStringSet("bypass", emptySet())!!
                .forEach { runCatching { b.addDisallowedApplication(it) } }
            tun = b.establish() ?: error("اجازه‌ی VPN داده نشده")
        } else TProxyService.TProxyStopService()
        val conf = File(cacheDir, "tun.yml")
        conf.writeText("""
tunnel:
  mtu: 8500
  ipv4: 198.18.0.1
  ipv6: 'fc00::1'
socks5:
  port: $port
  address: 127.0.0.1
  udp: 'udp'
mapdns:
  address: 198.18.0.2
  port: 53
  network: 100.64.0.0
  netmask: 255.192.0.0
  cache-size: 10000
""")
        check(TProxyService.TProxyStartService(conf.path, tun!!.fd)) { "تونل اجرا نشد" }
    }

    @Synchronized
    private fun stopTun() {
        if (tun != null) { TProxyService.TProxyStopService(); runCatching { tun?.close() }; tun = null }
    }

    private fun shutdown() {
        session++
        running = false; connected = false; status = "قطع"
        worker?.interrupt()
        unwatchNetwork(); stopCore(); stopTun()
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
    }

    override fun onRevoke() = shutdown()
    override fun onDestroy() { if (running) shutdown(); super.onDestroy() }
}
