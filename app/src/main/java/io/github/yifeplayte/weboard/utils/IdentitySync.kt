package io.github.yifeplayte.weboard.utils

import android.content.Context
import io.github.yifeplayte.weboard.engine.EngineImport
import io.github.yifeplayte.weboard.hook.utils.cloud.WeChatPairing
import io.github.yifeplayte.weboard.utils.SharedPreferences.mSP
import io.github.yifeplayte.weboard.utils.SharedPreferences.put
import org.json.JSONObject

/**
 * Keeps the module UI's remote preference and the Gboard process's guest
 * identity file on the same unified 4.0.5 identity.
 *
 * The Gboard process can read/write its own guest file while LSPosed remote
 * preferences are read-only there; the UI process writes remote prefs and
 * talks to Gboard through the broadcast bridge (no root). Runs on a background
 * thread.
 */
object IdentitySync {
    @Volatile
    var lastError: String = ""
        private set

    private fun protocol(json: String): Int = runCatching {
        JSONObject(json).optInt("protocol", 0)
    }.getOrDefault(0)

    @Synchronized
    fun sync(context: Context): String {
        lastError = ""
        val prefs = mSP ?: return ""
        val raw = prefs.getString(WeChatPairing.PREF_KEY, "").orEmpty()
        val guest = EngineImport.readGuestIdentity(context)
        val rawUnified = raw.isNotBlank() && protocol(raw) == WeChatPairing.PROTOCOL
        val guestUnified = !guest.isNullOrBlank() && protocol(guest) == WeChatPairing.PROTOCOL

        val resolved = when {
            guestUnified && (!rawUnified || guest != raw) -> {
                prefs.put(WeChatPairing.PREF_KEY, guest)
                guest.orEmpty()
            }
            rawUnified -> {
                if (guest != raw) {
                    EngineImport.writeGuestIdentity(context, raw)
                }
                raw
            }
            raw.isNotBlank() -> {
                val result = runCatching {
                    WeChatPairing.ensureUnifiedIdentity(raw, DeviceName.forPairing())
                }
                result.onFailure {
                    lastError = it.message ?: it.javaClass.simpleName
                }
                val migrated = result.getOrNull()
                if (!migrated.isNullOrBlank()) {
                    prefs.put(WeChatPairing.PREF_KEY, migrated)
                    EngineImport.writeGuestIdentity(context, migrated)
                    migrated
                } else {
                    raw
                }
            }
            guestUnified -> guest.orEmpty()
            else -> raw
        }
        return resolved
    }
}
