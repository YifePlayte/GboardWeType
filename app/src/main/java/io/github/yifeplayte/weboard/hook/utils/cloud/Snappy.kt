package io.github.yifeplayte.weboard.hook.utils.cloud

/**
 * Snappy raw-block decompressor.
 *
 * WeType's network layer (`libime_net.so`) compresses larger `/api_v2`
 * responses with Snappy and reports it in the `Kb-CompressionType` response
 * header; the body is then AES-encrypted as usual. The raw block format is a
 * varint with the uncompressed size followed by literal/copy tags.
 */
internal object Snappy {
    fun uncompress(input: ByteArray): ByteArray {
        var position = 0
        var declared = 0L
        var shift = 0
        while (position < input.size) {
            val byte = input[position++].toInt() and 0xFF
            declared = declared or ((byte and 0x7F).toLong() shl shift)
            if (byte and 0x80 == 0) break
            shift += 7
            require(shift <= 35) { "snappy: bad length" }
        }
        require(declared in 0..(1 shl 24)) { "snappy: bad length $declared" }

        val out = ByteArray(declared.toInt())
        var written = 0
        while (position < input.size) {
            val tag = input[position++].toInt() and 0xFF
            when (tag and 3) {
                0 -> {                                  // literal
                    var length = tag ushr 2
                    if (length < 60) {
                        length += 1
                    } else {
                        val extra = length - 59
                        require(position + extra <= input.size) { "snappy: truncated literal length" }
                        length = 0
                        for (i in 0 until extra) {
                            length = length or ((input[position + i].toInt() and 0xFF) shl (8 * i))
                        }
                        position += extra
                        length += 1
                    }
                    require(position + length <= input.size && written + length <= out.size) {
                        "snappy: truncated literal"
                    }
                    System.arraycopy(input, position, out, written, length)
                    position += length
                    written += length
                }

                1 -> {                                  // copy, 1-byte offset
                    require(position < input.size) { "snappy: truncated copy" }
                    val length = ((tag ushr 2) and 7) + 4
                    val offset = ((tag and 0xE0) shl 3) or (input[position].toInt() and 0xFF)
                    position += 1
                    written = copy(out, written, offset, length)
                }

                2 -> {                                  // copy, 2-byte offset
                    require(position + 2 <= input.size) { "snappy: truncated copy" }
                    val length = (tag ushr 2) + 1
                    val offset = (input[position].toInt() and 0xFF) or
                        ((input[position + 1].toInt() and 0xFF) shl 8)
                    position += 2
                    written = copy(out, written, offset, length)
                }

                else -> {                               // copy, 4-byte offset
                    require(position + 4 <= input.size) { "snappy: truncated copy" }
                    val length = (tag ushr 2) + 1
                    val offset = (input[position].toInt() and 0xFF) or
                        ((input[position + 1].toInt() and 0xFF) shl 8) or
                        ((input[position + 2].toInt() and 0xFF) shl 16) or
                        ((input[position + 3].toInt() and 0xFF) shl 24)
                    position += 4
                    written = copy(out, written, offset, length)
                }
            }
        }
        require(written == out.size) { "snappy: size mismatch $written != ${out.size}" }
        return out
    }

    private fun copy(out: ByteArray, written: Int, offset: Int, length: Int): Int {
        require(offset in 1..written && written + length <= out.size) { "snappy: bad copy" }
        var target = written
        for (i in 0 until length) {
            out[target] = out[target - offset]
            target++
        }
        return target
    }
}
