package com.yifeplayte.gboardwetype.engine

/**
 * Official WeType client identity shared by the native engine, the wetap push
 * channel and the module's 4814 API client.
 *
 * Keep `WETYPE_APP_VER` in `jni_bridge.c` in sync with [APP_VER].
 */
object WeTypeProtocol {
    const val PROTOCOL = 402
    const val VERSION_NAME = "4.0.2"
    const val VERSION_CODE = 60201
    const val APP_VER = "$VERSION_NAME.$VERSION_CODE"
    const val SYSTEM_VERSION = "35"
    const val PACKAGE_TYPE = 3
    const val SCENE_API = 1
    const val SCENE_KEYBOARD = 2
}
