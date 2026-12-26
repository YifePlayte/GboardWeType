package io.github.yifeplayte.weboard.engine

/**
 * Official WeType client identity shared by the native engine, the wetap push
 * channel and the module's 4814 API client.
 *
 * The native harness receives these values through `WETYPE_APP_VER` /
 * `WETYPE_PACKAGE_TYPE` environment variables set before engine start; C code
 * intentionally has no duplicate version fallbacks.
 */
object WeTypeProtocol {
    const val PROTOCOL = 402
    const val VERSION_NAME = "4.0.5"
    const val VERSION_CODE = 60201
    const val APP_VER = "$VERSION_NAME.$VERSION_CODE"
    const val SYSTEM_VERSION = "35"
    const val PACKAGE_TYPE = 3
    const val SCENE_API = 1
    const val SCENE_KEYBOARD = 2

    /**
     * Clipboard text at or below this size is sent inline (`TextOri`); larger
     * text uses COS (`TextCos`). The official client reads this threshold from
     * `group_clipboard_upload_cos_min_size`, which is not present in the
     * 4814/34 group response we parse, so keep the observed 64 KiB value here.
     */
    const val CLIPBOARD_TEXT_COS_THRESHOLD_BYTES = 64 * 1024
}
