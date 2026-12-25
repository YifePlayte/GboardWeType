package io.github.yifeplayte.weboard.hook.utils

import java.io.File

/** Locates this module's APK from the current process memory map. */
object ModuleApk {
    fun locate(): File? = runCatching {
        File("/proc/self/maps").useLines { lines ->
            lines.firstOrNull {
                it.contains("io.github.yifeplayte.weboard") && it.endsWith("/base.apk")
            }?.substringAfterLast(' ')?.let(::File)
        }?.takeIf { it.isFile }
    }.getOrNull()
}
