package com.gluform.app

import java.io.InputStream
import java.io.OutputStream
import java.io.IOException

/** Keep native CAD files out of the mesh importer and bound the provider copy before decoding. */
internal object FusionInput {
    const val MAX_BYTES = 32L * 1024 * 1024

    fun isArchive(name: String) = name.substringAfterLast('.', "").lowercase() in setOf("f3d", "f3z")

    fun failedOpen(reason: String) =
        "Autosave paused. Use Save As and reopen the saved copy. " + reason.take(150)

    fun command(extension: String, insert: Boolean): String = when {
        !insert -> "doc.open"
        extension.lowercase() in setOf("step", "stp", "igs", "iges", "fcstd", "3dm", "f3d") -> "file.insert_step"
        else -> "file.insert_mesh"
    }

    fun copy(input: InputStream, output: OutputStream, limit: Long = MAX_BYTES) {
        val buffer = ByteArray(64 * 1024)
        var bytes = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            if (n == 0) throw IOException("Cannot read the selected Fusion file.")
            bytes += n
            if (bytes > limit) throw IOException("Fusion archive is over 32 MiB.")
            output.write(buffer, 0, n)
        }
        if (bytes == 0L) throw IOException("This Fusion file is empty.")
    }
}
