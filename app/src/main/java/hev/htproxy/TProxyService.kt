package hev.htproxy

// نام پکیج و کلاس را تغییر ندهید؛ کتابخانه‌ی native همین را می‌جوید.
class TProxyService {
    companion object {
        init { System.loadLibrary("hev-socks5-tunnel") }
        @JvmStatic external fun TProxyStartService(config: String, fd: Int): Boolean
        @JvmStatic external fun TProxyStopService(): Boolean
        @JvmStatic external fun TProxyIsRunning(): Boolean
        @JvmStatic external fun TProxyGetStats(): LongArray
    }
}
