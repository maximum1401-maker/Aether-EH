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
        @Volatile private var skipNext = false     // دکمه‌ی «روش بعدی»
        @Volatile private var testing = false
        private var worker: Thread? = null
        val logs = ArrayDeque<String>()
        fun log(s: String) = synchronized(logs) {
            logs.addLast(SimpleDateFormat("HH:mm:ss ", Locale.US).format(Date()) + s)
            while (logs.size > 10000) logs.removeFirst()
        }
        // HTTP/2 روی خط مخابرات معمولاً وصل نمی‌شود، پس آخر امتحان می‌شود
        val MODES = listOf(
            "MASQUE HTTP/3" to "--masque", "WireGuard" to "--wg",
            "MASQUE HTTP/2" to "--masque --http2", "Gool" to "--gool",
            "Gool GB" to "--gool --nat64 GB", "Gool FI" to "--gool --nat64 FI")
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
    private var regTries = 0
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
            // «روش بعدی» و «هدف یا روش عوض شد»
            "next", "apply" -> {
                if (!running) { stopSelf(); return START_NOT_STICKY }
                if (testing && intent.action == "next") return START_STICKY
                if (intent.action == "next") skipNext = true
                kick = true
                return START_STICKY
            }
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
        skipNext = false
        val previous = worker
        watchNetwork()
        didban(id)
        worker = thread {
            runCatching { previous?.join() }
            if (test) {
                testing = true
                try { testModes(id, list, ai) } catch (e: InterruptedException) { return@thread } finally { testing = false }
                loop(id, emptyList(), ai)
            } else loop(id, fixed, ai)
        }
        return START_STICKY
    }

    /** تا وقتی این نشست زنده و وصل است: پیام‌های منتظر، علامت «متصل» و «توضیحات» */
    private fun didban(id: Int) = thread {
        val client = Didban(File(filesDir, "outbox"))
        val prefs = getSharedPreferences("s", MODE_PRIVATE)
        var lastPing = 0L
        var lastNote = 0L
        var nextSend = 0L
        var wait = 60_000L      // بعد از ارسال ناموفق دو برابر می‌شود، تا نیم ساعت
        var wasConnected = false
        while (id == session) {
            Thread.sleep(5000)
            if (id != session) continue
            // وصل که شد، از داخل تونل دوباره امتحان شود بدون انتظار
            if (connected && !wasConnected) { nextSend = 0; lastNote = 0; wait = 60_000L }
            wasConnected = connected
            val via = if (connected) port else null    // وصل نیست: مستقیم
            runCatching {
                val now = System.currentTimeMillis()
                if (client.pending() > 0 && now >= nextSend) {
                    val sent = client.flush(via)
                    if (sent > 0) log("$sent پیام برای دیده‌بان فرستاده شد")
                    if (client.pending() > 0) log("ارسال به دیده‌بان ناموفق (کد ${client.lastCode})")
                    wait = if (client.pending() == 0) 60_000L else (wait * 2).coerceAtMost(1_800_000L)
                    nextSend = if (client.pending() == 0) 0 else System.currentTimeMillis() + wait
                }
                if (connected && prefs.getBoolean("count", true) && now - lastPing > 300_000) {
                    lastPing = now
                    client.ping(port, dailyId(prefs))
                }
                if (now - lastNote > 1_800_000) {
                    lastNote = now      // موفق یا ناموفق، تا نیم ساعت دیگر دوباره نه
                    client.note(via)?.let { (text, updated) -> prefs.edit().putString("note", text).putLong("noteAt", updated).apply() }
                }
            }
        }
    }

    /** کد تصادفی که هر روز عوض می‌شود؛ به گوشی یا شخص ربطی ندارد */
    private fun dailyId(prefs: android.content.SharedPreferences): String {
        val day = (System.currentTimeMillis() / 86_400_000L).toString()
        if (prefs.getString("didDay", "") != day) prefs.edit().putString("didDay", day)
            .putString("did", java.util.UUID.randomUUID().toString().replace("-", "")).apply()
        return prefs.getString("did", "")!!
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
        // تونل باز است ولی هنوز وصل نیست: اینترنت گوشی عمداً متوقف است تا چیزی بیرون نرود
        val text = if (tun != null && !connected) "$text\n(اینترنت گوشی تا وصل شدن متوقف است)" else text
        status = text
        getSystemService(NotificationManager::class.java).notify(1, notification(text))
    }

    private fun watchNetwork() {
        if (netCallback != null) return
        var last: Network? = null
        var lastId = ""
        var gone = false
        val cm = getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            fun seen(network: Network, caps: NetworkCapabilities?, link: LinkProperties?) {
                // روشن شدن خود VPN «عوض شدن اینترنت» نیست
                if (caps == null || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return
                val id = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "دیتا " + SubscriptionManager.getDefaultDataSubscriptionId()
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> {
                        val gateway = link?.routes?.filter { it.isDefaultRoute }?.mapNotNull { it.gateway?.hostAddress }
                            ?.filter { '.' in it }.orEmpty()
                        if (gateway.isEmpty()) return       // مشخصات مودم هنوز نرسیده است
                        val dns = link!!.dnsServers.mapNotNull { it.hostAddress }.filter { '.' in it }
                        "وای‌فای " + (gateway.sorted() + dns.sorted()).hashCode()
                    }
                    else -> "دیگر"
                }
                // فقط وقتی اینترنت دیگری آمده یا قبلی کاملاً قطع شده، از نو وصل شو
                if (last != null && (gone || network != last && id != lastId)) {
                    log("شبکه عوض شد"); kick = true
                }
                last = network; lastId = id; gone = false
            }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
                seen(network, caps, cm.getLinkProperties(network))
            override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) =
                seen(network, cm.getNetworkCapabilities(network), link)
            override fun onLost(network: Network) { if (network == last) gone = true }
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
        val main = ranked(if (ai) AI_MODES else MODES, ai).sortedBy { penalty(it.first) }
        val spare = allModes(ai).filter { it in FALLBACKS }
        // اگر سه روش WARP جواب نداد، یک بار Psiphon؛ نه بعد از ۹ دقیقه
        return main.take(3) + spare.take(1) + main.drop(3) + spare.drop(1)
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
        net = key(netKey() ?: "", ai)
        kick = false
        val results = mutableListOf<Triple<String, Long, Long>>()   // نام، سرعت، تأخیر
        val refused = mutableSetOf<String>()
        for ((n, mode) in modes.withIndex()) {
            if (id != session) return
            if (kick) break
            val (name, args) = mode
            show(id, "تست ${n + 1} از ${modes.size}: $name")
            log("--- تست $name ---")
            try {
                port = portFor(args)
                startCore(id, args, quick = false)
                val deadline = System.currentTimeMillis() + maxOf(90_000L, timeoutFor(args))
                var ms = -1L
                var registeredNow = false
                while (id == session && ms < 0 && core?.isAlive == true && System.currentTimeMillis() < deadline) {
                    Thread.sleep(2000)
                    val from = System.currentTimeMillis()
                    if (probe()) ms = System.currentTimeMillis() - from
                }
                if (ms >= 0 && id == session) {
                    val kb = speed()
                    results += Triple(name, kb, ms)
                    if (ai && !aiOpen()) { refused += name; log("$name: سرویس‌های هوش مصنوعی این خروجی را نپذیرفتند") }
                    log("نتیجه $name: ${kbText(kb)}، $ms ms")
                } else if (id == session && !kick && lineUp() && registerViaPsiphon(id, args)) {
                    registeredNow = true      // هویت ساخته شد؛ همین روش دوباره تست شود
                } else log("$name وصل نشد")
                if (registeredNow && id == session) {
                    startCore(id, args, quick = false)
                    val again = System.currentTimeMillis() + timeoutFor(args)
                    while (id == session && ms < 0 && core?.isAlive == true && System.currentTimeMillis() < again) {
                        Thread.sleep(2000)
                        val from = System.currentTimeMillis()
                        if (probe()) ms = System.currentTimeMillis() - from
                    }
                    if (ms >= 0) {
                        results += Triple(name, speed(), ms)
                        if (ai && !aiOpen()) refused += name
                    } else log("$name وصل نشد")
                }
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                log("خطا: $e")
            } finally {
                stopCore(id)
            }
        }
        if (id != session) return
        if (kick) { log("اینترنت یا هدف عوض شد؛ تست ناتمام ماند و ذخیره نشد"); return }
        if (results.isEmpty()) { log("هیچ روشی در تست وصل نشد"); return }
        // نتیجه‌ی تست تازه، جریمه‌های قدیمی را کنار می‌زند
        val passed = results.map { it.first }.toSet()
        modes.forEach { setPenalty(it.first, if (it.first in passed) 0 else 1) }
        // سرعت و تأخیر با هم: خروجی کند در پاسخ، برای وب‌گردی و هوش مصنوعی خوب نیست
        // سرعتِ نامشخص میانه‌ی سرعت‌های معلوم حساب می‌شود، نه صفر
        val known = results.map { it.second }.filter { it >= 0 }.sorted()
        val middle = if (known.isEmpty()) 0L else known[known.size / 2]
        val best = results.sortedByDescending { ((if (it.second < 0) middle else it.second) + 1) / (1 + it.third / 2000.0) }.sortedBy { it.first in refused }
        log("ترتیب: " + best.joinToString("، ") { "${it.first} (${kbText(it.second)})" })
        getSharedPreferences("s", MODE_PRIVATE).edit().putString((if (ai) "rankAi" else "rank") + "@$net", best.joinToString("|") { it.first })
            .putString("last@$net", best[0].first).putString("fixed", "").apply()
    }

    /** سرعت دانلود از داخل تونل، حداکثر ۲ مگابایت یا ۸ ثانیه (KB/s). اگر هیچ سرور تستی داده ندهد -1 یعنی «نامشخص». */
    private fun speed(): Long = sequenceOf(
        "https://speed.cloudflare.com/__down?bytes=2000000",
        "https://cachefly.cachefly.net/10mb.test",
        "https://proof.ovh.net/files/10Mb.dat"
    ).map { speedFrom(it) }.firstOrNull { it >= 0 } ?: -1L

    private fun kbText(kb: Long) = if (kb < 0) "سرعت اندازه‌گیری نشد" else "$kb KB/s"

    private fun speedFrom(url: String): Long {
        var got = 0L
        var from = 0L
        val host = URL(url).host
        runCatching {
            val c = URL(url).openConnection(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))) as HttpsURLConnection
            c.connectTimeout = 10000; c.readTimeout = 10000
            try {
                if (c.responseCode != 200) { log("تست سرعت: پاسخ ${c.responseCode} از $host"); return -1 }
                c.inputStream.use { input ->
                    val buffer = ByteArray(32768)
                    from = System.currentTimeMillis()
                    while (got < 2_000_000 && System.currentTimeMillis() - from < 8000) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        got += n
                    }
                }
            } finally { c.disconnect() }
        }.onFailure { log("تست سرعت ($host): ${it.javaClass.simpleName} ${it.message}") }
        // پاسخ خیلی کوچک و زودتمام‌شده اندازه‌گیری نیست
        if (got < 65536) { log("تست سرعت ($host): فقط $got بایت رسید"); return -1 }
        return got * 1000 / 1024 / maxOf(System.currentTimeMillis() - from, 50L)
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
        var lost = 0        // «خط قطع است» پشت سر هم
        var fresh = false   // تلاش بعدی با اسکن تازه‌ی سرور
        var ai = ai
        var fixed = fixed
        var lastUpdateCheck = 0L
        if (Os.sysconf(OsConstants._SC_PAGESIZE) > 4096) log("هشدار: صفحه‌ی ۱۶ کیلوبایتی؛ Psiphon و تور شاید اجرا نشوند")
        while (id == session) {
            // هدف یا روش دستی وسط اتصال عوض شده؟
            val aiNow = prefs.getBoolean("ai", false)
            val fixedNow = allModes(aiNow).filter { it.first == prefs.getString("fixed", "") }
            if (aiNow != ai || fixedNow != fixed && chosen != null && kick) {
                ai = aiNow; fixed = fixedNow; chosen = null; skipNext = false
                log(if (ai) "هدف: خارج (هوش مصنوعی)" else "هدف: وب و یوتیوب")
            }
            val now = netKey() ?: chosen ?: ""
            if (now != chosen) {   // اولین بار، یا اینترنت عوض شده
                if (chosen != null) log("اینترنت عوض شد؛ حافظه‌ی همین شبکه به کار می‌رود")
                chosen = now; net = key(now, ai)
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
                startCore(id, args, quick = !fresh, heavy = heavy)
                fresh = false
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
                    // زاپاسِ کند «آخرین روش موفق» نمی‌شود؛ دفعه‌ی بعد دوباره WARP اول است
                    if (FALLBACKS.none { it.first == name }) prefs.edit().putString("last@$net", name).apply()
                    // UDP (تماس و QUIC) فقط روی WARP؛ و اگر این اینترنت با آن ناپایدار بود، یک روز بسته می‌ماند
                    val udp = carriesUdp(args) && System.currentTimeMillis() - prefs.getLong("noUdp@$net", 0) > 24 * 3600_000L
                    startTun(id, udp)
                    if (id != session) break
                    connected = true
                    retries = 1
                    lost = 0
                    if (!aiRefused) failed = 0
                    val since = System.currentTimeMillis()
                    val note = if (aiRefused) "\n⚠️ هوش مصنوعی شاید باز نشود" else ""
                    show(id, "متصل: $name$note")
                    var fails = 0
                    var ticks = 0
                    var last = TProxyService.TProxyGetStats()
                    var since6 = System.currentTimeMillis()
                    var stalled = false
                    var lastBulk = 0L
                    var unstable = false
                    var needBulk = false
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
                            show(id, "متصل: $name$note\n↓ ${down.coerceAtLeast(0) * 1000 / 1024 / span}   ↑ ${up.coerceAtLeast(0) * 1000 / 1024 / span} KB/s")
                        }
                        if (ticks >= (if (fails > 0 || stalled) 3 else 8)) {
                            ticks = 0
                            var ok2 = probe(6000)
                            // بسته‌های کوچک رد می‌شوند ولی داده‌ی حجیم نه
                            // اگر یک بار رد نشد، بررسی بعدی هم حجیم است تا تست کوچک آن را پاک نکند
                            if (ok2 && (needBulk || stalled && System.currentTimeMillis() - lastBulk > 60_000)) {
                                lastBulk = System.currentTimeMillis(); ok2 = bulk(); needBulk = !ok2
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
                    if (udp && !kick && !lineLost && id == session && (unstable || minutes < 5)) {
                        prefs.edit().putLong("noUdp@$net", System.currentTimeMillis()).apply()
                        log("برای پایداری، UDP روی این اینترنت تا یک روز بسته می‌شود")
                    }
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
                if (skipNext) {
                    skipNext = false
                    log(if (fixed.isEmpty()) "رفتن به روش بعدی" else "روش دستی است؛ با سرور تازه")
                    setPenalty(name, penalty(name) + 1)
                    i++; retries = 0; lost = 0; fresh = true
                    continue
                }
                if (lineLost) {
                    if (++lost <= 2) { waitForLine(id); continue }   // همان روش، بدون جریمه
                    retries = 0      // شاید فقط سایت‌های آزمایش در دسترس نیستند؛ روش بعدی
                }
                lost = 0
                // روشی که وصل بوده یک بار دیگر امتحان می‌شود، بعد نوبت بعدی است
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
        val needed = identities(args)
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

    /** فایل‌های هویتی که این روش لازم دارد */
    private fun identities(args: String): List<File> {
        val flags = args.split(" ")
        return when {
            "--wg" in flags -> listOf("aether.toml")
            "--gool" in flags -> listOf("aether-masque.toml", "aether-masque-gool.toml")
            else -> listOf("aether-masque.toml")
        }.map { File(filesDir, it) }
    }

    private fun carriesUdp(args: String) = "--psiphon-only" !in args && "--tor-only" !in args && "--psiphon " !in args

    /** حافظه‌ی روش‌ها برای هر اینترنت و هر هدف جداست. */
    private fun key(network: String, ai: Boolean) = if (ai) "$network#ai" else network

    private fun timeoutFor(args: String) = when {
        "--tor-only" in args -> 330_000L
        "--psiphon" in args || "--handshake-via" in args -> 150_000L
        "--http2" in args -> 150_000L      // اسکن HTTP/2 گاهی بیش از ۹۰ ثانیه طول می‌کشد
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
                // --fragment مثل نسخه‌ی ۷ فقط برای HTTP/2؛ برای ثبت هویت، یک بار بدون آن و دفعه‌ی بعد با آن
                if ("--http2" in args || identities(args).any { !it.exists() } && regTries++ % 2 == 1) cmd += "--fragment"
                if ("--psiphon " in args) cmd += listOf("--psiphon-bind", "127.0.0.1:1821")
                // خروجی خارج فقط برای هوش مصنوعی لازم است؛ برای وب، خروجی WARP معمولاً ایران است و رد کردنش یعنی وصل نشدن
                else if (prefs.getBoolean("ai", false)) cmd += listOf("--exit-loc", "!IR")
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

    /** ۶۴ کیلوبایت واقعی از داخل تونل. اگر سرور اول رد کرد، دومی؛ اگر هر دو رد کردند تقصیر تونل نیست. */
    private fun bulk(): Boolean = sequenceOf(
        "https://speed.cloudflare.com/__down?bytes=65536",
        "https://cachefly.cachefly.net/10mb.test"
    ).map { bulkFrom(it) }.firstOrNull { it != null } ?: true

    private fun bulkFrom(url: String): Boolean? = try {
        val c = URL(url).openConnection(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))) as HttpsURLConnection
        c.connectTimeout = 8000; c.readTimeout = 8000
        try {
            if (c.responseCode != 200) null else c.inputStream.use { input ->
                val buffer = ByteArray(8192)
                var got = 0
                while (got < 65536) { val n = input.read(buffer); if (n < 0) break; got += n }
                if (got >= 65536) true else null
            }
        } finally { c.disconnect() }
    } catch (e: Exception) { false }

    /** سه آدرس هم‌زمان؛ اولین جواب کافی است و تونل مرده بعد از یک مهلت معلوم می‌شود. */
    private fun probe(limit: Int = 9000): Boolean {
        val to = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))
        val urls = listOf("https://www.gstatic.com/generate_204", "https://cp.cloudflare.com/generate_204",
            "https://www.youtube.com/generate_204")
        val answers = java.util.concurrent.LinkedBlockingQueue<Boolean>()
        urls.forEach { url -> thread {
            answers.put(runCatching {
                val c = URL(url).openConnection(to) as HttpsURLConnection
                c.connectTimeout = limit; c.readTimeout = limit   // خط کند را قطع حساب نکن
                try { c.responseCode == 204 } finally { c.disconnect() }
            }.getOrDefault(false))
        } }
        val end = System.currentTimeMillis() + limit * 2
        repeat(urls.size) {
            val ok = answers.poll(end - System.currentTimeMillis(), java.util.concurrent.TimeUnit.MILLISECONDS) ?: return false
            if (ok) return true
        }
        return false
    }

    /** false اگر حتی یکی از سرویس‌ها این کشور را صریحاً رد کند (403/451)؛ خطای شبکه رد حساب نمی‌شود. */
    private fun aiOpen(): Boolean = listOf("https://api.anthropic.com/v1/models", "https://api.openai.com/v1/models").none { url ->
        runCatching {
            val c = URL(url).openConnection(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))) as HttpsURLConnection
            c.connectTimeout = 9000; c.readTimeout = 9000
            try { c.responseCode in listOf(403, 451) } finally { c.disconnect() }
        }.getOrDefault(false)
    }

    @Synchronized
    private fun startTun(id: Int, udp: Boolean) {
        if (id != session) return
        if (tun == null) {
            val b = Builder().setSession("Aether EH").setMtu(8500)
                .addAddress("198.18.0.1", 32).addRoute("0.0.0.0", 0)
                .addAddress("fc00::1", 128).addRoute("::", 0)
                .addDnsServer("198.18.0.2")
                .addDisallowedApplication(packageName)
                .setMetered(false)      // وگرنه اندروید وای‌فای را هم حجمی حساب می‌کند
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
  udp: '${if (udp) "udp" else "tcp"}'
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
