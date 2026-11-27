package android.system

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

object Os {
    fun rename(oldPath: String, newPath: String) {
        Files.move(Path.of(oldPath), Path.of(newPath), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
}
