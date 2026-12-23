package com.yifeplayte.gboardwetype.hook.hooks

import com.yifeplayte.gboardwetype.hook.utils.Log
import com.yifeplayte.gboardwetype.hook.utils.XSharedPreferences.getBoolean

abstract class BaseHook {
    private var isInit: Boolean = false
    abstract val key: String
    abstract fun hook()
    open val isEnabled get() = getBoolean(key, false)

    fun init() {
        if (isInit) return
        if (isEnabled) runCatching {
            hook()
            isInit = true
            Log.lsposed("Inited hook: ${this.javaClass.simpleName}")
        }.onFailure {
            Log.lsposedError("Failed init hook: ${this.javaClass.simpleName}", it)
        }
    }
}
