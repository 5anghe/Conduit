package android.content.pm

class PackageManager {
    class NameNotFoundException : Exception()

    @Suppress("UNUSED_PARAMETER")
    fun getApplicationInfo(packageName: String, flags: Int) = Unit
}
