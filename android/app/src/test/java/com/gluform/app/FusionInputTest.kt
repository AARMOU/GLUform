package com.gluform.app

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import org.junit.Assert.*
import org.junit.Test

class FusionInputTest {
    @Test fun largeUnknownSizeStreamIsBoundedAndReportsProgress() {
        fun stream(total: Long) = object : InputStream() {
            var left = total
            override fun read() = error("Use buffered reads")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (left == 0L) return -1
                val n = minOf(left, len.toLong()).toInt()
                left -= n
                return n
            }
        }
        val out = object : OutputStream() {
            var bytes = 0L
            override fun write(b: Int) = error("Use buffered writes")
            override fun write(b: ByteArray, off: Int, len: Int) {
                assertTrue(len <= 65536)
                bytes += len
            }
        }
        val large = 112 * FusionInput.MIB + 1
        val updates = mutableListOf<Long>()
        FusionInput.copy(stream(large), out) { updates.add(it) }
        assertEquals(large, out.bytes)
        assertEquals(112 * FusionInput.MIB, updates.last())
        assertTrue(updates.zipWithNext().all { it.first < it.second })
        assertEquals(256 * FusionInput.MIB, FusionInput.MAX_BYTES)
        out.bytes = 0
        FusionInput.copy(stream(FusionInput.MAX_BYTES), out)
        assertEquals(FusionInput.MAX_BYTES, out.bytes)
        out.bytes = 0
        val error = assertThrows(IOException::class.java) {
            FusionInput.copy(stream(FusionInput.MAX_BYTES + 1), out)
        }
        assertTrue(error.message.orEmpty().contains("256 MiB"))
        assertTrue(out.bytes <= FusionInput.MAX_BYTES)
    }

    @Test fun fusionRoutesToSolidImportAndProtectsSource() {
        for (ext in listOf("F3D", "F3d", "f3D", "f3d")) {
            assertTrue(FusionInput.isArchive("part.3.$ext"))
            assertEquals("doc.open", FusionInput.command(ext, false))
            assertEquals("file.insert_step", FusionInput.command(ext, true))
        }
        assertTrue(FusionInput.isArchive("design.f3z"))
        assertFalse(FusionInput.isArchive("part.f3d.sc"))
        assertEquals("file.insert_step", FusionInput.command("3dm", true))
        assertEquals("file.insert_mesh", FusionInput.command("stl", true))
    }

    @Test fun failedOpenShowsRecoveryAdviceEvenForLongEngineErrors() {
        val text = FusionInput.failedOpen("error".repeat(1000))
        assertTrue(text.startsWith("Autosave paused."))
        assertTrue(text.contains("Save As"))
        assertTrue(text.length < 250)
    }

    @Test fun archiveCopyChecksStreamLengthWithoutTrustingTheProvider() {
        val bytes = ByteArray(65537) { it.toByte() }
        val out = ByteArrayOutputStream()
        FusionInput.copy(bytes.inputStream(), out, bytes.size.toLong())
        assertArrayEquals(bytes, out.toByteArray())
        out.reset()
        assertThrows(IOException::class.java) { FusionInput.copy(bytes.inputStream(), out, 65536L) }
        assertTrue(out.size() <= 65536)
        assertThrows(IOException::class.java) { FusionInput.copy(ByteArray(0).inputStream(), out) }
    }
}
