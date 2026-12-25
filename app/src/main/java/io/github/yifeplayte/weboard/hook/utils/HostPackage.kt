package io.github.yifeplayte.weboard.hook.utils

import io.github.lingqiqi5211.ezhooktool.xposed.EzXposed

const val SYSTEM_SERVER_PACKAGE_NAME = "system"

fun isHostPackage(packageName: String): Boolean = EzXposed.packageName == packageName
