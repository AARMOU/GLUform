package com.gluform.app

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DocumentTransferTest {
    @get:Rule val folder = TemporaryFolder()
    private fun design(text: String = "{\"name\":\"tube\"}".repeat(5000)) = folder.newFile().apply { writeText(text) }

    @Test fun aSavedDesignIsReadBackAndCompared() {
        val source = design()
        val target = ByteArrayOutputStream()
        assertEquals(DocumentTransfer.Result.VERIFIED,
            DocumentTransfer.send(source,{ target },{ ByteArrayInputStream(target.toByteArray()) }))
        assertArrayEquals(source.readBytes(),target.toByteArray())
        assertEquals(DocumentTransfer.Result.UNVERIFIED,DocumentTransfer.send(source,{ ByteArrayOutputStream() },{ null }))
        assertEquals(DocumentTransfer.Result.UNVERIFIED,DocumentTransfer.send(source,{ ByteArrayOutputStream() },{ throw SecurityException() }))
    }

    @Test fun aMissingOrEmptySourceNeverErasesTheDestination() {
        for (source in listOf(design(""),File(folder.root,"missing.sc"))) {
            var opened = false
            assertThrows(IOException::class.java) { DocumentTransfer.send(source,{ opened = true; ByteArrayOutputStream() },{ null }) }
            assertFalse(opened)
        }
    }

    @Test fun emptyShortChangedAndFailedWritesAreNeverReportedAsSaved() {
        val source = design()
        val whole = source.readBytes()
        val changed = whole.clone().also { it[it.size/2] = 0 }
        for (stored in listOf(ByteArray(0),whole.copyOf(whole.size-1),whole + 1,changed)) {
            assertThrows(IOException::class.java) { DocumentTransfer.send(source,{ ByteArrayOutputStream() },{ ByteArrayInputStream(stored) }) }
        }
        val full = object : OutputStream() { override fun write(b: Int) { throw IOException("No space left") } }
        assertThrows(IOException::class.java) { DocumentTransfer.send(source,{ full },{ ByteArrayInputStream(whole) }) }
        assertThrows(IOException::class.java) { DocumentTransfer.send(source,{ null },{ ByteArrayInputStream(whole) }) }
    }

    @Test fun anEmptyFileIsExplainedBeforeTheEngineSeesIt() {
        assertTrue(DocumentTransfer.problem(design(""))!!.contains("0 bytes"))
        assertNull(DocumentTransfer.problem(design()))
    }

    @Test fun aRejectedFileResumesAutosaveOnlyWhenTheOpenDesignIsKnownGood() {
        val gate = ManualOpenAutosaveGate()
        val first = gate.begin()
        assertFalse(gate.mayAutosave())
        assertTrue(gate.abandoned(first))
        assertTrue(gate.mayAutosave())
        assertFalse(gate.abandoned(first))
        // An earlier native open may still be changing the document.
        gate.begin()
        assertFalse(gate.abandoned(gate.begin()))
        assertFalse(gate.mayAutosave())
        // Recovery was interrupted, so the blank design must not replace its snapshots.
        val other = ManualOpenAutosaveGate()
        assertFalse(other.abandoned(other.begin(resumable = false)))
        assertFalse(other.mayAutosave())
        val good = ManualOpenAutosaveGate()
        val old = good.begin()
        val next = good.begin()
        assertFalse(good.abandoned(old))
        assertTrue(good.succeeded(next))
        assertTrue(good.mayAutosave())
    }

    @Test fun aPickerJobSurvivesARestart() {
        val job = PickerJob(PickerJob.SAVE,"/data/outgoing/a.sc","Saved","p1")
        assertEquals(job,PickerJob.unpack(job.pack()))
        val open = PickerJob(PickerJob.OPEN,null,"","p1")
        assertEquals(open,PickerJob.unpack(open.pack()))
        assertNull(PickerJob.unpack(null))
        assertNull(PickerJob.unpack(listOf("other","","","")))
    }
}
