package com.gluform.app

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Moves finished local files to a place the user picked, and checks what arrived.
 * Android's picker creates an empty file before the app writes anything, so every path
 * that ends early must be reported. An empty file must never look like a saved design.
 */
internal object DocumentTransfer {
    enum class Result { VERIFIED, UNVERIFIED }

    const val EMPTY = "This file is empty (0 bytes), so there is no design in it. " +
        "Your current design is unchanged. Go back to where it was made and use Save as with a new name."

    fun send(source: File, write: () -> OutputStream?, read: () -> InputStream?): Result {
        // Check first. Opening the destination erases what it held.
        val size = source.length()
        if (!source.isFile || size <= 0L) throw IOException("Nothing was saved because the design file could not be prepared.")
        val output = write() ?: throw IOException("Could not write to that location.")
        val sent = output.use { o -> source.inputStream().use { it.copyTo(o) }.also { o.flush() } }
        if (sent != size) throw IOException("The file was not written completely. Save again with a new name.")
        val input = try { read() } catch (_: Exception) { null } ?: return Result.UNVERIFIED
        val same = try {
            input.buffered().use { copy -> source.inputStream().buffered().use { original -> matches(original,copy) } }
        } catch (_: IOException) { return Result.UNVERIFIED }
        if (!same) throw IOException("The saved file does not match your design. Save again with a new name.")
        return Result.VERIFIED
    }

    private fun matches(a: InputStream, b: InputStream): Boolean {
        while (true) {
            val x = a.read()
            if (x != b.read()) return false
            if (x == -1) return true
        }
    }

    /** Explains a file that cannot be a document before it reaches the engine. */
    fun problem(file: File): String? = if (file.length() == 0L) EMPTY else null
}

/** What to do when the system file picker returns. Kept in saved instance state, because
 * Android may end the app while the picker is open. */
internal data class PickerJob(val kind: String, val staged: String?, val label: String, val process: String) {
    fun pack() = arrayListOf(kind,staged.orEmpty(),label,process)
    companion object {
        const val OPEN = "open"
        const val INSERT = "insert"
        const val SAVE = "save"
        const val EXPORT = "export"
        fun unpack(values: List<String>?): PickerJob? = values?.takeIf { it.size == 4 && it[0] in setOf(OPEN,INSERT,SAVE,EXPORT) }
            ?.let { PickerJob(it[0],it[1].ifEmpty { null },it[2],it[3]) }
    }
}
