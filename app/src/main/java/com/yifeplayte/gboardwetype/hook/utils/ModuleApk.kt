package com.yifeplayte.gboardwetype.hook.utils

import java.io.File

/** Locates this module's APK from the current process memory map. */
object ModuleApk {
    fun locate(): File? = runCatching {
        File("/proc/self/maps").useLines { lines ->
            lines.firstOrNull {
                it.contains("com.yifeplayte.gboardwetype") && it.endsWith("/base.apk")
            }?.substringAfterLast(' ')?.let(::File)
        }?.takeIf { it.isFile }
    }.getOrNull()
}
