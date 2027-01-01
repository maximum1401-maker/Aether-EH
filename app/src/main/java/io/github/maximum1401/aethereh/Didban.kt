package io.github.maximum1401.aethereh

import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URL

/**
 * ارتباط با «دیده‌بان». وقتی وصل است همه چیز از داخل تونل (SOCKS محلی) می‌رود (port).
 * وقتی وصل نیست (port خالی) «توضیحات» و گزارشی که کاربر خودش فرستاده مستقیم می‌روند،
 * تا مشکلِ وصل نشدن هم به سازنده برسد. علامت «متصل» هیچ‌وقت مستقیم فرستاده نمی‌شود.
 */
class Didban(private val outbox: File, private val base: String = SERVER) {
    companion object {
        const val SERVER = "https://didban.maximum1401.workers.dev"
        const val REPORT_MAX = 200_000
        const val FEEDBACK_MAX = 2000
        const val PARTS = 8             // گزارش کامل حداکثر در این چند بخش فرستاده می‌شود
        private const val KEPT = 2 * PARTS   // حداکثر پیام منتظر از هر نوع
        private var order = 0           // ترتیب پیام‌هایی که در یک هزارم ثانیه ساخته می‌شوند
        private val lock = Any()        // صفحه‌ی برنامه و سرویس یک صندوق دارند
        // نشانی‌های Cloudflare، برای وقتی که DNS اپراتور نشانی دروغ می‌دهد
        private val EDGES = listOf("188.114.96.3", "188.114.97.3", "104.21.48.1", "172.67.128.1")
        @Volatile private var good: String? = null      // آخرین نشانی مستقیمی که جواب داد

        // شناسه‌ی دستگاه، نشانی‌های IPv4/IPv6 و رشته‌های بلند در گزارش نماند
        private val rules = listOf(
            Regex("""\b(device|ipv4|ipv6)=\S+""") to "$1=***",
            Regex("""(?<![\w.:])(?=[0-9a-fA-F:]*::|(?:[0-9a-fA-F]{1,4}:){4})[0-9a-fA-F]{0,4}(?::[0-9a-fA-F]{0,4}){2,7}""") to "x:x::x",
            Regex("""\b(?!127\.)(\d{1,3}\.){3}\d{1,3}\b""") to "x.x.x.x",
            Regex("""[A-Za-z0-9+/=_-]{32,}""") to "***")

        fun redact(line: String) = rules.fold(line) { text, (from, to) -> from.replace(text, to) }

        /** همه‌ی خط‌های گزارش، در بخش‌هایی که سرور می‌پذیرد. اگر از سقف بگذرد تازه‌ترین‌ها می‌مانند. */
        fun reports(header: String, lines: List<String>): List<String> {
            val head = redact(header).take(6000)
            val room = REPORT_MAX - head.length - 40
            val parts = ArrayDeque<String>()
            val part = ArrayDeque<String>()
            var used = 0
            for (i in lines.indices.reversed()) {
                val line = redact(lines[i]).take(4000)
                if (used + line.length + 1 > room) {
                    parts.addFirst(part.joinToString("\n"))
                    part.clear(); used = 0
                    if (parts.size == PARTS) break
                }
                part.addFirst(line); used += line.length + 1
            }
            if (parts.size < PARTS) parts.addFirst(part.joinToString("\n"))
            return parts.mapIndexed { n, text -> "$head\nبخش ${n + 1} از ${parts.size}\n-----\n$text" }
        }
    }

    /** کد پاسخ آخرین ارسال ناموفق؛ صفر یعنی اصلاً به سرور نرسید */
    @Volatile var lastCode = 0
        private set

    /** علت نرسیدن در آخرین تلاش مستقیم؛ در گزارش می‌آید تا معلوم شود فیلتر از چه نوعی است */
    @Volatile var trail = ""
        private set

