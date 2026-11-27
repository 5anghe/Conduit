package android.content

import android.content.pm.PackageManager
import android.net.Uri
import java.io.File

class Context(val filesDir: File) {
    val contentResolver = ContentResolver()
    val packageManager = PackageManager()

    @Suppress("UNUSED_PARAMETER")
    fun <T> getSystemService(type: Class<T>): T? = null
}

class ContentResolver {
    val files = mutableMapOf<String, File>()

    fun openInputStream(uri: Uri) = files[uri.value]?.inputStream()

    fun openOutputStream(uri: Uri, mode: String) = files[uri.value]?.let {
        check(mode == "wt")
        it.outputStream()
    }
}
