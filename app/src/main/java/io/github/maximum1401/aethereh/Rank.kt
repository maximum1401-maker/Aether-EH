package io.github.maximum1401.aethereh

/** معیار انتخاب روش. بدون وابستگی به اندروید تا جدا آزمایش شود. */
object Rank {
    /** نتیجه‌ی یک روش در تست؛ fails = چند بار از ۵ تست اخیر روی همین اینترنت ناموفق یا ناپایدار بوده */
    class Trial(val name: String, val kb: Long, val ms: Long, val drops: Int, val fails: Int = 0)

    /**
     * ترتیب بعد از تست:
     * ۱) خروجی پذیرفته‌شده ۲) بی‌قطعی ۳) (هوش مصنوعی) خروجی‌های آلمان
     * ۴) دسته‌ی سرعت — اختلاف کمتر از ۳۰٪ با سریع‌ترین «برابر» است، چون سرعت لحظه‌ای نوسان دارد
     * ۵) سابقه‌ی ناموفق کمتر ۶) تک‌لایه پیش از Gool ۷) تأخیر کمتر ۸) سرعت بیشتر
     */
    fun sort(results: List<Trial>, refused: Set<String>, tier: (String) -> Int): List<Trial> {
        val top = results.filter { it.name !in refused && it.drops == 0 }.maxOfOrNull { it.kb }
            ?: results.maxOfOrNull { it.kb } ?: 0L
        fun speedClass(kb: Long) = when {
            kb < 0 -> 3
            kb * 10 >= top * 7 -> 0
            kb * 20 >= top * 7 -> 1
            else -> 2
        }
        return results.sortedWith(compareBy<Trial> { it.name in refused }
            .thenBy { it.drops > 0 }
            .thenBy { tier(it.name) }
            .thenBy { speedClass(it.kb) }
            .thenBy { it.fails }
            .thenBy { if (it.name.startsWith("Gool")) 1 else 0 }
            .thenBy { it.ms }
            .thenByDescending { it.kb })
    }

    /**
     * ترتیبی که «خودکار» امتحان می‌کند و فهرست صفحه هم نشان می‌دهد:
     * اول آنها که در تست کار کردند، بعد آنها که اخیراً قطع نشده‌اند.
     */
    fun order(names: List<String>, ranked: List<String>, shaky: (String) -> Boolean, tier: (String) -> Int): List<String> =
        names.sortedWith(compareBy<String> { it !in ranked }
            .thenBy { shaky(it) }
            .thenBy { tier(it) }
            .thenBy { n -> ranked.indexOf(n).let { if (it < 0) ranked.size else it } })

    /** «۱» کار کرد و پایدار بود، «۰» نه؛ فقط ۵ تای آخر می‌ماند */
    fun remember(history: String, good: Boolean) = (history + if (good) "1" else "0").takeLast(5)
    fun fails(history: String) = history.count { it == '0' }
}