    private fun request(port: Int?, path: String, body: String?): Pair<Int, String> {
        if (port != null) return send(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port)), path, body)
        // مستقیم: سلامِ TLS تکه‌تکه (برای عبور از فیلتر نام سرور)، با DNS خط و بعد نشانی‌های ثابت؛ آخر هم ساده
        val url = URL(base)
        val failed = mutableListOf<String>()
        if (url.protocol == "https") {
            val pins = listOf<String?>(null) + if (url.host.endsWith(".workers.dev")) EDGES else emptyList()
            for (pin in pins.sortedBy { it != good }) {
                try {
                    val answer = Fragmenter(url.host, pin).use { f ->
                        try { send(f.proxy, path, body) } catch (e: Exception) { throw f.error ?: e }
                    }
                    good = pin; trail = ""
                    return answer
                } catch (e: Exception) {
                    failed += (pin ?: "DNS") + ": " + (if (e is Filtered) e.message else e.javaClass.simpleName)
                }
            }
        }
        try {
            return send(Proxy.NO_PROXY, path, body).also { trail = "" }
        } catch (e: Exception) {
            trail = (failed + ("ساده: " + e.javaClass.simpleName)).joinToString("، ")
            throw e
        }
    }

    /** شماره و نام شبکه‌ای که سرور ما را از آن می‌بیند؛ همیشه مستقیم */
    fun isp(): Pair<Int, String>? = runCatching {
        val (code, text) = request(null, "/isp", null)
        if (code != 200) null else JSONObject(text).let { it.getInt("asn") to it.optString("org") }
    }.getOrNull()

    private fun send(proxy: Proxy, path: String, body: String?): Pair<Int, String> {
        val c = URL(base + path).openConnection(proxy) as HttpURLConnection
        c.connectTimeout = 7000; c.readTimeout = 12000
        // اتصال باز نگه داشته نشود؛ مسیرِ درخواست بعدی ممکن است فرق کند
        c.setRequestProperty("Connection", "close")
        try {
            if (body != null) {
                val bytes = body.toByteArray(Charsets.UTF_8)
                c.requestMethod = "POST"; c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.setFixedLengthStreamingMode(bytes.size)
                c.outputStream.use { it.write(bytes) }
            }
            val code = c.responseCode
            val text = if (code == 200) c.inputStream.use { String(it.readBytes(), Charsets.UTF_8) } else ""
            return code to text
        } finally { c.disconnect() }
    }

    /** پیام را روی گوشی می‌گذارد؛ kind یکی از report یا feedback */
    fun queue(kind: String, text: String, version: String): Unit = synchronized(lock) {
        outbox.mkdirs()
        val body = JSONObject().put("text", text).put("version", version).toString()
        // اول بیرون از صندوق نوشته می‌شود تا فایل نیمه‌کاره فرستاده نشود
        val draft = File(outbox.absoluteFile.parentFile, "outbox.tmp")
        draft.writeText(body)
        check(draft.renameTo(File(outbox, "$kind-${System.currentTimeMillis()}${(1000 + order++ % 1000).toString().drop(1)}"))) { "نوشتن پیام ممکن نشد" }
        outbox.listFiles { f -> f.name.startsWith("$kind-") }!!.sortedBy { it.name }.dropLast(KEPT).forEach { it.delete() }
    }

    fun pending(): Int = outbox.listFiles()?.size ?: 0

    /** پیام‌های منتظر را می‌فرستد و تعداد ارسال‌شده‌ها را برمی‌گرداند. */
    fun flush(port: Int?): Int = synchronized(lock) {
        var sent = 0
        val stuck = mutableSetOf<String>()      // اگر گزارش گیر کرد، نظر پشت آن نماند (و برعکس)
        for (file in outbox.listFiles()?.sortedBy { it.name.substringAfter('-') } ?: emptyList<File>()) {
            val kind = file.name.substringBefore('-')
            if (kind in stuck) continue
            val code = runCatching { request(port, "/$kind", file.readText()).first }.getOrDefault(0)
            if (code == 200) { file.delete(); sent++ }
            else if (code == 400) file.delete()      // هیچ‌وقت پذیرفته نمی‌شود
            else { lastCode = code; stuck.add(kind); if (code == 0) break }
        }
        sent
    }

    /** تعداد پیام‌های منتظرِ یک نوع */
    fun pending(kind: String): Int = outbox.listFiles { f -> f.name.startsWith("$kind-") }?.size ?: 0

    fun ping(port: Int, id: String): Boolean =
        runCatching { request(port, "/ping", JSONObject().put("id", id).toString()).first == 200 }.getOrDefault(false)

    /** متن «توضیحات» و زمان آن، یا null اگر گرفته نشد */
    fun note(port: Int?): Pair<String, Long>? = runCatching {
        val (code, text) = request(port, "/note", null)
        if (code != 200) null else JSONObject(text).let { it.getString("text") to it.getLong("updated") }
    }.getOrNull()
}

