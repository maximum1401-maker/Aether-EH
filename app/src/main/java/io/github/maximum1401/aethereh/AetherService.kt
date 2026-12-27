package io.github.maximum1401.aethereh

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.*
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.os.Build
import android.os.PowerManager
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
            while (logs.size > 600) logs.removeFirst()
        }
        // HTTP/2 روی خط مخابرات معمولاً وصل نمی‌شود، پس آخر امتحان می‌شود
        val MODES = listOf(
            "MASQUE HTTP/3" to "--masque", "WireGuard" to "--wg", "Gool" to "--gool",
            "Gool GB" to "--gool --nat64 GB", "Gool FI" to "--gool --nat64 FI",
            "MASQUE HTTP/2" to "--masque --http2 --fragment")
        val AI_MODES = listOf(
            "آلمان تک‌لایه" to "--masque --handshake-via DE", "Gool" to "--gool",
            "هلند تک‌لایه" to "--masque --handshake-via NL",
            "Gool GB" to "--gool --nat64 GB", "Gool FI" to "--gool --nat64 FI",
            "Psiphon آلمان" to "--masque --psiphon --psiphon-region DE")

        // زاپاس‌ها از WARP رد نمی‌شوند؛ وقتی بقیه وصل نشدند به کار می‌آیند
        val FALLBACKS = listOf(
            "Psiphon مستقل" to "--psiphon-only",
            "Psiphon CDN" to "--psiphon-only --psiphon-mode cdn",
            "تور" to "--tor-only")

        /** همه‌ی روش‌های یک حالت؛ تور برای هوش مصنوعی به درد نمی‌خورد (سرویس‌ها می‌بندندش). */
        fun allModes(ai: Boolean) = if (ai) AI_MODES + FALLBACKS.dropLast(1) else MODES + FALLBACKS
    }

    private var core: Process? = null
    // زمان‌هایی که هسته گفته تونلش مرده و دارد از نو می‌سازد
    private val deaths = java.util.concurrent.CopyOnWriteArrayList<Long>()
    private val rebuilt = Regex("(WireGuard|MASQUE|gool|masque-in-masque) tunnel (closed|ended).*reconnecting")
    private val registered = java.util.Collections.synchronizedSet(mutableSetOf<String>())   // ثبت‌های امتحان‌شده
    private var tun: ParcelFileDescriptor? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var wake: PowerManager.WakeLock? = null
    @Volatile private var net = ""      // اینترنتی که حافظه‌ی روش‌ها برای آن است

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "reconnect" -> { if (running) { kick = true; return START_STICKY }; stopSelf(); return START_NOT_STICKY }
            "stop" -> { shutdown(); return START_NOT_STICKY }
        }
        if (running) return START_STICKY
        // intent خالی یعنی سیستم سرویس را دوباره راه انداخته است
        val prefs = getSharedPreferences("s", MODE_PRIVATE)
        running = true
        foreground("در حال اتصال")
        // با صفحه‌ی خاموش هم هسته کار کند
        if (wake == null) wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AetherEH:vpn").apply { setReferenceCounted(false); acquire() }
        val ai = prefs.getBoolean("ai", false)
        val test = intent?.action == "test"
        val list = if (ai) AI_MODES else MODES
        val fixed = allModes(ai).filter { it.first == prefs.getString("fixed", "") }
        val id = ++session
        registered.clear()
        val previous = worker
        watchNetwork()
        worker = thread {
            runCatching { previous?.join() }
            if (test) {
                try { testModes(id, list, ai) } catch (e: InterruptedException) { return@thread }
                loop(id, emptyList(), ai)
            } else loop(id, fixed, ai)
        }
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

    /** نشانه‌ی اینترنت فعلی (اپراتور یا وای‌فای)، یا null وقتی شبکه‌ای نیست. */
    private fun netKey(): String? = runCatching {
        val cm = getSystemService(ConnectivityManager::class.java)
        val n = cm.activeNetwork ?: return null
        val caps = cm.getNetworkCapabilities(n) ?: return null
        when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> {
                val sim = SubscriptionManager.getDefaultDataSubscriptionId()
                "sim-" + getSystemService(TelephonyManager::class.java).createForSubscriptionId(sim).networkOperator
            }
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> {
                // بدون مجوز موقعیت مکانی: از روی مودم و DNS شناخته می‌شود
                val link = cm.getLinkProperties(n) ?: return null
                val gateway = link.routes.filter { it.isDefaultRoute }.mapNotNull { it.gateway?.hostAddress }
                    .filter { '.' in it }
                val dns = link.dnsServers.mapNotNull { it.hostAddress }.filter { '.' in it }
                "wifi-" + (gateway.sorted() + dns.sorted() + listOfNotNull(link.domains)).hashCode()
            }
            else -> "other"
        }
    }.getOrNull()

    private fun saved(key: String): String {
        val prefs = getSharedPreferences("s", MODE_PRIVATE)
        return prefs.getString("$key@$net", null) ?: prefs.getString(key, "")!!
    }

    /** ترتیب روش‌ها طبق آخرین تست */
    private fun ranked(list: List<Pair<String, String>>, ai: Boolean): List<Pair<String, String>> {
        val order = saved(if (ai) "rankAi" else "rank").split("|")
        return list.sortedBy { m -> order.indexOf(m.first).let { if (it < 0) order.size else it } }
    }

    /** رتبه‌ی تست، بعد روش‌های ناپایدار عقب می‌روند؛ زاپاس‌ها همیشه آخرند. */
    private fun ordered(ai: Boolean): List<Pair<String, String>> {
        var main = ranked(if (ai) AI_MODES else MODES, ai).sortedBy { penalty(it.first) }
        // با «خروجی غیر از ایران»، MASQUE و WireGuard ساده معمولاً رد می‌شوند؛ پس آخر از همه
        // فقط تا وقتی تست سرعت نگرفته‌ایم؛ و روش جریمه‌شده جلوتر از روش سالم نمی‌رود
        if (!ai && saved("rank").isEmpty() && getSharedPreferences("s", MODE_PRIVATE).getBoolean("notIR", true))
            main = main.sortedWith(compareBy<Pair<String, String>>({ penalty(it.first) }, { !it.second.startsWith("--gool") }))
        return main + allModes(ai).filter { it in FALLBACKS }
    }

    /** هر ۶ ساعت یک پله از جریمه‌ی قدیمی بخشیده می‌شود. */
    private fun penalty(name: String): Int {
        val prefs = getSharedPreferences("s", MODE_PRIVATE)
        val value = prefs.getInt("pen_$name@$net", 0)
        val age = System.currentTimeMillis() - prefs.getLong("penAt_$name@$net", 0)
        return (value - (age / (6 * 3600_000L)).coerceIn(0, 3).toInt()).coerceAtLeast(0)
    }

    private fun setPenalty(name: String, value: Int) =
        getSharedPreferences("s", MODE_PRIVATE).edit().putInt("pen_$name@$net", value.coerceIn(0, 3))
            .putLong("penAt_$name@$net", System.currentTimeMillis()).apply()

    /** برنامه از VPN بیرون است، پس این درخواست‌ها مستقیم از خط می‌روند. */
    private fun lineUp(): Boolean = netKey() != null && listOf("https://www.irna.ir/", "https://www.shaparak.ir/",
        "https://www.digikala.com/", "https://www.aparat.com/").any { url ->
        runCatching {
            val c = URL(url).openConnection(Proxy.NO_PROXY) as HttpsURLConnection
            c.connectTimeout = 5000; c.readTimeout = 5000
            try { c.responseCode > 0 } finally { c.disconnect() }
        }.getOrElse { it is javax.net.ssl.SSLPeerUnverifiedException }
    }

    private fun waitForLine(id: Int) {
        log("اینترنت خود خط قطع است؛ منتظر برگشتن آن")
        show(id, "اینترنت خط قطع است")
        val deadline = System.currentTimeMillis() + 60_000
        while (id == session && !kick && System.currentTimeMillis() < deadline) {
            Thread.sleep(5000)
            if (lineUp()) break
        }
    }

    /** هر روش را با اسکن تازه‌ی سرور وصل می‌کند و تأخیر و سرعت را می‌سنجد. */
    private fun testModes(id: Int, modes: List<Pair<String, String>>, ai: Boolean) {
        net = netKey() ?: net
        val results = mutableListOf<Triple<String, Long, Long>>()   // نام، سرعت، تأخیر
        val refused = mutableSetOf<String>()
        for ((n, mode) in modes.withIndex()) {
            if (id != session) return
            val (name, args) = mode
            show(id, "تست ${n + 1} از ${modes.size}: $name")
            log("--- تست $name ---")
            try {
                port = portFor(args)
                startCore(id, args, quick = false)
                val deadline = System.currentTimeMillis() + maxOf(90_000L, timeoutFor(args))
                var ms = -1L
                while (id == session && ms < 0 && core?.isAlive == true && System.currentTimeMillis() < deadline) {
                    Thread.sleep(2000)
                    val from = System.currentTimeMillis()
                    if (probe()) ms = System.currentTimeMillis() - from
                }
                if (ms >= 0 && id == session) {
                    val kb = speed()
                    results += Triple(name, kb, ms)
                    if (ai && !aiOpen()) { refused += name; log("$name: سرویس‌های هوش مصنوعی این خروجی را نپذیرفتند") }
                    log("نتیجه $name: $kb KB/s، $ms ms")
                } else log("$name وصل نشد")
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                log("خطا: $e")
            } finally {
                stopCore(id)
            }
        }
        if (id != session) return
        if (results.isEmpty()) { log("هیچ روشی در تست وصل نشد"); return }
        // نتیجه‌ی تست تازه، جریمه‌های قدیمی را کنار می‌زند
        val passed = results.map { it.first }.toSet()
        modes.forEach { setPenalty(it.first, if (it.first in passed) 0 else 1) }
        // سرعت و تأخیر با هم: خروجی کند در پاسخ، برای وب‌گردی و هوش مصنوعی خوب نیست
        val best = results.sortedByDescending { (it.second + 1) / (1 + it.third / 2000.0) }.sortedBy { it.first in refused }
        log("ترتیب: " + best.joinToString("، ") { "${it.first} (${it.second} KB/s)" })
        getSharedPreferences("s", MODE_PRIVATE).edit().putString((if (ai) "rankAi" else "rank") + "@$net", best.joinToString("|") { it.first })
            .putString("last@$net", best[0].first).putString("fixed", "").apply()
    }

    /** سرعت دانلود از داخل تونل، حداکثر ۲ مگابایت یا ۸ ثانیه (KB/s) */
    private fun speed(): Long {
        var got = 0L
        var from = 0L
        runCatching {
            val c = URL("https://speed.cloudflare.com/__down?bytes=2000000")
                .openConnection(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))) as HttpsURLConnection
            c.connectTimeout = 10000; c.readTimeout = 10000
            try {
                c.inputStream.use { input ->
                    val buffer = ByteArray(32768)
                    from = System.currentTimeMillis()
                    while (System.currentTimeMillis() - from < 8000) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        got += n
                    }
                }
            } finally { c.disconnect() }
        }
        return if (from == 0L) 0 else got * 1000 / 1024 / maxOf(System.currentTimeMillis() - from, 50L)
    }

    private fun loop(id: Int, fixed: List<Pair<String, String>>, ai: Boolean) {
        val prefs = getSharedPreferences("s", MODE_PRIVATE)
        var modes = fixed
        var i = 0
        var known = ""      // روشی که قبلاً روی همین اینترنت وصل شده
        var hurry = false   // آن روش اول فقط فرصت کوتاه دارد
        var chosen: String? = null
        var retries = 0
        var short = 0       // قطعی‌های زودهنگام پشت سر هم
        var failed = 0      // روش‌های وصل‌نشده پشت سر هم
        var dropped = ""    // روشی که آخرین بار زود قطع شد
        var lastUpdateCheck = 0L
        if (Os.sysconf(OsConstants._SC_PAGESIZE) > 4096) log("هشدار: صفحه‌ی ۱۶ کیلوبایتی؛ Psiphon شاید اجرا نشود")
        while (id == session) {
            val now = netKey() ?: chosen ?: ""
            if (now != chosen) {   // اولین بار، یا اینترنت عوض شده
                if (chosen != null) log("اینترنت عوض شد؛ حافظه‌ی همین شبکه به کار می‌رود")
                chosen = now; net = now
                modes = fixed.ifEmpty { ordered(ai) }
                known = saved("last")
                i = modes.indexOfFirst { it.first == known && penalty(it.first) == 0 }.coerceAtLeast(0)
                retries = 0; short = 0; failed = 0; dropped = ""
                hurry = true
            }
            val (name, args) = modes[i % modes.size]
            try {
                kick = false
                port = portFor(args)
                val heavy = short >= 2 || failed >= modes.size
                show(id, "در حال اتصال: $name")
                log("روش: $name" + if (heavy) " (مبهم‌سازی سنگین‌تر)" else "")
                startCore(id, args, heavy = heavy)
                val quickTry = hurry && fixed.isEmpty() && name == known && timeoutFor(args) == 90_000L
                hurry = false
                val deadline = System.currentTimeMillis() + if (quickTry) 45_000L else timeoutFor(args)
                var ok = false
                while (id == session && !ok && !kick && core?.isAlive == true && System.currentTimeMillis() < deadline) {
                    Thread.sleep(2000); ok = probe()
                }
                var lineLost = false
                val aiRefused = ok && id == session && ai && !aiOpen()
                // تا وقتی روش امتحان‌نشده مانده، خروجی ردشده را نگه ندار
                val skip = aiRefused && fixed.isEmpty() && failed < modes.size
                if (ok && !skip && id == session) {
                    prefs.edit().putString("last@$net", name).apply()
                    startTun(id)
                    if (id != session) break
                    connected = true
                    retries = 2
                    if (!aiRefused) failed = 0
                    val since = System.currentTimeMillis()
                    show(id, "متصل: $name" + if (aiRefused) " (هوش مصنوعی شاید باز نشود)" else "")
                    var fails = 0
                    var ticks = 0
                    var last = TProxyService.TProxyGetStats()
                    var since6 = System.currentTimeMillis()
                    var stalled = false
                    var lastBulk = 0L
                    var unstable = false
                    while (id == session && !kick && fails < (if (stalled) 2 else 3) && core?.isAlive == true) {
                        Thread.sleep(2000)
                        // تست از تونل رد نمی‌شود؛ پس زنده بودن خود تونل جدا بررسی می‌شود
                        if (!TProxyService.TProxyIsRunning()) { log("تونل متوقف شد"); break }
                        ticks++
                        if (fixed.isEmpty() && deaths.count { it > System.currentTimeMillis() - 120_000 } >= 2) {
                            unstable = true
                            break
                        }
                        // آمار تونل: اگر داده می‌رود ولی چیزی برنمی‌گردد، زود بررسی کن
                        val span = System.currentTimeMillis() - since6
                        if (span >= 6000) {
                            val now2 = TProxyService.TProxyGetStats()
                            val up = now2[1] - last[1]
                            val down = now2[3] - last[3]
                            last = now2; since6 = System.currentTimeMillis()
                            stalled = up > 2000 && down < 4000
                            show(id, "متصل: $name\n↓ ${down.coerceAtLeast(0) * 1000 / 1024 / span}   ↑ ${up.coerceAtLeast(0) * 1000 / 1024 / span} KB/s")
                        }
                        if (ticks >= (if (fails > 0 || stalled) 3 else 8)) {
                            ticks = 0
                            var ok2 = probe(6000)
                            // بسته‌های کوچک رد می‌شوند ولی داده‌ی حجیم نه
                            if (ok2 && stalled && System.currentTimeMillis() - lastBulk > 60_000) {
                                lastBulk = System.currentTimeMillis(); ok2 = bulk()
                                if (!ok2) log("داده‌ی حجیم رد نمی‌شود")
                            }
                            fails = if (ok2) 0 else fails + 1
                        }
                        if (prefs.getBoolean("autoUpdate", true) && System.currentTimeMillis() - lastUpdateCheck > 6 * 3600_000L) {
                            lastUpdateCheck = System.currentTimeMillis()
                            thread { Updater.notifyIfNew(applicationContext) }
                        }
                    }
                    val minutes = (System.currentTimeMillis() - since) / 60_000
                    log(if (kick) "اتصال دوباره" else "قطع شد بعد از $minutes دقیقه (خطای تست: $fails، هسته: ${core?.isAlive})")
                    if (!kick && id == session) {
                        if (!lineUp()) lineLost = true
                        else if (minutes < 5) { short++; setPenalty(name, penalty(name) + 1) }
                        else short = 0
                    }
                    if (minutes >= 15) setPenalty(name, 0)
                    // دو قطعی زود پشت سر هم، یا تونلی که مدام می‌میرد: روش بعدی
                    if (!kick && !lineLost && id == session) {
                        val again = minutes < 5 && dropped == name
                        dropped = if (minutes < 5) name else ""
                        if (fixed.isEmpty() && (unstable || again)) {
                            log("$name ناپایدار است" + (if (unstable) " (تونل دو بار مرد)" else " (دو قطعی زود)") + "؛ روش بعدی")
                            // قطعی زیر ۵ دقیقه بالاتر جریمه شده است
                            if (minutes >= 5) setPenalty(name, penalty(name) + 1)
                            retries = 0; dropped = ""
                        }
                    }
                } else if (skip && id == session) {
                    log("$name وصل شد ولی سرویس‌های هوش مصنوعی خروجی آن را نپذیرفتند")
                    failed++; retries = 0
                } else if (id == session && !kick) {
                    if (lineUp()) {
                        log("$name وصل نشد")
                        if (registerViaPsiphon(id, args)) continue   // همان روش، با هویت تازه
                        if (id != session) break
                        // تلاش کوتاه جریمه ندارد؛ در دور بعد با مهلت کامل امتحان می‌شود
                        if (!quickTry && !kick) { failed++; setPenalty(name, penalty(name) + 1) }
                    }
                    else lineLost = true
                }
                if (id != session) break   // نشست قدیمی به وضعیت نشست تازه دست نمی‌زند
                connected = false
                stopCore(id)
                if (lineLost) { waitForLine(id); continue }   // همان روش، بدون جریمه
                // روشی که وصل بوده دو بار دیگر امتحان می‌شود، بعد نوبت بعدی است
                if (retries > 0) retries-- else if (!kick) i++
            } catch (e: InterruptedException) {
                break
            } catch (e: SecurityException) {
                fail(id, e); break
            } catch (e: Exception) {
                log("خطا: $e"); stopCore(id)
                if (e.message == "اجازه‌ی VPN داده نشده") { fail(id, e); break }
                i++
                try { Thread.sleep(5000) } catch (x: InterruptedException) { break }
            }
        }
    }

    /**
     * اگر هویت لازم برای این روش ساخته نشده (ثبت WARP روی این خط مسدود است)، آن را یک بار
     * از داخل Psiphon ثبت می‌کند. WireGuard و MASQUE هر کدام هویت خودشان را دارند؛ Gool علاوه بر MASQUE یک هویت دوم می‌خواهد.
     * true یعنی هویت تازه ساخته شد و همان روش دوباره امتحان شود.
     */
    private fun registerViaPsiphon(id: Int, args: String): Boolean {
        if ("--psiphon-only" in args || "--tor-only" in args) return false
        val flags = args.split(" ")
        val kind = when {
            "--wg" in flags -> "wg"
            "--gool" in flags -> "gool"      // هویت MASQUE به‌علاوه‌ی هویت دوم Gool
            else -> "masque"
        }
        val needed = when (kind) {
            "wg" -> listOf("aether.toml")
            "gool" -> listOf("aether-masque.toml", "aether-masque-gool.toml")
            else -> listOf("aether-masque.toml")
        }.map { File(filesDir, it) }
        if (needed.all { it.exists() } || kind in registered) return false
        registered += kind
        stopCore(id)
        show(id, "ثبت هویت از داخل Psiphon…")
        log("هویت WARP ساخته نشده؛ ثبت از داخل Psiphon")
        val lib = applicationInfo.nativeLibraryDir
        synchronized(this) {
            if (id != session) return false
            val pb = ProcessBuilder("$lib/libaether.so", "--register", kind, "--psiphon-reverse",
                "--psiphon-bin", "$lib/libpsiphon.so", "--config", "${filesDir}/aether.toml")
                .directory(filesDir).redirectErrorStream(true)
            pb.environment()["HOME"] = filesDir.path
            pb.environment()["TMPDIR"] = cacheDir.path
            val p = pb.start()
            p.outputStream.close()
            core = p
            thread { runCatching { p.inputStream.bufferedReader().forEachLine { log(it) } } }
        }
        val deadline = System.currentTimeMillis() + 180_000
        while (id == session && !kick && core?.isAlive == true && System.currentTimeMillis() < deadline) Thread.sleep(2000)
        stopCore(id)
        val made = needed.all { it.exists() }
        if (kick && !made) registered -= kind      // با عوض شدن شبکه نیمه‌کاره ماند
        log(if (made) "هویت ساخته شد" else "ثبت از داخل Psiphon هم موفق نشد")
        return made
    }

    private fun timeoutFor(args: String) = when {
        "--tor-only" in args -> 330_000L
        "--psiphon" in args -> 150_000L
        else -> 90_000L
    }

    private fun fail(id: Int, e: Exception) {
        if (id != session) return
        log("خطا: $e"); shutdown(); status = "خطا: ${e.message}"
    }

    @Synchronized
    private fun startCore(id: Int, args: String, quick: Boolean = true, heavy: Boolean = false) {
        if (id != session) return
        val lib = applicationInfo.nativeLibraryDir
        val prefs = getSharedPreferences("s", MODE_PRIVATE)
        val cmd = mutableListOf("$lib/libaether.so")
        cmd += args.split(" ")
        cmd += listOf("--bind", "127.0.0.1:1819", "--config", "${filesDir}/aether.toml")
        when {
            "--tor-only" in args -> cmd += listOf("--native-lib-dir", lib, "--tor-dir", "${filesDir}/tor")
            "--psiphon-only" in args -> {
                cmd += listOf("--psiphon-bin", "$lib/libpsiphon.so")
                if (prefs.getBoolean("ai", false)) cmd += listOf("--psiphon-region", "DE")
            }
            else -> {
                cmd += listOf("-4", "--scan", "balanced", if (quick) "--quick-reconnect" else "--no-quick-reconnect")
                if ("--psiphon " in args) cmd += listOf("--psiphon-bind", "127.0.0.1:1821")
                else if (prefs.getBoolean("notIR", true)) cmd += listOf("--exit-loc", "!IR")
                if ("--psiphon " in args || "--handshake-via" in args) cmd += listOf("--psiphon-bin", "$lib/libpsiphon.so")
                if (heavy) cmd += listOf("--noize", if ("--wg" in args) "aggressive" else "gfw")
            }
        }
        val pb = ProcessBuilder(cmd).directory(filesDir).redirectErrorStream(true)
        pb.environment()["HOME"] = filesDir.path
        pb.environment()["TMPDIR"] = cacheDir.path
        val p = pb.start()
        p.outputStream.close()
        core = p
        deaths.clear()
        thread {
            runCatching {
                p.inputStream.bufferedReader().forEachLine {
                    log(it)
                    if (core === p && rebuilt.containsMatchIn(it)) deaths.add(System.currentTimeMillis())
                }
            }
        }
    }

    @Synchronized
    private fun stopCore() {
        core?.let {
            it.destroy()
            try { it.waitFor(3, java.util.concurrent.TimeUnit.SECONDS) }
            catch (e: InterruptedException) { Thread.currentThread().interrupt() }
            if (it.isAlive) it.destroyForcibly()
        }
        core = null
    }

    /** ترد یک نشست قدیمی نباید هسته‌ی نشست تازه را ببندد. */
    @Synchronized
    private fun stopCore(id: Int) { if (id == session) stopCore() }

    private fun portFor(args: String) = if ("--psiphon " in args) 1821 else 1819

    /** ۶۴ کیلوبایت واقعی از داخل تونل */
    private fun bulk(): Boolean = runCatching {
        val c = URL("https://speed.cloudflare.com/__down?bytes=65536")
            .openConnection(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))) as HttpsURLConnection
        c.connectTimeout = 8000; c.readTimeout = 8000
        try {
            // اگر خود سرور تست رد کرد، تقصیر تونل نیست
            if (c.responseCode != 200) true else c.inputStream.use { it.readBytes().size >= 65536 }
        } finally { c.disconnect() }
    }.getOrDefault(false)

    private fun probe(limit: Int = 9000): Boolean = listOf("https://www.gstatic.com/generate_204", "https://cp.cloudflare.com/generate_204",
        "https://www.youtube.com/generate_204").any { url ->
        runCatching {
            val c = URL(url).openConnection(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))) as HttpsURLConnection
            c.connectTimeout = limit; c.readTimeout = limit   // خط کند را قطع حساب نکن
            try { c.responseCode == 204 } finally { c.disconnect() }
        }.getOrDefault(false)
    }

    /** false فقط وقتی سرویس صریحاً این کشور را رد کند (403/451)؛ خطای شبکه رد حساب نمی‌شود.
     *  401 یعنی سرور جواب داده و فقط کلید ندارد. */
    private fun aiOpen(): Boolean {
        val codes = mutableListOf<Int>()
        for (url in listOf("https://api.anthropic.com/v1/models", "https://api.openai.com/v1/models")) {
            val code = runCatching {
                val c = URL(url).openConnection(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))) as HttpsURLConnection
                c.connectTimeout = 9000; c.readTimeout = 9000
                try { c.responseCode } finally { c.disconnect() }
            }.getOrDefault(-1)
            if (code == 401) return true
            codes += code
        }
        return codes.none { it == 403 || it == 451 }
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
  udp: '${if (getSharedPreferences("s", MODE_PRIVATE).getBoolean("blockUdp", true)) "tcp" else "udp"}'
mapdns:
  address: 198.18.0.2
  port: 53
  network: 100.64.0.0
  netmask: 255.192.0.0
  cache-size: 10000
""")
        check(TProxyService.TProxyStartService(conf.path, tun!!.fd)) { "تونل اجرا نشد" }
        Thread.sleep(500)   // خطای تنظیمات، تونل را بلافاصله می‌بندد
        check(TProxyService.TProxyIsRunning()) { "تونل بلافاصله بسته شد" }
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
        wake?.release(); wake = null
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
    }

    override fun onRevoke() = shutdown()
    override fun onDestroy() { if (running) shutdown(); super.onDestroy() }
}
