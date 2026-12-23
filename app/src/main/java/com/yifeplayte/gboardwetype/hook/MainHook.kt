package com.yifeplayte.gboardwetype.hook

import com.yifeplayte.gboardwetype.hook.hooks.BasePackage
import com.yifeplayte.gboardwetype.hook.utils.Log
import com.yifeplayte.gboardwetype.utils.ClassScanner.scanObjectOf
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import io.github.lingqiqi5211.ezhooktool.core.EzReflect
import io.github.lingqiqi5211.ezhooktool.xposed.EzXposed

private val packagesHooked by lazy {
    scanObjectOf<BasePackage>("com.yifeplayte.gboardwetype.hook.hooks.singlepackage")
}

val PACKAGE_NAME_HOOKED: Set<String>
    get() = packagesHooked.map { it.packageName }.toSet()

class MainHook : XposedModule() {
    override fun onModuleLoaded(param: ModuleLoadedParam) {
        EzReflect.logger = Log
        EzXposed.initOnModuleLoaded(this, param)
        EzXposed.onTargetReady { installHooks() }
    }

    override fun onPackageLoaded(param: PackageLoadedParam) {
        if (!param.isFirstPackage || param.packageName !in PACKAGE_NAME_HOOKED) return
        EzXposed.initOnPackageLoaded(param)
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (!param.isFirstPackage || param.packageName !in PACKAGE_NAME_HOOKED) return
        EzXposed.initOnPackageReady(param)
    }

    private fun installHooks() {
        packagesHooked.forEach { it.init() }
    }
}
