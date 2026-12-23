package com.yifeplayte.gboardwetype.hook.utils

import io.github.lingqiqi5211.ezhooktool.xposed.EzXposed

const val SYSTEM_SERVER_PACKAGE_NAME = "system"

fun isHostPackage(packageName: String): Boolean =
    if (packageName == SYSTEM_SERVER_PACKAGE_NAME) EzXposed.isSystemServer
    else EzXposed.packageName == packageName
