package com.yifeplayte.gboardwetype.utils

import com.yifeplayte.gboardwetype.engine.EngineImport
import com.yifeplayte.gboardwetype.hook.utils.cloud.WeChatPairing
import com.yifeplayte.gboardwetype.utils.SharedPreferences.mSP
import com.yifeplayte.gboardwetype.utils.SharedPreferences.put
import org.json.JSONObject

/**
 * Keeps the module UI's remote preference and the Gboard process's guest
 * identity file on the same unified 4.0.2 identity.
 *
 * The Gboard process can read/write its own guest file but LSPosed remote
 * preferences are read-only there; the UI process can write remote prefs and
 * (through root) read the guest file. Runs on a background thread.
 */
object IdentitySync {
    @Volatile
    var lastError: String = ""
        private set

    private fun protocol(json: String): Int = runCatching {
        JSONObject(json).optInt("protocol", 0)
    }.getOrDefault(0)

    @Synchronized
    fun sync(): String {
        lastError = ""
        val prefs = mSP ?: return ""
        val raw = prefs.getString(WeChatPairing.PREF_KEY, "").orEmpty()
        val guest = EngineImport.readGuestIdentity()
        val rawUnified = raw.isNotBlank() && protocol(raw) == WeChatPairing.PROTOCOL
        val guestUnified = !guest.isNullOrBlank() && protocol(guest) == WeChatPairing.PROTOCOL

        val resolved = when {
            guestUnified && (!rawUnified || guest != raw) -> {
                prefs.put(WeChatPairing.PREF_KEY, guest)
                guest.orEmpty()
            }
            rawUnified -> {
                if (guest != raw) {
                    EngineImport.writeGuestIdentity(raw).onFailure {
                        lastError = it.message ?: it.javaClass.simpleName
                    }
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
                    EngineImport.writeGuestIdentity(migrated).onFailure {
                        lastError = it.message ?: it.javaClass.simpleName
                    }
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
