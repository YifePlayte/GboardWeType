package com.yifeplayte.weboard.hook.hooks

import com.yifeplayte.weboard.hook.utils.Log
import com.yifeplayte.weboard.hook.utils.isHostPackage
import com.yifeplayte.weboard.utils.ClassScanner.scanObjectOf

abstract class BasePackage(val packageName: String) {
    private var isInit: Boolean = false
    open val hooks: List<BaseHook> by lazy {
        scanObjectOf<BaseHook>(javaClass.packageName + "." + javaClass.simpleName.lowercase())
    }

    fun init() {
        if (!isHostPackage(packageName)) return
        if (isInit) return
        runCatching {
            hooks.forEach { it.init() }
            isInit = true
            Log.lsposed("Inited package: ${this.javaClass.simpleName}")
        }.onFailure {
            Log.lsposedError("Failed init package: ${this.javaClass.simpleName}", it)
        }
    }
}
