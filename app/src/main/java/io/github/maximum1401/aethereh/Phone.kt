package io.github.maximum1401.aethereh

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager

/** مدل گوشی و نوع اینترنت، برای گزارش و حافظه‌ی روش‌ها */
object Phone {
    // کد مدل سامسونگ (بدون حرف منطقه) به نام بازاری
    private val samsung = mapOf(
        "A105" to "A10", "A115" to "A11", "A125" to "A12", "A127" to "A12", "A135" to "A13", "A137" to "A13",
        "A145" to "A14", "A146" to "A14", "A155" to "A15", "A156" to "A15", "A165" to "A16", "A166" to "A16",
        "A205" to "A20", "A217" to "A21s", "A225" to "A22", "A226" to "A22", "A235" to "A23", "A236" to "A23",
        "A245" to "A24", "A255" to "A25", "A256" to "A25", "A305" to "A30", "A307" to "A30s", "A315" to "A31",
        "A325" to "A32", "A326" to "A32", "A336" to "A33", "A346" to "A34", "A356" to "A35", "A366" to "A36",
        "A505" to "A50", "A507" to "A50s", "A515" to "A51", "A516" to "A51", "A525" to "A52", "A526" to "A52",
        "A528" to "A52s", "A536" to "A53", "A546" to "A54", "A556" to "A55", "A566" to "A56",
        "A705" to "A70", "A715" to "A71", "A725" to "A72", "A736" to "A73",
        "G970" to "S10e", "G973" to "S10", "G975" to "S10+", "G980" to "S20", "G981" to "S20",
        "G991" to "S21", "G996" to "S21+", "G998" to "S21 Ultra", "S901" to "S22", "S906" to "S22+",
        "S908" to "S22 Ultra", "S911" to "S23", "S916" to "S23+", "S918" to "S23 Ultra", "S921" to "S24",
        "S926" to "S24+", "S928" to "S24 Ultra", "S931" to "S25", "S936" to "S25+", "S938" to "S25 Ultra")

    fun name(maker: String = Build.MANUFACTURER ?: "", model: String = Build.MODEL ?: ""): String {
        val friendly = if (model.startsWith("SM-") && model.length >= 7) samsung[model.substring(3, 7)] else null
        val brand = maker.replaceFirstChar { it.uppercase() }
        return (if (friendly != null) "$brand Galaxy $friendly ($model)" else "$brand $model").trim().replace("|", " ")
    }

    /** اپراتورهای موبایل از روی کد سیم‌کارت */
    fun carrier(code: String, fallback: String): String = when (code) {
        "43211" -> "همراه اول"
        "43235" -> "ایرانسل"
        "43220" -> "رایتل"
        else -> fallback.ifBlank { code.ifBlank { "نامشخص" } }.replace("|", " ")
    }

    /** شرکت اینترنت از روی شماره‌ی شبکه (ASN) */
    fun company(asn: Int, org: String): String = when (asn) {
        58224, 12880 -> "مخابرات"
        197207 -> "همراه اول"
        44244 -> "ایرانسل"
        57218 -> "رایتل"
        31549 -> "شاتل"
        43754 -> "آسیاتک"
        16322 -> "پارس‌آنلاین"
        56402 -> "های‌وب"
        50810 -> "مبین‌نت"
        25184 -> "افرانت"
        42337 -> "رسپینا"
        else -> org.ifBlank { "AS$asn" }.replace("|", " ").take(40)
    }

    val COMPANIES = listOf("مخابرات", "ایرانسل", "همراه اول", "آسیاتک", "شاتل", "رایتل", "پارس‌آنلاین",
        "های‌وب", "مبین‌نت", "دیگر")

    private fun caps(ctx: Context) = ctx.getSystemService(ConnectivityManager::class.java).let { cm ->
        cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
    }

    fun cellular(ctx: Context) = caps(ctx)?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
    fun wifi(ctx: Context) = caps(ctx)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true

    /** نشانه‌ی اینترنت فعلی (اپراتور یا وای‌فای)، یا null وقتی شبکه‌ای نیست. */
    fun netKey(ctx: Context): String? = runCatching {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val n = cm.activeNetwork ?: return null
        val caps = cm.getNetworkCapabilities(n) ?: return null
        when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "sim-" + sim(ctx).networkOperator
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

    // سیمِ دیتا، نه سیمِ پیش‌فرض تماس
    private fun sim(ctx: Context) = ctx.getSystemService(TelephonyManager::class.java)
        .createForSubscriptionId(SubscriptionManager.getDefaultDataSubscriptionId())

    private fun prefs(ctx: Context): SharedPreferences = ctx.getSharedPreferences("s", Context.MODE_PRIVATE)

    /** مثلاً «دیتا ایرانسل» یا «وای‌فای مخابرات»؛ انتخاب دستی کاربر مقدم است */
    fun internet(ctx: Context): String = runCatching {
        val manual = netKey(ctx)?.let { prefs(ctx).getString("isp@$it", null) }
        when {
            cellular(ctx) -> "دیتا " + (manual ?: sim(ctx).let { carrier(it.simOperator ?: "", it.simOperatorName ?: "") })
            wifi(ctx) -> "وای‌فای " + (manual ?: netKey(ctx)?.let { prefs(ctx).getString("ispAuto@$it", null) } ?: "(نامشخص)")
            else -> "شبکه‌ی دیگر"
        }
    }.getOrDefault("نامعلوم")

    fun choose(ctx: Context, company: String?) {
        val key = netKey(ctx) ?: return
        prefs(ctx).edit().apply { if (company == null) remove("isp@$key") else putString("isp@$key", company) }.apply()
    }

    private val asked = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** شرکت وای‌فای را یک بار برای هر مودم از سرور خودمان می‌پرسد (همیشه مستقیم، نه از تونل). */
    fun learn(ctx: Context, client: Didban) {
        runCatching {
            if (!wifi(ctx)) return
            val key = netKey(ctx) ?: return
            if (prefs(ctx).getString("ispAuto@$key", null) != null) return
            // پرسش ناموفق تا یک ساعت تکرار نشود
            if (System.currentTimeMillis() - (asked[key] ?: 0L) < 3600_000L) return
            asked[key] = System.currentTimeMillis()
            val (asn, org) = client.isp() ?: return
            // وسط درخواست شبکه عوض نشده باشد
            if (netKey(ctx) == key) prefs(ctx).edit().putString("ispAuto@$key", company(asn, org)).apply()
        }
    }
}
