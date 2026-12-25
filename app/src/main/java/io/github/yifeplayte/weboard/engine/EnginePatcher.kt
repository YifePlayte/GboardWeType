package io.github.yifeplayte.weboard.engine

import java.io.File
import java.io.RandomAccessFile

/**
 * Applies the two engine patches and DT_NEEDED rewrite to the user-imported
 * official APK after its libraries have been extracted into the guest
 * directory.
 */
object EnginePatcher {
    private const val RET = 0xD65F03C0.toInt()
    private const val STP_FP_LR = 0xA9BA7BFD.toInt()
    private const val NOP = 0xD503201F.toInt()

    fun patchLibraries(libDir: File, spec: EngineSpec) {
        val wxhld = File(libDir, "libwxhld.so")
        check(wxhld.isFile) { "engine missing: ${wxhld.absolutePath}" }
        patchScanSignature(wxhld, spec)
        patchFakeAppender(wxhld, spec)

        // The engine libraries are patched to resolve libandroi_.so (our shim)
        // instead of system libandroid.so. Already-patched libraries have no
        // libandroid.so string left, so this is a no-op for them.
        for (name in listOf("libwxhld_jni.so", "libandromeda.so")) {
            val file = File(libDir, name)
            if (file.isFile) replaceAndroidDependency(file)
        }
    }

    private fun readIntLE(raf: RandomAccessFile, offset: Int): Int {
        raf.seek(offset.toLong())
        return Integer.reverseBytes(raf.readInt())
    }

    private fun writeIntLE(raf: RandomAccessFile, offset: Int, value: Int) {
        raf.seek(offset.toLong())
        raf.writeInt(Integer.reverseBytes(value))
    }

    private fun patchScanSignature(file: File, spec: EngineSpec) {
        requireAligned(file, "scanSignature", spec.scanSignature)
        RandomAccessFile(file, "rw").use { raf ->
            check(spec.scanSignature.toLong() + 4 <= raf.length()) {
                "scan_signature offset out of range: 0x${Integer.toHexString(spec.scanSignature)}"
            }
            val current = readIntLE(raf, spec.scanSignature)
            if (current == RET) return
            check(current == STP_FP_LR) {
                "unexpected scan_signature instruction: 0x${Integer.toHexString(current)}"
            }
            writeIntLE(raf, spec.scanSignature, RET)
        }
    }

    private fun patchFakeAppender(file: File, spec: EngineSpec) {
        val cave = spec.cave
        val caveEnd = cave + 0x70
        val placeholder = cave + 0x40
        val nullPath = cave + 0x24
        requireAligned(file, "cave", cave)
        requireAligned(file, "fakeAppenderSite", spec.fakeAppenderSite)
        requireAligned(file, "fakeAppenderAfter", spec.fakeAppenderAfter)
        check(cave >= 0 && cave.toLong() + (caveEnd - cave) <= file.length()) {
            "cave offset out of range: 0x${Integer.toHexString(cave)}"
        }
        check(spec.fakeAppenderSite.toLong() + 12 <= file.length()) {
            "fakeAppenderSite out of range: 0x${Integer.toHexString(spec.fakeAppenderSite)}"
        }
        check(
            spec.fakeAppenderAfter > spec.fakeAppenderSite &&
                spec.fakeAppenderAfter.toLong() + 4 <= file.length()
        ) {
            "fakeAppenderAfter out of range: 0x${Integer.toHexString(spec.fakeAppenderAfter)}"
        }
        val instructions = intArrayOf(
            0xF9403900.toInt(),
            0xA9007C3F.toInt(),
            0x3D8003E0.toInt(),
            cbzEnc(cave + 0x0C, nullPath, 0),
            0xF9400008.toInt(),
            0xF9400D08.toInt(),
            0x910003E1.toInt(),
            0xD63F0100.toInt(),
            bEnc(cave + 0x20, spec.fakeAppenderAfter),
            0xF90007FF.toInt(),
            adrEnc(cave + 0x28, placeholder, 0),
            0x910003E1.toInt(),
            bEnc(cave + 0x30, spec.fakeAppenderAfter),
        )
        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(cave.toLong())
            raf.write(ByteArray(caveEnd - cave))
            for ((i, insn) in instructions.withIndex()) {
                writeIntLE(raf, cave + i * 4, insn)
            }
            writeIntLE(raf, spec.fakeAppenderSite, bEnc(spec.fakeAppenderSite, cave))
            writeIntLE(raf, spec.fakeAppenderSite + 4, NOP)
            writeIntLE(raf, spec.fakeAppenderSite + 8, NOP)
        }
    }

    private fun requireAligned(file: File, name: String, offset: Int) {
        check(offset >= 0 && offset and 3 == 0) {
            "$name offset is not 4-byte aligned: 0x${Integer.toHexString(offset)}"
        }
        check(offset.toLong() < file.length()) {
            "$name offset out of range: 0x${Integer.toHexString(offset)}"
        }
    }

    private fun replaceAndroidDependency(file: File) {
        val data = file.readBytes()
        val from = "libandroid.so\u0000".toByteArray(Charsets.US_ASCII)
        val to = "libandroi_.so\u0000".toByteArray(Charsets.US_ASCII)
        check(from.size == to.size)
        var changed = false
        for (i in 0..data.size - from.size) {
            var match = true
            for (j in from.indices) {
                if (data[i + j] != from[j]) { match = false; break }
            }
            if (match) {
                System.arraycopy(to, 0, data, i, to.size)
                changed = true
            }
        }
        if (changed) file.writeBytes(data)
    }

    private fun bEnc(pc: Int, target: Int): Int =
        0x14000000 or (((target - pc) shr 2) and 0x03FFFFFF)

    private fun cbzEnc(pc: Int, target: Int, rt: Int): Int =
        0xB4000000.toInt() or ((((target - pc) shr 2) and 0x7FFFF) shl 5) or rt

    private fun adrEnc(pc: Int, target: Int, rd: Int): Int {
        val imm21 = (target - pc) and 0x1FFFFF
        return 0x10000000 or ((imm21 and 3) shl 29) or ((imm21 shr 2) shl 5) or rd
    }
}
