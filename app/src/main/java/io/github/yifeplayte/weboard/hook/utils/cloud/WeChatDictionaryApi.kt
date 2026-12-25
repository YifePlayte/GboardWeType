package io.github.yifeplayte.weboard.hook.utils.cloud

import io.github.yifeplayte.weboard.R
import io.github.yifeplayte.weboard.hook.utils.cloud.WeChatPairing.ApiException
import io.github.yifeplayte.weboard.hook.utils.cloud.WeChatPairing.UserWord
import io.github.yifeplayte.weboard.hook.utils.cloud.WeChatPairing.UserWordSource
import io.github.yifeplayte.weboard.hook.utils.cloud.WeChatPairing.UserWords

/** Personal-dictionary 4814 API operations. */
internal object WeChatDictionaryApi {
    /** `SyncUserWord` (4814/94): the personal dictionary as the official app shows it. */
    fun fetchUserWords(identityJson: String, deviceName: String): UserWords {
        val identity = WeChatPairing.identity(identityJson, deviceName)
        val response = WeChatPairing.api(
            uin = identity.uin,
            key = identity.sharedKey,
            subCommand = 94,
            body = ByteArray(0),
            deviceInfo = identity.deviceInfo,
            stamp = identity.stamp(),
            task = 1,
        )
        val fields = WeChatCodec.fields(response)
        val err = WeChatCodec.intField(fields, 1)
        if (err != 0) throw ApiException(err, WeChatPairing.mapError(err, WeChatPairing.text(R.string.wechat_error_fetch_words, "Failed to fetch personal dictionary")))
        fun parse(list: List<ByteArray>?, source: WeChatPairing.UserWordSource): List<UserWord> =
            list.orEmpty().mapNotNull { bytes ->
                val entry = WeChatCodec.fields(bytes)
                val word = WeChatCodec.stringField(entry, 1).trim()
                if (word.isEmpty()) return@mapNotNull null
                UserWord(
                    word = word,
                    freq = WeChatCodec.intField(entry, 3),
                    firstAddTs = WeChatCodec.longField(entry, 7),
                    source = source,
                )
            }
        val seen = HashSet<String>()
        val words = (parse(fields[2], WeChatPairing.UserWordSource.MANUAL) +
            parse(fields[3], WeChatPairing.UserWordSource.AUTO))
            .filter { seen.add(it.word) }
            .sortedByDescending { wordTime(it.firstAddTs) }
        val capacity = WeChatCodec.intField(fields, 4).takeIf { it > 0 } ?: WeChatPairing.DEFAULT_USER_WORD_CAPACITY
        return UserWords(words = words, capacity = capacity)
    }

    /** `AddUserWord` (4814/92): add a manually created word. */
    fun addUserWord(identityJson: String, deviceName: String, word: String) {
        val value = word.trim()
        require(value.isNotEmpty()) { WeChatPairing.text(R.string.wechat_error_word_empty, "Word cannot be empty") }
        val identity = WeChatPairing.identity(identityJson, deviceName)
        val request = WeChatCodec.blob(1, value.toByteArray(Charsets.UTF_8))
        val response = WeChatPairing.api(
            uin = identity.uin,
            key = identity.sharedKey,
            subCommand = 92,
            body = request,
            deviceInfo = identity.deviceInfo,
            stamp = identity.stamp(),
            task = 1,
        )
        val err = WeChatCodec.intField(WeChatCodec.fields(response), 1)
        if (err != 0) throw ApiException(err, WeChatPairing.mapError(err, WeChatPairing.text(R.string.wechat_error_add_word, "Failed to add word")))
    }

    /** `DelUserWord` (4814/93): delete a personal-dictionary entry. */
    fun deleteUserWord(identityJson: String, deviceName: String, word: String) {
        val value = word.trim()
        require(value.isNotEmpty()) { WeChatPairing.text(R.string.wechat_error_word_empty, "Word cannot be empty") }
        val identity = WeChatPairing.identity(identityJson, deviceName)
        val request = WeChatCodec.blob(1, value.toByteArray(Charsets.UTF_8))
        val response = WeChatPairing.api(
            uin = identity.uin,
            key = identity.sharedKey,
            subCommand = 93,
            body = request,
            deviceInfo = identity.deviceInfo,
            stamp = identity.stamp(),
            task = 1,
        )
        val err = WeChatCodec.intField(WeChatCodec.fields(response), 1)
        if (err != 0) throw ApiException(err, WeChatPairing.mapError(err, WeChatPairing.text(R.string.wechat_error_delete_word, "Failed to delete word")))
    }

    /** `UpdateUserWord` (4814/99): rename an existing entry. */
    fun updateUserWord(
        identityJson: String,
        deviceName: String,
        oldWord: String,
        newWord: String,
    ) {
        val oldValue = oldWord.trim()
        val newValue = newWord.trim()
        require(oldValue.isNotEmpty() && newValue.isNotEmpty()) {
            WeChatPairing.text(R.string.wechat_error_word_empty, "Word cannot be empty")
        }
        val identity = WeChatPairing.identity(identityJson, deviceName)
        val request = WeChatCodec.concat(
            WeChatCodec.blob(1, oldValue.toByteArray(Charsets.UTF_8)),
            WeChatCodec.blob(2, newValue.toByteArray(Charsets.UTF_8)),
        )
        val response = WeChatPairing.api(
            uin = identity.uin,
            key = identity.sharedKey,
            subCommand = 99,
            body = request,
            deviceInfo = identity.deviceInfo,
            stamp = identity.stamp(),
            task = 1,
        )
        val err = WeChatCodec.intField(WeChatCodec.fields(response), 1)
        if (err != 0) throw ApiException(err, WeChatPairing.mapError(err, WeChatPairing.text(R.string.wechat_error_update_word, "Failed to update word")))
    }

    private fun wordTime(ts: Long): Long =
        if (ts in 1 until 100_000_000_000L) ts * 1000L else ts

}
