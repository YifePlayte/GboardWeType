package io.github.yifeplayte.weboard.hook.hooks

import io.github.yifeplayte.weboard.hook.utils.Log
import io.github.yifeplayte.weboard.hook.utils.XSharedPreferences.getBoolean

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
