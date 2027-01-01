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
        @Volatile var testing = false
            private set
        @Volatile var current = ""      // روشی که همین حالا تست می‌شود
            private set
        private var worker: Thread? = null
        val logs = ArrayDeque<String>()
        fun log(s: String) = synchronized(logs) {
            // Psiphon برای هر بسته‌ی UDP این خط را می‌نویسد؛ بی‌ضرر است و گزارش را پر می‌کرد
            if ("SOCKS message field command was 0x05" in s) return@synchronized
            logs.addLast(SimpleDateFormat("HH:mm:ss ", Locale.US).format(Date()) + s)
            while (logs.size > 10000) logs.removeFirst()
        }
        // «یوتیوب و شبکه‌ها»: همه‌ی روش‌های عمومی. HTTP/2 روی خط مخابرات معمولاً وصل نمی‌شود
        val MODES = listOf(
            "MASQUE HTTP/3" to "--masque", "WireGuard" to "--wg",
            "MASQUE HTTP/2" to "--masque --http2", "Gool" to "--gool",
            "Gool GB" to "--gool --nat64 GB", "آلمان تک‌لایه" to "--masque --handshake-via DE")
        // «هوش مصنوعی»: فقط روش‌هایی که در آزمایش کاربر سایت‌های هوش مصنوعی را باز کردند.
        // «Psiphon آلمان» همان خروجی «وایرگارد + آلمان» است، روی خطی که وایرگارد ندارد
        val AI_MODES = listOf(
            "وایرگارد + آلمان" to "--wg --psiphon --psiphon-region DE",
            "Psiphon آلمان" to "--masque --psiphon --psiphon-region DE",
            "هلند تک‌لایه" to "--masque --handshake-via NL",
            "Gool FI" to "--gool --nat64 FI")

        /** دو خروجی آلمان Gemini را هم باز می‌کنند؛ پس اگر کار کنند جلوترند */
        fun tier(name: String) = if (name == "وایرگارد + آلمان" || name == "Psiphon آلمان") 0 else 1

        /** انتخاب دستی برای هر اینترنت و هر دکمه جداست؛ خالی یعنی خودکار */
        fun fixedKey(net: String) = "fixed@$net"

        /** علامت هر روش روی هر اینترنت و هر دکمه جدا نگه داشته می‌شود */
        fun markKey(name: String, net: String) = "mark_$name@$net"
        /** حافظه‌ی روش‌ها برای هر اینترنت و هر هدف جداست. */
        fun netFor(network: String, ai: Boolean) = if (ai) "$network#ai" else network

        /** ترتیبی که «خودکار» همین حالا دنبال می‌کند (اینترنت و هدف، نام روش‌ها) */
        @Volatile var plan = "" to emptyList<String>()
            private set

        /** هر ۶ ساعت یک پله از جریمه‌ی قدیمی بخشیده می‌شود. */
        fun penaltyOf(prefs: android.content.SharedPreferences, name: String, net: String): Int {
            val value = prefs.getInt("pen_$name@$net", 0)
            val age = System.currentTimeMillis() - prefs.getLong("penAt_$name@$net", 0)
            return (value - (age / (6 * 3600_000L)).coerceIn(0, 3).toInt()).coerceAtLeast(0)
        }

        private fun savedOf(prefs: android.content.SharedPreferences, key: String, net: String) =
            prefs.getString("$key@$net", null) ?: prefs.getString(key, "")!!

        /** روش‌هایی که در آخرین تست این اینترنت کار کردند؛ بدون تست، آخرین روش موفق */
        fun testedNames(prefs: android.content.SharedPreferences, net: String, ai: Boolean): List<String> {
            val names = (if (ai) AI_MODES else MODES).map { it.first }
            return savedOf(prefs, if (ai) "rankAi" else "rank", net).split("|").filter { it in names }
        }

        private fun rankedNames(prefs: android.content.SharedPreferences, net: String, ai: Boolean): List<String> {
            val names = (if (ai) AI_MODES else MODES).map { it.first }
            val tested = testedNames(prefs, net, ai)
            val last = savedOf(prefs, "last", net).takeIf { it in names && (!ai || tier(it) == 0) }
            return tested.ifEmpty { listOfNotNull(last) }
        }

        /** یک ترتیب مشترک برای اتصال خودکار و فهرست صفحه */
        fun tryOrder(prefs: android.content.SharedPreferences, net: String, ai: Boolean): List<String> {
            val main = Rank.order((if (ai) AI_MODES else MODES).map { it.first }, rankedNames(prefs, net, ai),
                { penaltyOf(prefs, it, net) > 0 || ai && prefs.getString(markKey(it, net), "") == "refused" },
                { if (ai) tier(it) else 0 })
            val spare = allModes(ai).map { it.first }.filter { n -> FALLBACKS.any { it.first == n } }
            // اگر سه روش WARP جواب نداد، یک بار Psiphon؛ نه بعد از ۹ دقیقه
            return if (ai) main + spare else main.take(3) + spare.take(1) + main.drop(3) + spare.drop(1)
        }

        // زاپاس‌ها از WARP رد نمی‌شوند؛ وقتی بقیه وصل نشدند به کار می‌آیند
        val FALLBACKS = listOf(
            "Psiphon مستقل" to "--psiphon-only",
            "Psiphon CDN" to "--psiphon-only --psiphon-mode cdn",
            "تور" to "--tor-only")

        /** همه‌ی روش‌های یک حالت؛ تور برای هوش مصنوعی به درد نمی‌خورد (سرویس‌ها می‌بندندش). */
        fun allModes(ai: Boolean) = if (ai) AI_MODES + FALLBACKS.dropLast(1) else MODES + FALLBACKS
    }

    private var core: Process? = null
    private val drops = java.util.concurrent.atomic.AtomicInteger()   // تونل‌های مرده از شروع هسته
    private val torn = Regex("tunnel (closed|ended)")
    private val noGateway = java.util.concurrent.atomic.AtomicInteger()
    private var fastUrl: String? = null      // سرور تست سرعتی که آخرین بار جواب داد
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
                if (intent.action == "next") skipNext = true
                // وسط تست، «روش بعدی» فقط همین روش را رد می‌کند و تست ادامه دارد
                // وسط تست، عوض کردن دکمه یا انتخاب روش تست را خراب نمی‌کند
                if (!testing) kick = true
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
        prefs.edit().remove("fixed").apply()     // انتخاب دستیِ نسخه‌ی آزمایشی قبلی، مشترک بین همه‌ی اینترنت‌ها بود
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
                try { testModes(id, ai) } catch (e: InterruptedException) { return@thread } finally { testing = false; current = "" }
                loop(id, ai)
            } else loop(id, ai)
        }
        return START_STICKY
    }

    /** تا وقتی این نشست زنده و وصل است: پیام‌های منتظر، علامت «متصل» و «توضیحات» */
    private fun didban(id: Int) = thread {
        val client = Didban(File(filesDir, "outbox"))
        var lastLearn = 0L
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
                    if (client.pending() > 0) log("ارسال به دیده‌بان ناموفق (کد ${client.lastCode}) ${client.trail}")
                    wait = if (client.pending() == 0) 60_000L else (wait * 2).coerceAtMost(1_800_000L)
                    nextSend = if (client.pending() == 0) 0 else System.currentTimeMillis() + wait
                }
                if (connected && prefs.getBoolean("count", true) && now - lastPing > 300_000) {
                    lastPing = now
                    client.ping(port, dailyId(prefs))
                }
                if (now - lastNote > 1_800_000) {
                    lastNote = now      // موفق یا ناموفق، تا نیم ساعت دیگر دوباره نه
                    val got = client.note(via)
                    got?.let { (text, updated) -> prefs.edit().putString("note", text).putLong("noteAt", updated).apply() }
                    if (got == null) log("توضیحات گرفته نشد" + if (via == null) " (مستقیم: ${client.trail})" else "")
                }
                if (now - lastLearn > 600_000) { lastLearn = now; Phone.learn(this, client) }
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

    private fun netKey(): String? = Phone.netKey(this)

    /** هسته آخرین سرور موفق را در یک فایل نگه می‌دارد؛ هر روش و هر اینترنت نسخه‌ی خودش را دارد. */
    private fun cacheName(args: String): String? = when {
        "--psiphon-only" in args || "--tor-only" in args -> null
        "--wg" in args.split(" ") -> "aether-lastconn.toml"
        else -> "aether-masque-lastconn.toml"
    }

    private fun stored(method: String, file: String) =
        File(filesDir, "lc/" + Integer.toHexString("$net|$method".hashCode()) + "-" + file)

    private fun recall(method: String, args: String) {
        val file = cacheName(args) ?: return
        runCatching { stored(method, file).takeIf { it.exists() }?.copyTo(File(filesDir, file), overwrite = true) }
    }

    private fun remember(method: String, args: String) {
        val file = cacheName(args) ?: return
        runCatching { File(filesDir, file).takeIf { it.exists() }?.copyTo(stored(method, file), overwrite = true) }
    }

    private fun saved(key: String): String {
        val prefs = getSharedPreferences("s", MODE_PRIVATE)
        return prefs.getString("$key@$net", null) ?: prefs.getString(key, "")!!
    }

    private fun ordered(ai: Boolean): List<Pair<String, String>> {
        val names = tryOrder(getSharedPreferences("s", MODE_PRIVATE), net, ai)
        plan = net to names
        val all = allModes(ai).associateBy { it.first }
        return names.mapNotNull { all[it] }
    }

    private fun penalty(name: String) = penaltyOf(getSharedPreferences("s", MODE_PRIVATE), name, net)

    private fun setPenalty(name: String, value: Int) =
        getSharedPreferences("s", MODE_PRIVATE).edit().putInt("pen_$name@$net", value.coerceIn(0, 3))
            .putLong("penAt_$name@$net", System.currentTimeMillis()).apply()

    /** سابقه‌ی پایداری هر روش روی هر اینترنت؛ در رتبه‌بندی تست بعدی هم دیده می‌شود */
    private fun history(name: String, good: Boolean): Int {
        val prefs = getSharedPreferences("s", MODE_PRIVATE)
        val value = Rank.remember(prefs.getString("hist_$name@$net", "")!!, good)
        prefs.edit().putString("hist_$name@$net", value).apply()
        return Rank.fails(value)
    }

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

    private fun testTimeout(args: String) = when {
        "--http2" in args -> 170_000L      // اسکن روی دیتا گاهی نزدیک دو دقیقه طول می‌کشد
        "--psiphon" in args || "--handshake-via" in args -> 120_000L
        else -> 90_000L
    }

    /** منتظر جواب از تونل؛ زمان پاسخ یا -1 */
    private fun await(id: Int, limit: Long): Long {
        val deadline = System.currentTimeMillis() + limit
        while (id == session && !kick && !skipNext && core?.isAlive == true && System.currentTimeMillis() < deadline) {
            Thread.sleep(2000)
            val from = System.currentTimeMillis()
            if (probe()) return System.currentTimeMillis() - from
        }
        return -1
    }

    /** هر روش را با اسکن تازه‌ی سرور وصل می‌کند و تأخیر، سرعت و پایداری را می‌سنجد. */
    private fun testModes(id: Int, ai: Boolean) {
        // روش‌های هر دو دکمه یک‌جا؛ اول دکمه‌ای که الان انتخاب است. برای هر اینترنت یک تست کافی است
        val modes = if (ai) AI_MODES + MODES else MODES + AI_MODES
        val line = netKey() ?: ""
        val aiNames = AI_MODES.map { it.first }.toSet()
        kick = false
        skipNext = false
        val results = mutableListOf<Rank.Trial>()
        val refused = mutableSetOf<String>()
        val table = mutableListOf<String>()
        var h3Blocked = false
        for ((n, mode) in modes.withIndex()) {
            if (id != session) return
            if (kick) break
            val (name, args) = mode
            val forAi = name in aiNames
            net = netFor(line, forAi)
            current = name
            show(id, "تست ${n + 1} از ${modes.size}: $name")
            log("--- تست $name ---")
            val started = System.currentTimeMillis()
            var trial: Rank.Trial? = null
            val h3 = "--http2" !in args && "--wg" !in args.split(" ")
            val limit = if (h3 && h3Blocked) 45_000L else testTimeout(args)
            try {
                port = portFor(args)
                startCore(id, args, quick = false, goalAi = forAi)
                var ms = await(id, limit)
                if (ms < 0 && id == session && !kick && !skipNext && !(h3 && h3Blocked) && lineUp() && registerViaPsiphon(id, args)) {
                    startCore(id, args, quick = false, goalAi = forAi)      // هویت ساخته شد؛ همین روش دوباره
                    ms = await(id, limit)
                }
                if (ms >= 0 && id == session) {
                    remember(name, args)
                    val kb = speed()
                    // حدود ۲۰ ثانیه زیر نظر: پایداری، و تأخیر واقعی بعد از گرم شدن تونل
                    show(id, "تست ${n + 1} از ${modes.size}: $name (بررسی پایداری)")
                    val (failedProbes, warm) = soak(id)
                    val history = history(name, failedProbes == 0 && drops.get() == 0)
                    trial = Rank.Trial(name, kb, if (warm > 0) warm else ms, maxOf(drops.get(), failedProbes), history)
                    mark(name, "ok|$kb")
                    results += trial
                    if (forAi && !aiOpen()) { refused += name; mark(name, "refused"); log("$name: سرویس‌های هوش مصنوعی این خروجی را نپذیرفتند") }
                    log("نتیجه $name: ${kbText(kb)}، ${trial.ms} ms" + if (trial.drops > 0) "، ${trial.drops} بار قطع" else "")
                } else if (!skipNext) {
                    log("$name وصل نشد")
                    if (id == session && !kick) { mark(name, "no"); history(name, false) }
                    if (h3 && noGateway.get() > 0) h3Blocked = true
                }
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                log("خطا: $e")
            } finally {
                stopCore(id)
            }
            val seconds = (System.currentTimeMillis() - started) / 1000
            val t = trial
            table += "$name: " + when {
                t != null -> "وصل | ${kbText(t.kb)} | ${t.ms} ms | قطعی ${t.drops}" + if (name in refused) " | هوش مصنوعی رد کرد" else ""
                skipNext -> "رد شد (دکمه‌ی روش بعدی)"
                else -> "وصل نشد"
            } + " | $seconds ثانیه"
            if (skipNext) { log("از $name گذشتیم"); skipNext = false }
        }
        if (id != session) return
        skipNext = false      // فشار دیرهنگام روی «روش بعدی» برنده را رد نکند
        val prefs = getSharedPreferences("s", MODE_PRIVATE)
        val heading = "آخرین تست (" + SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date()) + "، " + Phone.internet(this) + "):"
        fun keep(last: String?) = (listOf(heading) + table + listOfNotNull(last)).joinToString("\n").let {
            prefs.edit().putString("lastTest", it).putString("lastTest@" + netFor(line, false), it)
                .putString("lastTest@" + netFor(line, true), it).apply()
        }
        if (kick) { keep("تست ناتمام ماند"); log("اینترنت یا هدف عوض شد؛ تست ناتمام ماند و ذخیره نشد"); return }
        if (results.isEmpty()) { keep(null); log("هیچ روشی در تست وصل نشد"); return }
        // نتیجه‌ی تست تازه، جریمه‌های قدیمی را کنار می‌زند
        val passed = results.map { it.name }.toSet()
        val summary = mutableListOf<String>()
        for (goal in listOf(ai, !ai)) {
            val list = if (goal) AI_MODES else MODES
            net = netFor(line, goal)
            val names = list.map { it.first }.toSet()
            list.forEach { m -> setPenalty(m.first, if (m.first in passed && results.none { it.name == m.first && it.drops > 0 }) 0 else 1) }
            val best = Rank.sort(results.filter { it.name in names }, refused) { if (goal) tier(it) else 0 }
            val usable = best.filter { it.name !in refused }
            prefs.edit().putString((if (goal) "rankAi" else "rank") + "@$net", usable.joinToString("|") { it.name }).apply()
            if (best.isEmpty()) continue
            summary += (if (goal) "هوش مصنوعی: " else "یوتیوب و شبکه‌ها: ") +
                best.joinToString("، ") { "${it.name} (${kbText(it.kb)})" }
            usable.firstOrNull()?.let { prefs.edit().putString("last@$net", it.name).apply() }
        }
        net = netFor(line, ai)
        keep(summary.joinToString("\n"))
        summary.forEach { log("ترتیب — $it") }
        prefs.edit().remove(fixedKey(netFor(line, false))).remove(fixedKey(netFor(line, true))).apply()
    }

    /** چند بررسی پشت سر هم؛ (تعداد ناموفق، میانه‌ی زمان پاسخ) */
    private fun soak(id: Int): Pair<Int, Long> {
        var failures = 0
        val times = mutableListOf<Long>()
        for (n in 1..5) {
            if (id != session || kick || skipNext) break
            Thread.sleep(3000)
            val from = System.currentTimeMillis()
            if (probe(6000)) times += System.currentTimeMillis() - from else failures++
        }
        times.sort()
        return failures to if (times.isEmpty()) -1L else times[times.size / 2]
    }

    /** سرعت دانلود از داخل تونل، حداکثر ۲ مگابایت یا ۸ ثانیه (KB/s). اگر هیچ سرور تستی داده ندهد -1 یعنی «نامشخص». */
    private fun speed(): Long {
        val urls = listOf(
            "https://speed.cloudflare.com/__down?bytes=2000000",
            "https://cdn.jsdelivr.net/npm/typescript@5.4.5/lib/typescript.js",
            "https://cachefly.cachefly.net/10mb.test",
            "https://proof.ovh.net/files/10Mb.dat")
        for (url in urls.sortedBy { it != fastUrl }) {
            if (skipNext || kick) break
            val kb = speedFrom(url)
            if (kb >= 0) { fastUrl = url; return kb }
        }
        return -1
    }

    private fun kbText(kb: Long) = if (kb < 0) "سرعت اندازه‌گیری نشد" else "$kb KB/s"

    private fun speedFrom(url: String): Long {
        var got = 0L
        var from = 0L
        val host = URL(url).host
        runCatching {
            val c = URL(url).openConnection(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))) as HttpsURLConnection
            c.connectTimeout = 8000; c.readTimeout = 8000
            c.setRequestProperty("Accept-Encoding", "identity")     // حجم واقعی روی خط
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

    private fun loop(id: Int, ai: Boolean) {
        val prefs = getSharedPreferences("s", MODE_PRIVATE)
        var modes = emptyList<Pair<String, String>>()
        var fixed = modes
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
        var lastUpdateCheck = 0L
        if (Os.sysconf(OsConstants._SC_PAGESIZE) > 4096) log("هشدار: صفحه‌ی ۱۶ کیلوبایتی؛ Psiphon و تور شاید اجرا نشوند")
        while (id == session) {
            // هدف یا روش دستی وسط اتصال عوض شده؟
            val aiNow = prefs.getBoolean("ai", false)
            if (aiNow != ai) {
                ai = aiNow; chosen = null; skipNext = false
                log(if (ai) "هدف: هوش مصنوعی" else "هدف: یوتیوب و شبکه‌ها")
            }
            val now = netKey() ?: chosen ?: ""
            val picked = prefs.getString(fixedKey(netFor(now, ai)), "")
            val fixedNow = allModes(ai).filter { it.first == picked }
            if (now != chosen || fixedNow != fixed) {   // اولین بار، اینترنت یا انتخاب دستی عوض شده
                if (chosen != null && chosen != now) log("اینترنت عوض شد؛ حافظه‌ی همین شبکه به کار می‌رود")
                chosen = now; net = netFor(now, ai); fixed = fixedNow; skipNext = false
                val auto = ordered(ai)
                modes = fixed.ifEmpty { auto }
                known = saved("last")
                i = 0      // ترتیب همان است که در فهرست صفحه شماره خورده
                retries = 0; short = 0; failed = 0; dropped = ""
                hurry = true
            }
            val (name, args) = modes[i % modes.size]
            // تنها روشی که روی این اینترنت کار کرده: قطع شد هم سراغ روش‌هایی که وصل نمی‌شوند نرو
            val only = testedNames(prefs, net, ai) == listOf(name)
            try {
                kick = false
                port = portFor(args)
                val heavy = short >= 2 || failed >= modes.size
                show(id, "در حال اتصال: $name")
                log("روش: $name" + if (heavy) " (مبهم‌سازی سنگین‌تر)" else "")
                if (!fresh) recall(name, args)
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
                if (aiRefused) mark(name, "refused")
                if (ok && id == session) {
                    remember(name, args)
                    // اگر قبلاً سبز بوده، سرعت اندازه‌گیری‌شده‌اش بماند
                    if (!aiRefused && !prefs.getString(markKey(name, net), "")!!.startsWith("ok")) mark(name, "ok|-1")
                }
                if (ok && !skip && id == session) {
                    // زاپاسِ کند «آخرین روش موفق» نمی‌شود؛ دفعه‌ی بعد دوباره WARP اول است
                    // انتخاب دستی، حافظه‌ی «خودکار» را تغییر نمی‌دهد
                    if (fixed.isEmpty() && FALLBACKS.none { it.first == name }) prefs.edit().putString("last@$net", name).apply()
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
                        if (fixed.isEmpty() && !only && deaths.count { it > System.currentTimeMillis() - 120_000 } >= 2) {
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
                        else if (minutes < 5) { short++; if (fixed.isEmpty()) { setPenalty(name, penalty(name) + 1); history(name, false) } }
                        else short = 0
                    }
                    if (minutes >= 15) { setPenalty(name, 0); history(name, true) }
                    if (udp && !kick && !lineLost && id == session && (unstable || minutes < 5)) {
                        prefs.edit().putLong("noUdp@$net", System.currentTimeMillis()).apply()
                        log("برای پایداری، UDP روی این اینترنت تا یک روز بسته می‌شود")
                    }
                    // دو قطعی زود پشت سر هم، یا تونلی که مدام می‌میرد: روش بعدی
                    if (!kick && !lineLost && id == session) {
                        val again = minutes < 5 && dropped == name
                        dropped = if (minutes < 5) name else ""
                        if (fixed.isEmpty() && !only && (unstable || again)) {
                            log("$name ناپایدار است" + (if (unstable) " (تونل دو بار مرد)" else " (دو قطعی زود)") + "؛ روش بعدی")
                            // قطعی زیر ۵ دقیقه بالاتر جریمه شده است
                            if (minutes >= 5) { setPenalty(name, penalty(name) + 1); history(name, false) }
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
                        if (!quickTry && !kick) { failed++; if (fixed.isEmpty()) setPenalty(name, penalty(name) + 1) }
                    }
                    else lineLost = true
                }
                if (id != session) break   // نشست قدیمی به وضعیت نشست تازه دست نمی‌زند
                connected = false
                stopCore(id)
                if (skipNext) {
                    skipNext = false
                    log(if (fixed.isEmpty()) "رفتن به روش بعدی" else "روش دستی است؛ با سرور تازه")
                    if (fixed.isEmpty()) setPenalty(name, penalty(name) + 1)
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
        while (id == session && !kick && !skipNext && core?.isAlive == true && System.currentTimeMillis() < deadline) Thread.sleep(2000)
        stopCore(id)
        val made = needed.all { it.exists() }
        if ((kick || skipNext) && !made) registered -= kind      // با عوض شدن شبکه نیمه‌کاره ماند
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

    private fun mark(name: String, value: String) =
        getSharedPreferences("s", MODE_PRIVATE).edit().putString(markKey(name, net), value).apply()

    private fun timeoutFor(args: String) = when {
        "--tor-only" in args -> 330_000L
        "--psiphon" in args || "--handshake-via" in args -> 150_000L
        "--http2" in args -> 170_000L      // اسکن HTTP/2 گاهی بیش از ۹۰ ثانیه طول می‌کشد
        else -> 90_000L
    }

    private fun fail(id: Int, e: Exception) {
        if (id != session) return
        log("خطا: $e"); shutdown(); status = "خطا: ${e.message}"
    }

    @Synchronized
    private fun startCore(id: Int, args: String, quick: Boolean = true, heavy: Boolean = false, goalAi: Boolean? = null) {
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
                else if (goalAi ?: prefs.getBoolean("ai", false)) cmd += listOf("--exit-loc", "!IR")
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
        drops.set(0)
        noGateway.set(0)
        thread {
            runCatching {
                p.inputStream.bufferedReader().forEachLine {
                    log(it)
                    if (core === p && rebuilt.containsMatchIn(it)) deaths.add(System.currentTimeMillis())
                    if (core === p && torn.containsMatchIn(it)) drops.incrementAndGet()
                    if (core === p && "no usable MASQUE gateway" in it) noGateway.incrementAndGet()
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
