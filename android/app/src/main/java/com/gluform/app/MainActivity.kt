package com.gluform.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.content.res.Configuration
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import com.gluform.app.ui.App
import com.gluform.app.ui.FileOps
import org.json.JSONObject
import java.io.File

class MainActivity : ComponentActivity(), FileOps {
    private var pending: PickerJob? = null
    private var saveUri: Uri? = null
    /** The design [saveUri] belongs to. Save must never overwrite a different design's file. */
    private var saveUid = -1L
    private val prefs by lazy { getSharedPreferences("gluform", MODE_PRIVATE) }

    private val opener = registerForActivityResult(ActivityResultContracts.OpenDocument()) { u -> picked(u) }
    private val creator = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { u -> picked(u) }
    private val diagnosticsExporter = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) Diagnostics.export(contentResolver, uri) { _, message -> Cad.message = message }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        // The same window behavior on every Android version. Otherwise older versions shrink the
        // whole window for the keyboard, and the layout can't tell that apart from a short screen.
        enableEdgeToEdge(SystemBarStyle.dark(android.graphics.Color.TRANSPARENT), SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        Diagnostics.init(this)
        Diagnostics.event("activity.create", "savedState=" + (b != null) + " initial=" + !started + " display=" + resources.displayMetrics.widthPixels + "x" + resources.displayMetrics.heightPixels)
        pending = PickerJob.unpack(b?.getStringArrayList("picker"))
        // Android can end the process while another screen is in front, then rebuild this
        // activity with saved state. The engine is new, so the last design must be restored.
        if (!started) {
            started = true
            Cad.start()
            val incoming = intent?.takeIf { b == null && it.action == Intent.ACTION_VIEW }?.data
            if (incoming != null) openUri(incoming, insert = false)
            else restoreAutosave()
        }
        com.gluform.app.assistant.AssistantController.get(this).also { it.load(); if (intent?.getBooleanExtra("assistant", false) == true) it.show() }
        setContent { App(this) }
    }

    override fun onStart() { super.onStart(); Cad.foreground = true }
    override fun onResume() { super.onResume(); Diagnostics.event("activity.resume", "ui resumed") }
    override fun onPause() { Diagnostics.event("activity.pause", "ui backgrounded"); Diagnostics.flush(); super.onPause() }
    override fun onDestroy() { Diagnostics.event("activity.destroy", "finishing=" + isFinishing); Diagnostics.flush(); super.onDestroy() }
    override fun onConfigurationChanged(newConfig: Configuration) { super.onConfigurationChanged(newConfig); Diagnostics.event("activity.configuration", "orientation=" + newConfig.orientation + " size=" + resources.displayMetrics.widthPixels + "x" + resources.displayMetrics.heightPixels) }

    override fun onNewIntent(intent: Intent) {
        Diagnostics.event("activity.newIntent", "action=" + intent.action)
        super.onNewIntent(intent)
        if (intent.getBooleanExtra("assistant", false)) com.gluform.app.assistant.AssistantController.get(this).show()
        if (intent.action == Intent.ACTION_VIEW) intent.data?.let { openUri(it, insert = false) }
    }

    // Read by Cad's engine executor when deciding whether a queued recovery open is still valid.
    @Volatile private var autosaveRecovery: AutosaveRecoverySequence? = null
    private val manualOpenGate = ManualOpenAutosaveGate()
    private var importGeneration = 0L

    /** Try only app-managed snapshots, one native open at a time; never delete failed candidates. */
    private fun restoreAutosave() {
        val store = AutosaveSnapshotStore(File(filesDir, "autosave")) { path ->
            prefs.edit().putString("autosave", path).commit()
        }
        val candidates = store.recoveryCandidates(prefs.getString("autosave", null))
        Diagnostics.event("autosave.recovery.candidates", "count=" + candidates.size + " sizes=" + candidates.map { it.length() })
        if (candidates.isEmpty()) return
        val recoveryGateGeneration = manualOpenGate.currentGeneration()
        val recovery = AutosaveRecoverySequence(
            candidates = candidates,
            open = { file, finished ->
                Diagnostics.event("autosave.recovery.attempt", "fileBytes=" + file.length())
                Cad.exec("doc.open", JSONObject().put("path", file.absolutePath), quiet = true,
                    shouldExecute = { autosaveRecovery?.isActive() == true }) { r ->
                    Diagnostics.event("autosave.recovery.result", "success=" + (r != null) + " fileBytes=" + file.length())
                    finished(r != null)
                }
            },
            onRecovered = recovered@{ file ->
                // A native success can be accepted just before Manual Open cancels recovery.
                // Never publish its stale URI, camera fit, or recovery pointer afterward.
                if (manualOpenGate.currentGeneration() != recoveryGateGeneration) return@recovered
                Diagnostics.event("autosave.recovery.succeeded", "fileBytes=" + file.length())
                autosaveRecovery = null
                Cad.fit()
                // Camera fitting may dispatch work; a newer manual open must win before
                // restoring the previous URI or publishing the recovered snapshot.
                if (manualOpenGate.currentGeneration() != recoveryGateGeneration) return@recovered
                // The generation check and preference commit must be one short critical
                // section. A newer manual Open cannot interleave between them.
                // Keep Cad.fit() and all native calls outside the gate monitor.
                manualOpenGate.publishIfCurrent(recoveryGateGeneration) {
                    saveUri = prefs.getString("saveUri", null)?.let(Uri::parse); saveUid = Cad.design.uid
                    // A successful native reopen, not merely nonzero bytes, selects the backup.
                    if (prefs.getString("autosave", null) != file.absolutePath &&
                        !prefs.edit().putString("autosave", file.absolutePath).commit()
                    ) {
                        Cad.message = "Previous design recovered, but its recovery pointer was not saved"
                    }
                }
            },
            onUnavailable = {
                Diagnostics.event("autosave.recovery.failed", "no native-openable snapshots")
                autosaveRecovery = null
                // All native recovery opens failed: the engine document state is unknown.
                // Do not overwrite preserved snapshots when the activity backgrounds.
                if (manualOpenGate.inhibitIfGenerationUnchanged(recoveryGateGeneration)) {
                    Cad.message = "Autosave recovery failed; original snapshots were preserved"
                }
            }
        )
        autosaveRecovery = recovery
        recovery.start()
    }

    private val autosaveGeneration = AutosaveGeneration()

    override fun onStop() {
        Cad.foreground = false
        super.onStop()
        Diagnostics.event("activity.stop", "autosaveRecovery=" + (autosaveRecovery != null) + " timeline=" + (Cad.doc.optJSONArray("timeline")?.length() ?: -1))
        Diagnostics.flush()
        // Never autosave a partly restored/failed document over its recovery history.
        if (autosaveRecovery != null || !manualOpenGate.mayAutosave()) return
        // Do not erase an existing recovery snapshot if the engine has not finished loading.
        // A valid, empty timeline is still a document worth saving.
        if (Cad.doc.optJSONArray("timeline") == null) return
        val store = AutosaveSnapshotStore(File(filesDir, "autosave")) { path ->
            // commit() reports whether the new recovery pointer was actually persisted.
            prefs.edit().putString("autosave", path).commit()
        }
        val candidate = runCatching { store.stage(prefs.getString("autosave", null)) }.getOrElse {
            Cad.message = "Autosave unavailable: ${it.message ?: "cannot prepare file"}"
            return
        }
        val openGeneration = manualOpenGate.currentGeneration()
        val request = autosaveGeneration.next()
        Diagnostics.event("autosave.stage", "generation=" + request + " previousPresent=" + (candidate.previous?.isFile == true))
        Cad.saveRecovery(candidate.target) { success ->
            Diagnostics.event("autosave.callback", "generation=" + request + " success=" + success + " size=" + candidate.target.length() + " isLatest=" + autosaveGeneration.isLatest(request))
            // Serialize the final generation checks and recovery-pointer commit with manual
            // Open admission. A new Open must never slip between validation and publication.
            var saved = false
            var eligible = false
            manualOpenGate.publishIfCurrent(openGeneration) {
                eligible = manualOpenGate.mayAutosave() && autosaveGeneration.isLatest(request)
                if (eligible) {
                    saved = runCatching { store.finish(candidate, success) }.getOrDefault(false)
                }
            }
            if (!eligible) {
                // A superseded candidate is never allowed to replace the recovery pointer.
                candidate.target.delete()
                return@saveRecovery
            }
            if (!saved) Cad.message = "Autosave failed; your previous recovery snapshot was preserved"
        }
    }

    private fun name(u: Uri): String {
        var n: String? = null
        runCatching { contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) n = c.getString(0) } }
        return (n ?: u.lastPathSegment ?: "file").substringAfterLast('/').replace(Regex("[^A-Za-z0-9._ -]"), "_")
    }

    private fun openUri(u: Uri, insert: Boolean) {
        if (Cad.locked()) return
        val n = name(u)
        val ext = n.substringAfterLast('.', "").lowercase()
        if (ext == "f3z") {
            Cad.message = "Linked Fusion assemblies are unsupported. Choose a single .f3d design."
            return
        }
        val fusion = ext == "f3d"
        // A user-selected document takes precedence over pending background recovery callbacks.
        val openRequest = if (!insert) manualOpenGate.begin(resumable = autosaveRecovery == null) else null
        if (!insert) {
            // A failed manual open must not autosave an unknown native document state.
            autosaveGeneration.next() // invalidate any pending background save completion
            autosaveRecovery?.cancel()
            autosaveRecovery = null
        }
        val f = IncomingDocumentFile.allocate(File(cacheDir, "in"), if (fusion) "Fusion.f3d" else n)
        val stage = if (fusion) f else null
        val generation = ++importGeneration
        Cad.importStage = if (fusion) "Reading Fusion archive…" else null
        fun progress(text: String?) {
            if (fusion) runOnUiThread { if (generation == importGeneration) Cad.importStage = text }
        }
        Cad.onEngine({
            contentResolver.openInputStream(u)?.use { i ->
                f.outputStream().use { o ->
                    if (fusion) FusionInput.copy(i, o) { bytes ->
                        if (!insert && !manualOpenGate.isPending(openRequest!!)) {
                            throw java.io.IOException("A newer design was selected.")
                        }
                        progress("Reading Fusion archive · ${bytes / FusionInput.MIB} MiB")
                    } else i.copyTo(o)
                }
            } ?: return@onEngine "Could not read the selected document"
            DocumentTransfer.problem(f)?.let { return@onEngine it }
            if (fusion && f.length() > 32 * FusionInput.MIB) {
                val memory = android.app.ActivityManager.MemoryInfo()
                getSystemService(android.app.ActivityManager::class.java)?.getMemoryInfo(memory)
                if (memory.lowMemory) return@onEngine "Android reports low memory. Close other apps and try again."
            }
            null
        }, refresh = !fusion) { err ->
            // Ignore both success and failure from superseded file preparations. An old
            // read failure must not replace the current document's status or enqueue an open.
            if (!insert && !manualOpenGate.isPending(openRequest!!)) { progress(null); stage?.delete(); return@onEngine }
            if (err != null) {
                progress(null)
                f.delete()
                // The engine never saw this file, so the open design can keep autosaving.
                val resumed = openRequest != null && manualOpenGate.abandoned(openRequest)
                Cad.message = if (fusion && !insert && !resumed) FusionInput.failedOpen(err) else err
                return@onEngine
            }
            val cmd = FusionInput.command(ext, insert)
            progress("Converting Fusion solids…")
            Cad.form = null; Cad.selection.clear()
            Cad.execStaged(cmd, JSONObject().put("path", f.absolutePath),
                shouldExecute = { insert || manualOpenGate.isPending(openRequest!!) }, stagedFusion = stage) { r ->
                progress(null)
                if (r != null) {
                    if (!insert) {
                        if (!manualOpenGate.succeeded(openRequest!!)) return@execStaged
                    }
                    Cad.fit()
                    // Fitting can admit a newer manual open. Do not let an older
                    // successful callback mark that newer document saved or restore its URI.
                    if (!insert && manualOpenGate.currentGeneration() != openRequest!!) return@execStaged
                    if (!insert) {
                        if (fusion) Cad.markImported() else Cad.markSaved()
                        saveUri = if (ext == "sc" || ext == "solidcraft") u.also { runCatching { contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } } else null
                        saveUid = Cad.design.uid
                        prefs.edit().putString("saveUri", saveUri?.toString()).apply()
                    }
                    if (fusion) {
                        Cad.measure = false
                        Cad.pickMode = PickMode.FACE
                        com.gluform.app.ui.Ui.leftOpen = false
                        val notices = r.optInt("fusion_notices")
                        Cad.message = "Tap a face to press or pull. Choose Body to move a part. Save a .sc copy without the Fusion timeline." +
                            if (notices > 0) " $notices import notices. Check dimensions and bodies." else ""
                    }
                } else if (fusion && !insert && manualOpenGate.isPending(openRequest!!)) {
                    Cad.message = FusionInput.failedOpen(Cad.lastError ?: "Fusion import failed.")
                }
            }
        }
    }

    /** Copies a finished local file to [to] and checks it. Reports one clear outcome. */
    private fun deliver(file: File, to: Uri, done: String, created: Boolean, then: (Boolean) -> Unit) {
        var result: DocumentTransfer.Result? = null
        Cad.onEngine({
            result = DocumentTransfer.send(file, { contentResolver.openOutputStream(to, "wt") }, { contentResolver.openInputStream(to) })
            null
        }, refresh = false) { err ->
            Diagnostics.event("file.deliver", "bytes=" + file.length() + " result=" + (result?.name ?: "FAILED"))
            if (err != null && created) removeEmpty(to)
            Cad.message = err ?: "$done (${(file.length() + 1023) / 1024} KB)" +
                if (result == DocumentTransfer.Result.UNVERIFIED) ". This location could not be checked, so reopen the file before relying on it." else ""
            then(err == null)
        }
    }

    /** The picker creates an empty file first. Remove it if nothing was written, never anything else. */
    private fun removeEmpty(uri: Uri) {
        runCatching {
            val size = contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }
            if (size == 0L) android.provider.DocumentsContract.deleteDocument(contentResolver, uri)
        }
    }

    /** Saves under the chosen file's name. [backup] was written before the picker opened. */
    private fun writeDesign(to: Uri, backup: File?) {
        fun finish(file: File) = deliver(file, to, "Saved", created = backup != null) { ok ->
            if (ok) {
                saveUri = to; saveUid = Cad.design.uid
                prefs.edit().putString("saveUri", to.toString()).apply()
                Cad.markSaved()
            }
            backup?.delete()
        }
        val file = File(filesDir, "work/${name(to).removeSuffix(".sc")}.sc")
        file.parentFile?.mkdirs()
        // Save As renames the open design, which would detach a paid job from it. This writes
        // the same file from a copy and leaves the open design alone.
        if (com.gluform.app.assistant.AssistantController.get(this).holdsDesign) {
            Cad.saveRecovery(file) { ok -> if (ok && file.length() > 0L) finish(file) else if (backup != null) finish(backup) else Cad.message = "Could not save. Your design is still open." }
            return
        }
        Cad.exec("file.save_as", JSONObject().put("overwrite", true).put("path", file.absolutePath)) { r ->
            if (r != null) finish(file)
            else if (backup != null) finish(backup)
        }
    }

    private fun picked(u: Uri?) {
        val job = pending
        pending = null
        val staged = job?.staged?.let(::File)
        Diagnostics.event("file.picked", "kind=" + job?.kind + " chosen=" + (u != null) + " sameProcess=" + (job?.process == process))
        if (u == null) { staged?.delete(); return }
        when (job?.kind) {
            PickerJob.OPEN -> openUri(u, insert = false)
            PickerJob.INSERT -> openUri(u, insert = true)
            PickerJob.EXPORT -> deliver(checkNotNull(staged), u, job.label, created = true) { staged.delete() }
            PickerJob.SAVE -> {
                if (FusionInput.isArchive(name(u))) {
                    staged?.delete()
                    Cad.message = "Fusion files are import-only. Choose a new .sc file."
                    return
                }
                runCatching { contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
                // After a restart the engine may hold a different design. Use the copy made
                // when Save as was tapped, and leave the open design marked as unsaved.
                if (job.process == process) writeDesign(u, staged)
                else deliver(checkNotNull(staged), u, "Saved", created = true) { ok -> if (ok) staged.delete() }
            }
            else -> {
                removeEmpty(u)
                Cad.message = "Android restarted the app while you were choosing a file. Nothing was saved or opened. Try again."
            }
        }
    }

    private fun stage(extension: String): File {
        val dir = File(filesDir, "outgoing")
        check(dir.isDirectory || dir.mkdirs()) { "Could not prepare the file" }
        // Leftovers from a picker that never returned.
        dir.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 86_400_000L }?.forEach { it.delete() }
        return File(dir, java.util.UUID.randomUUID().toString() + "." + extension)
    }

    private fun choose(kind: String, staged: File, label: String, name: String) {
        pending = PickerJob(kind, staged.absolutePath, label, process)
        runCatching { creator.launch(name) }.onFailure {
            pending = null
            staged.delete()
            Cad.message = "Could not open the file picker. Try again."
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        pending?.let { outState.putStringArrayList("picker", it.pack()) }
        super.onSaveInstanceState(outState)
    }

    private fun base() = Cad.doc.optString("name", "design").ifBlank { "design" }.replace(Regex("[^A-Za-z0-9._ -]"), "_")

    override fun open() { pending = PickerJob(PickerJob.OPEN, null, "", process); opener.launch(arrayOf("*/*")) }
    override fun insert() { pending = PickerJob(PickerJob.INSERT, null, "", process); opener.launch(arrayOf("*/*")) }

    override fun exportDiagnostics() {
        diagnosticsExporter.launch("GLUform-diagnostics-" + System.currentTimeMillis() + ".txt")
    }

    override fun save() {
        val u = saveUri
        if (u == null || saveUid != Cad.design.uid) saveAs() else writeDesign(u, null)
    }

    // The file is written locally before the picker opens. A design that cannot be saved is
    // reported at once and never leaves an empty file behind.
    override fun saveAs() {
        val file = runCatching { stage("sc") }.getOrElse { Cad.message = "Could not prepare the file. Check free storage."; return }
        Cad.saveRecovery(file) { ok ->
            if (ok && file.length() > 0L) choose(PickerJob.SAVE, file, "Saved", base() + ".sc")
            else {
                file.delete()
                Cad.message = "This design could not be saved. No file was created. Check free storage and try again."
            }
        }
    }

    override fun export(format: String, quality: String) {
        if (Cad.scene.bodies.isEmpty()) { Cad.message = "There is nothing to export yet: the design has no bodies."; return }
        val file = runCatching { stage(format) }.getOrElse { Cad.message = "Could not prepare the file. Check free storage."; return }
        val params = JSONObject().put("path", file.absolutePath)
        val name = base() + "." + format
        fun ready(r: JSONObject?) {
            if (r != null && file.length() > 0L) choose(PickerJob.EXPORT, file, "Exported ${format.uppercase()}", name)
            else { file.delete(); if (r != null) Cad.message = "The export produced an empty file. Nothing was saved." }
        }
        if (format == "stl") Cad.exec("file.export_stl", params.put("quality", quality)) { ready(it) }
        else Cad.exec("file.export", params.put("format", format)) { ready(it) }
    }

    companion object {
        private var started = false
        private val process = java.util.UUID.randomUUID().toString()
    }
}