/** DNS اپراتور نشانی داخلی (ساختگی) برگردانده است */
class Filtered(message: String) : java.io.IOException(message)

/**
 * واسطه‌ی کوچک روی خود گوشی: اولین بسته‌ی TLS (که نام سرور در آن است) را به چند رکورد
 * کوچک تقسیم می‌کند. محتوا همچنان رمز شده و گواهی سرور بررسی می‌شود.
 * اگر pin داده شود، برای pinHost به همان نشانی وصل می‌شود و از DNS نمی‌پرسد.
 */
class Fragmenter(private val pinHost: String = "", private val pin: String? = null) : AutoCloseable {
    private val server = ServerSocket(0, 8, InetSocketAddress("127.0.0.1", 0).address)
    private val sockets = mutableListOf<Socket>()
    val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", server.localPort))
    /** علت وصل نشدن به سرور اصلی */
    @Volatile var error: Exception? = null
        private set

    init {
        daemon {
            while (!server.isClosed) {
                val near = server.accept()
                synchronized(sockets) { sockets.add(near) }
                daemon { serve(near) }
            }
        }
    }

    private fun daemon(work: () -> Unit) {
        val t = Thread { runCatching(work) }
        t.isDaemon = true
        t.start()
    }

    private fun serve(near: Socket) {
        val input = near.getInputStream()
        // سرآیند CONNECT تا خط خالی
        val request = StringBuilder()
        while (!request.endsWith("\r\n\r\n") && request.length < 8192) {
            val b = input.read()
            if (b < 0) return
            request.append(b.toChar())
        }
        val target = request.split(" ").getOrNull(1) ?: return
        val host = target.substringBeforeLast(':')
        val port = target.substringAfterLast(':').toInt()
        val far = Socket()
        synchronized(sockets) { sockets.add(far) }
        try {
            far.tcpNoDelay = true
            try {
                val address = if (pin != null && host == pinHost) java.net.InetAddress.getByName(pin)
                else java.net.InetAddress.getByName(host).also {
                    val b = it.address
                    if (b.size == 4 && b[0].toInt() == 10) throw Filtered("نشانی ساختگی " + it.hostAddress)
                }
                far.connect(InetSocketAddress(address, port), 6000)
            } catch (e: Exception) { error = e; throw e }
            far.soTimeout = 30000
            near.getOutputStream().write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray())
            val output = far.getOutputStream()
            val head = ByteArray(5)
            fill(input, head)
            val length = (head[3].toInt() and 255 shl 8) or (head[4].toInt() and 255)
            if (head[0].toInt() == 22 && length in 1..16640) {
                val hello = ByteArray(length)
                fill(input, hello)
                var at = 0
                while (at < length) {
                    val n = minOf(8, length - at)      // کوتاه‌تر از «workers.dev»
                    output.write(byteArrayOf(head[0], head[1], head[2], (n shr 8).toByte(), n.toByte()) + hello.copyOfRange(at, at + n))
                    output.flush()
                    at += n
                    Thread.sleep(2)
                }
            } else output.write(head)
            daemon {
                try { far.getInputStream().copyTo(near.getOutputStream()) } finally { near.close() }
            }
            input.copyTo(output)
        } finally {
            far.close(); near.close()
        }
    }

    private fun fill(input: java.io.InputStream, buffer: ByteArray) {
        var got = 0
        while (got < buffer.size) {
            val n = input.read(buffer, got, buffer.size - got)
            if (n < 0) throw java.io.EOFException()
            got += n
        }
    }

    override fun close() {
        runCatching { server.close() }
        synchronized(sockets) { sockets.forEach { runCatching { it.close() } } }
    }
}
