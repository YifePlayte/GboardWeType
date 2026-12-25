package io.github.yifeplayte.weboard.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

class EnginePatcherTest {
    @Test
    fun patchesScanSignatureCaveAndDependency() {
        val dir = Files.createTempDirectory("patcher").toFile()
        try {
            val wxhld = File(dir, "libwxhld.so")
            wxhld.writeBytes(ByteArray(0x200))
            RandomAccessFile(wxhld, "rw").use { raf ->
                writeIntLE(raf, 0x20, STP_FP_LR)
                writeIntLE(raf, 0x40, 0x11223344)
            }
            val jni = File(dir, "libwxhld_jni.so")
            jni.writeBytes("xx\u0000libandroid.so\u0000yy".toByteArray(Charsets.US_ASCII))

            EnginePatcher.patchLibraries(dir, spec())
            RandomAccessFile(wxhld, "r").use { raf ->
                assertEquals(RET, readIntLE(raf, 0x20))
                assertEquals(0xF9403900.toInt(), readIntLE(raf, 0x100))
                assertEquals(0x14000030, readIntLE(raf, 0x40))
                assertEquals(NOP, readIntLE(raf, 0x44))
                assertEquals(NOP, readIntLE(raf, 0x48))
            }
            val patched = String(jni.readBytes(), Charsets.US_ASCII)
            assertTrue(patched.contains("libandroi_.so\u0000"))
            assertFalse(patched.contains("libandroid.so\u0000"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun rejectsUnexpectedScanSignatureInstruction() {
        val dir = Files.createTempDirectory("patcher").toFile()
        try {
            val wxhld = File(dir, "libwxhld.so")
            wxhld.writeBytes(ByteArray(0x200))
            RandomAccessFile(wxhld, "rw").use { raf ->
                writeIntLE(raf, 0x20, 0x11223344)
            }
            assertThrows(IllegalStateException::class.java) {
                EnginePatcher.patchLibraries(dir, spec())
            }
            RandomAccessFile(wxhld, "r").use { raf ->
                assertEquals(0x11223344, readIntLE(raf, 0x20))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun rejectsOutOfRangeOffsets() {
        val dir = Files.createTempDirectory("patcher").toFile()
        try {
            File(dir, "libwxhld.so").writeBytes(ByteArray(0x80))
            val bad = spec().copy(cave = 0x100)
            assertThrows(IllegalStateException::class.java) {
                EnginePatcher.patchLibraries(dir, bad)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun spec() = EngineSpec(
        version = "test",
        sha256 = "test",
        scanSignature = 0x20,
        fakeAppenderSite = 0x40,
        fakeAppenderAfter = 0x50,
        cave = 0x100,
    )

    private fun readIntLE(raf: RandomAccessFile, offset: Int): Int {
        raf.seek(offset.toLong())
        return Integer.reverseBytes(raf.readInt())
    }

    private fun writeIntLE(raf: RandomAccessFile, offset: Int, value: Int) {
        raf.seek(offset.toLong())
        raf.writeInt(Integer.reverseBytes(value))
    }

    private companion object {
        const val RET = 0xD65F03C0.toInt()
        const val STP_FP_LR = 0xA9BA7BFD.toInt()
        const val NOP = 0xD503201F.toInt()
    }
}
