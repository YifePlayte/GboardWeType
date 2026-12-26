package io.github.yifeplayte.weboard.engine

import io.github.yifeplayte.weboard.hook.utils.cloud.Snappy
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets

/**
 * Read-only reader for the engine's persisted user-dictionary LevelDB.
 *
 * WeType 4.0.5 stores them in
 * `work/userdict/user_kv_encrypted_v1/words/import_<id>/` using `WXKVENC1`
 * encrypted LevelDB files; older engines use `work/userdict/v5/<timestamp>/`
 * plaintext LevelDB. Learned entries use keys `!v2u!<pinyin>` and the value is
 * a sequence of records: a 51-byte header (u16 word byte length at offset 1,
 * u32 last-update time in seconds at offset 7) followed by the UTF-8 word
 * bytes. This parser only reads files and never touches the engine.
 */
internal object UserDictStore {
    data class LearnedWord(val word: String, val pinyin: String, val seq: Long, val timestamp: Long)
    data class SyncInfo(
        val localMsgId: Long,
        val cloudMsgId: Long,
        val groupId: Long,
        val funcSwitch: Long,
        val lastPushOkTime: Long,
        val lastPullOkTime: Long,
    )
    data class Snapshot(
        val total: Int,
        val words: List<LearnedWord>,
        val syncInfo: SyncInfo? = null,
    )

    private const val PREFIX = "!v2u!"
    private const val SYNC_INFO_KEY = "!dcsc!CurrentInfoV3"
    private const val RECORD_HEADER_SIZE = 51
    private const val MAX_LISTED = 1000
    private val TABLE_MAGIC = 0xdb4775248b80fb57UL.toLong()

    private data class Entry(
        val seq: Long,
        val deleted: Boolean,
        val words: List<LearnedWord> = emptyList(),
    )

    private data class RawEntry(
        val key: ByteArray,
        val seq: Long,
        val put: Boolean,
        val value: ByteArray,
    )

