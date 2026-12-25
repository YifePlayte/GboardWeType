package io.github.yifeplayte.weboard.engine

import java.util.zip.ZipFile
import java.io.File

/** JNI entry points implemented by libgwt_engine.so. */
object NativeEngine {
    init {
        System.loadLibrary("gwt_engine")
    }

    external fun start(
        jniLib: String,
        dictDir: String,
        assetDir: String,
        workDir: String,
        uin: String,
        enableLog: Boolean,
    ): Boolean

    external fun command(line: String): String?

    /** Fire-and-forget command (no reply is read); must run under EngineDaemon's lock. */
    external fun send(line: String)

    /** Invoked from native when the engine asks the host to move a file to/from COS. */
    @JvmSynthetic
    fun cosTransfer(url: String, path: String, upload: Boolean, job: Int) {
        WeTypeCos.transfer(url, path, upload, job)
    }

    /** Installed by EngineDaemon; must only enqueue work (called on an engine thread). */
    @Volatile
    var eventListener: ((input: String, known: Boolean) -> Unit)? = null

    /** Installed by EngineDaemon; fired when a cloud association result arrives. */
    @Volatile
    var cloudEventListener: (() -> Unit)? = null

    /**
     * Host-equivalent of WeType Z0.a.u0 / androidx PaintCompat.hasGlyph:
     * checks the default Paint (textSize 40f) like WxImeEmojiUtil's display
     * check. Called synchronously from the engine daemon thread.
     */
    @JvmSynthetic
    fun hasGlyph(text: String): Boolean = runCatching {
        android.graphics.Paint().apply { textSize = 40f }.hasGlyph(text)
    }.getOrDefault(true)

    /** Invoked from native for every engine candidate callback event. */
    @JvmSynthetic
    fun onEngineEvent(input: String?, known: Boolean) {
        eventListener?.invoke(input ?: "", known)
    }

    /** Invoked from native when onCloudEngineResult delivers a new iterator. */
    @JvmSynthetic
    fun onCloudEngineEvent() {
        cloudEventListener?.invoke()
    }

    external fun stop()
}
