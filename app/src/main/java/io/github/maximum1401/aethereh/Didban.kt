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

        // شناسه‌ی دستگاه، نشانی‌های IPv4/IPv6 و رشته‌های بلند در گزارش نماند
        private val rules = listOf(
            Regex("""\b(device|ipv4|ipv6)=\S+""") to "$1=***",
            Regex("""(?<![\w.:])(?=[0-9a-fA-F:]*::|(?:[0-9a-fA-F]{1,4}:){4})[0-9a-fA-F]{0,4}(?::[0-9a-fA-F]{0,4}){2,7}""") to "x:x::x",
            Regex("""\b(?!127\.)(\d{1,3}\.){3}\d{1,3}\b""") to "x.x.x.x",
            Regex("""[A-Za-z0-9+/=_-]{32,}""") to "***")

        fun redact(line: String) = rules.fold(line) { text, (from, to) -> from.replace(text, to) }

        /** همه‌ی خط‌های گزارش، در بخش‌هایی که سرور می‌پذیرد. اگر از سقف بگذرد تازه‌ترین‌ها می‌مانند. */
        fun reports(header: String, lines: List<String>): List<String> {
            val head = redact(header).take(3000)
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

    private fun request(port: Int?, path: String, body: String?): Pair<Int, String> {
        if (port != null) return send(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port)), path, body)
        // مستقیم: اول با سلامِ TLS تکه‌تکه (برای عبور از فیلتر نام سرور)، اگر نشد ساده
        val url = URL(base)
        if (url.protocol == "https") {
            runCatching {
                Fragmenter(url.host, if (url.port > 0) url.port else 443).use { send(it.proxy, path, body) }
            }.onSuccess { return it }
        }
        return send(Proxy.NO_PROXY, path, body)
    }

    private fun send(proxy: Proxy, path: String, body: String?): Pair<Int, String> {
        val c = URL(base + path).openConnection(proxy) as HttpURLConnection
        c.connectTimeout = 10000; c.readTimeout = 15000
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

/**
 * واسطه‌ی کوچک روی خود گوشی برای یک اتصال: اولین بسته‌ی TLS (که نام سرور در آن است)
 * را به چند رکورد کوچک تقسیم می‌کند. محتوا همچنان رمز شده و گواهی سرور بررسی می‌شود.
 */
class Fragmenter(private val host: String, private val port: Int) : AutoCloseable {
    private val server = ServerSocket(0, 1, InetSocketAddress("127.0.0.1", 0).address)
    private val sockets = mutableListOf<Socket>()
    val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", server.localPort))

    init {
        server.soTimeout = 15000
        daemon { serve() }
    }

    private fun daemon(work: () -> Unit) {
        val t = Thread { runCatching(work); }
        t.isDaemon = true
        t.start()
    }

    private fun serve() {
        val near = server.accept().also { synchronized(sockets) { sockets.add(it) } }
        val input = near.getInputStream()
        // سرآیند CONNECT تا خط خالی
        var tail = 0
        var read = 0
        while (tail != 0x0d0a0d0a && read < 8192) {
            val b = input.read()
            if (b < 0) return
            tail = (tail shl 8) or b
            read++
        }
        val far = Socket()
        synchronized(sockets) { sockets.add(far) }
        try {
            far.tcpNoDelay = true
            far.connect(InetSocketAddress(host, port), 10000)
            far.soTimeout = 20000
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