    private fun snapshotSignature(dbDir: File): List<Triple<String, Long, Long>> =
        dbDir.listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in setOf("ldb", "sst", "log") }
            ?.map { Triple(it.name, it.length(), it.lastModified()) }
            ?.sortedBy { it.first }
            .orEmpty()

    private fun readSnapshotBytes(file: File): ByteArray? = runCatching {
        val length = file.length()
        if (length <= 0L || length > Int.MAX_VALUE) return null
        RandomAccessFile(file, "r").use { raf ->
            val bytes = ByteArray(length.toInt())
            raf.readFully(bytes)
            bytes
        }
    }.getOrNull()

    fun read(workDir: File, limit: Int = MAX_LISTED): Snapshot? {
        val root = File(workDir, "userdict")
        if (!root.isDirectory) return null
        val encryptedDir = findEncryptedDatabase(root)
        if (encryptedDir != null) {
            val snapshot = runCatching { readDatabase(encryptedDir, encrypted = true, limit) }.getOrNull()
            if (snapshot != null) return snapshot
        }
        val dbDir = findLatestDatabase(root)
        if (dbDir == null) return if (encryptedDir != null) null else Snapshot(0, emptyList())
        return readDatabase(dbDir, encrypted = false, limit)
    }

    private fun readDatabase(dbDir: File, encrypted: Boolean, limit: Int): Snapshot? {
        val keyMaterial = if (encrypted) UserDictCrypto.loadKey(dbDir) ?: return null else null
        var result: Snapshot? = null
        repeat(2) { attempt ->
            val before = snapshotSignature(dbDir)
            if (before.isEmpty()) return Snapshot(0, emptyList())
            val merged = HashMap<String, Entry>()
            var syncInfoSeq = -1L
            var syncInfoValue: ByteArray? = null
            var decryptFailed = false
            for ((name, _, _) in before) {
                val file = File(dbDir, name)
                val rawBytes = readSnapshotBytes(file) ?: continue
                val bytes = if (encrypted) {
                    UserDictCrypto.decryptFile(rawBytes, keyMaterial!!) ?: run {
                        decryptFailed = true
                        continue
                    }
                } else {
                    rawBytes
                }
                val entries = runCatching {
                    if (file.extension.equals("log", ignoreCase = true)) readLog(bytes)
                    else readTable(bytes)
                }.getOrNull() ?: continue
                for (entry in entries) {
                    if (entry.put && entry.key.contentEquals(SYNC_INFO_KEY.toByteArray(StandardCharsets.UTF_8))) {
                        if (entry.seq >= syncInfoSeq) {
                            syncInfoSeq = entry.seq
                            syncInfoValue = entry.value
                        }
                        continue
                    }
                    merge(merged, entry)
                }
            }
            if (decryptFailed) {
                if (attempt == 0 && snapshotSignature(dbDir) != before) return@repeat
                return null
            }
            val learned = merged.values
                .asSequence()
                .filter { !it.deleted }
                .flatMap { it.words.asSequence() }
                .filter { it.word.isNotBlank() }
                .sortedWith(
                    compareByDescending<LearnedWord> { it.timestamp }
                        .thenByDescending { it.seq }
                        .thenBy { it.word }
                )
                .toList()
            result = Snapshot(
                total = learned.size,
                words = learned.take(limit.coerceAtLeast(0)),
                syncInfo = syncInfoValue?.let(::parseSyncInfo),
            )
            if (attempt == 0 && snapshotSignature(dbDir) != before) return@repeat
            return result
        }
        return result
    }

    private fun findEncryptedDatabase(root: File): File? {
        val base = File(root, "user_kv_encrypted_v1/words")
        if (!base.isDirectory) return null
        val active = File(base, "active.conf")
            .takeIf { it.isFile }
            ?.let { runCatching { it.readText().trim() }.getOrNull() }
            ?.takeIf { it.isNotBlank() }
        if (active != null) {
            val activeDir = File(base, active)
            if (activeDir.isDirectory) return activeDir
        }
        return base.listFiles().orEmpty()
            .filter { it.isDirectory && it.name.startsWith("import_") }
            .maxWithOrNull(compareBy<File> { it.lastModified() }.thenBy { it.name })
    }

    private fun findLatestDatabase(root: File): File? {
        val candidates = ArrayList<File>()
        for (version in root.listFiles().orEmpty()) {
            if (!version.isDirectory || version.name.startsWith("user_kv_encrypted")) continue
            for (dir in version.listFiles().orEmpty()) {
                if (dir.isDirectory) candidates.add(dir)
            }
        }
        return candidates.maxWithOrNull(
            compareBy<File> { it.name.toLongOrNull() ?: 0L }
                .thenBy { it.lastModified() }
                .thenBy { it.name }
        )
    }

    private fun isTrackedKey(key: ByteArray): Boolean {
        if (key.contentEquals(SYNC_INFO_KEY.toByteArray(StandardCharsets.UTF_8))) return true
        if (key.size <= PREFIX.length) return false
        for (i in PREFIX.indices) {
            if ((key[i].toInt() and 0xFF) != PREFIX[i].code) return false
        }
        return true
    }

    private fun parseSyncInfo(value: ByteArray): SyncInfo? {
        if (value.size < 56) return null
        fun timeAt(offset: Int): Long {
            val time = leLong(value, offset)
            return if (time in 1_000_000_000_000L..4_000_000_000_000L) time else 0L
        }
        return SyncInfo(
            localMsgId = leLong(value, 8),
            cloudMsgId = leLong(value, 16),
            groupId = leLong(value, 24),
            funcSwitch = leLong(value, 32),
            lastPushOkTime = timeAt(40),
            lastPullOkTime = timeAt(48),
        )
    }

    private fun merge(entries: MutableMap<String, Entry>, raw: RawEntry) {
        val key = String(raw.key, StandardCharsets.UTF_8)
        if (!key.startsWith(PREFIX)) return
        val pinyin = key.substring(PREFIX.length)
        if (pinyin.isBlank()) return
        val existing = entries[key]
        if (existing == null || raw.seq >= existing.seq) {
            entries[key] = Entry(
                seq = raw.seq,
                deleted = !raw.put,
                words = if (raw.put) parseValue(pinyin, raw.value, raw.seq) else emptyList(),
            )
        }
    }

    private fun parseValue(pinyin: String, value: ByteArray, seq: Long): List<LearnedWord> {
        val out = ArrayList<LearnedWord>()
        var offset = 0
        while (offset + RECORD_HEADER_SIZE <= value.size) {
            val wordLength = leShort(value, offset + 1)
            if (wordLength <= 0 || offset + RECORD_HEADER_SIZE + wordLength > value.size) break
            val timestamp = leInt(value, offset + 7).toLong() and 0xFFFFFFFFL
            val word = String(value, offset + RECORD_HEADER_SIZE, wordLength, StandardCharsets.UTF_8)
            if (word.isNotBlank() && !word.contains('\uFFFD')) {
                out.add(LearnedWord(word, pinyin, seq, timestamp))
            }
            offset += RECORD_HEADER_SIZE + wordLength
        }
        return out
    }

    private fun readTable(data: ByteArray): List<RawEntry> {
        if (data.size < 48) return emptyList()
        if (leLong(data, data.size - 8) != TABLE_MAGIC) return emptyList()
        val footerStart = data.size - 48
        val metaHandle = readHandle(data, footerStart, data.size - 8) ?: return emptyList()
        val indexHandle = readHandle(data, metaHandle.next, data.size - 8) ?: return emptyList()
        val indexBody = readBlock(data, indexHandle.offset, indexHandle.size) ?: return emptyList()
        val indexEntries = parseBlock(indexBody)
        val out = ArrayList<RawEntry>()
        for ((_, value) in indexEntries) {
            val handle = readHandle(value, 0, value.size) ?: continue
            val body = readBlock(data, handle.offset, handle.size) ?: continue
            for ((internalKey, value) in parseBlock(body)) {
                if (internalKey.size <= 8) continue
                val tag = leLong(internalKey, internalKey.size - 8)
                val type = (tag and 0xFFL).toInt()
                if (type != 0 && type != 1) continue
                val key = internalKey.copyOfRange(0, internalKey.size - 8)
                if (!isTrackedKey(key)) continue
                out.add(
                    RawEntry(
                        key = key,
                        seq = tag ushr 8,
                        put = type == 1,
                        value = value,
                    )
                )
            }
        }
        return out
    }

    private data class Handle(val offset: Int, val size: Int, val next: Int)

    private fun readHandle(data: ByteArray, start: Int, limit: Int): Handle? {
        var position = start
        val offset = readVarint(data, position, limit) ?: return null
        position = offset.next
        val size = readVarint(data, position, limit) ?: return null
        if (offset.value < 0 || size.value < 0) return null
        if (offset.value + size.value > Int.MAX_VALUE) return null
        return Handle(offset.value.toInt(), size.value.toInt(), size.next)
    }

    private fun readBlock(data: ByteArray, offset: Int, size: Int): ByteArray? {
        if (offset < 0 || size <= 0 || offset + size > data.size) return null
        val compression = data[offset + size].toInt() and 0xFF
        val body = data.copyOfRange(offset, offset + size)
        return when (compression) {
            0 -> body
            1 -> runCatching { Snappy.uncompress(body) }.getOrNull()
            else -> null
        }
    }

    private fun parseBlock(block: ByteArray): List<Pair<ByteArray, ByteArray>> {
        if (block.size < 4) return emptyList()
        val restarts = leInt(block, block.size - 4)
        if (restarts < 0) return emptyList()
        val entriesEnd = block.size - 4 - restarts * 4
        if (entriesEnd < 0) return emptyList()
        val out = ArrayList<Pair<ByteArray, ByteArray>>()
        var position = 0
        var lastKey = ByteArray(0)
        while (position < entriesEnd) {
            val shared = readVarint(block, position, entriesEnd) ?: break
            position = shared.next
            val nonShared = readVarint(block, position, entriesEnd) ?: break
            position = nonShared.next
            val valueLength = readVarint(block, position, entriesEnd) ?: break
            position = valueLength.next
            if (shared.value < 0 || nonShared.value < 0 || valueLength.value < 0) break
            val sharedSize = shared.value.toInt()
            val nonSharedSize = nonShared.value.toInt()
            val valueSize = valueLength.value.toInt()
            if (sharedSize > lastKey.size) break
            if (position + nonSharedSize + valueSize > entriesEnd) break
            val key = ByteArray(sharedSize + nonSharedSize)
            System.arraycopy(lastKey, 0, key, 0, sharedSize)
            System.arraycopy(block, position, key, sharedSize, nonSharedSize)
            position += nonSharedSize
            val value = block.copyOfRange(position, position + valueSize)
            position += valueSize
            out.add(key to value)
            lastKey = key
        }
        return out
    }

    private fun readLog(data: ByteArray): List<RawEntry> {
        val out = ArrayList<RawEntry>()
        var position = 0
        var pending: ByteArrayOutputStream? = null
        while (position + 7 <= data.size) {
            val blockOffset = position % 32768
            if (blockOffset > 32768 - 7) {
                position += 32768 - blockOffset
                continue
            }
            val length = leShort(data, position + 4)
            val type = data[position + 6].toInt() and 0xFF
            if (type == 0) {
                position += 32768 - blockOffset
                continue
            }
            val payloadEnd = position + 7 + length
            if (payloadEnd > data.size) break
            val payload = data.copyOfRange(position + 7, payloadEnd)
            position = payloadEnd
            when (type) {
                1 -> parseBatch(payload, out)
                2 -> pending = ByteArrayOutputStream().also { it.write(payload) }
                3 -> pending?.write(payload)
                4 -> {
                    pending?.write(payload)
                    pending?.let { parseBatch(it.toByteArray(), out) }
                    pending = null
                }
            }
        }
        return out
    }

    private fun parseBatch(record: ByteArray, out: MutableList<RawEntry>) {
        if (record.size < 12) return
        val sequence = leLong(record, 0)
        val count = leInt(record, 8)
        if (count < 0) return
        var position = 12
        for (i in 0 until count) {
            if (position >= record.size) break
            val tag = record[position++].toInt() and 0xFF
            val keyLength = readVarint(record, position, record.size) ?: break
            position = keyLength.next
            if (keyLength.value < 0 || position + keyLength.value > record.size) break
            val keySize = keyLength.value.toInt()
            val key = record.copyOfRange(position, position + keySize)
            position += keySize
            if (tag == 1) {
                val valueLength = readVarint(record, position, record.size) ?: break
                position = valueLength.next
                if (valueLength.value < 0 || position + valueLength.value > record.size) break
                val valueSize = valueLength.value.toInt()
                val value = record.copyOfRange(position, position + valueSize)
                position += valueSize
                if (isTrackedKey(key)) {
                    out.add(RawEntry(key, sequence + i, put = true, value = value))
                }
            } else if (tag == 0) {
                if (isTrackedKey(key)) {
                    out.add(RawEntry(key, sequence + i, put = false, value = ByteArray(0)))
                }
            }
        }
    }

    private data class Varint(val value: Long, val next: Int)

    private fun readVarint(data: ByteArray, start: Int, limit: Int): Varint? {
        var position = start
        var value = 0L
        var shift = 0
        while (position < limit && shift <= 63) {
            val byte = data[position++].toInt() and 0xFF
            value = value or ((byte and 0x7F).toLong() shl shift)
            if (byte and 0x80 == 0) return Varint(value, position)
            shift += 7
        }
        return null
    }

    private fun leShort(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8)

    private fun leInt(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            ((data[offset + 2].toInt() and 0xFF) shl 16) or
            ((data[offset + 3].toInt() and 0xFF) shl 24)

    private fun leLong(data: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 0 until 8) {
            value = value or ((data[offset + i].toLong() and 0xFFL) shl (i * 8))
        }
        return value
    }
}
