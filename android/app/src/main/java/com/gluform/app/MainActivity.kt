package com.gluform.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.content.res.Configuration
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import com.gluform.app.ui.App
import com.gluform.app.ui.FileOps
import org.json.JSONObject
import java.io.File

class MainActivity : ComponentActivity(), FileOps {
    private var pending: ((Uri) -> Unit)? = null
    private var saveUri: Uri? = null
    private val prefs by lazy { getSharedPreferences("gluform", MODE_PRIVATE) }

    private val opener = registerForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) pending?.invoke(u); pending = null }
    private val creator = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { u -> if (u != null) pending?.invoke(u); pending = null }
    private val diagnosticsExporter = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) Diagnostics.export(contentResolver, uri) { _, message -> Cad.message = message }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        Diagnostics.init(this)
        Diagnostics.event("activity.create", "savedState=" + (b != null) + " initial=" + !started + " display=" + resources.displayMetrics.widthPixels + "x" + resources.displayMetrics.heightPixels)
        if (b == null && !started) {
            started = true
            Cad.start()
            val incoming = intent?.takeIf { it.action == Intent.ACTION_VIEW }?.data
            if (incoming != null) openUri(incoming, insert = false)
            else restoreAutosave()
        }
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
                    saveUri = prefs.getString("saveUri", null)?.let(Uri::parse)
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
        val n = name(u)
        val ext = n.substringAfterLast('.', "").lowercase()
        if (ext == "f3z") {
            Cad.message = "Linked Fusion assemblies are unsupported. Choose a single .f3d design."
            return
        }
        val fusion = ext == "f3d"
        // A user-selected document takes precedence over pending background recovery callbacks.
        val openRequest = if (!insert) manualOpenGate.begin() else null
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
                stage?.delete()
                Cad.message = if (fusion && !insert) FusionInput.failedOpen(err) else err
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

    private fun writeOut(cmd: String, params: JSONObject, file: File, to: Uri, done: String, saved: Boolean) {
        file.parentFile?.mkdirs()
        Cad.exec(cmd, params.put("path", file.absolutePath)) { r ->
            if (r == null) return@exec
            Cad.onEngine({
                contentResolver.openOutputStream(to, "wt")?.use { o -> file.inputStream().use { it.copyTo(o) } } ?: return@onEngine "Could not write to that location"
                null
            }) { err ->
                Cad.message = err ?: "$done (${(file.length() + 1023) / 1024} KB)"
                if (err == null && saved) Cad.markSaved()
            }
        }
    }

    private fun base() = Cad.doc.optString("name", "design").ifBlank { "design" }.replace(Regex("[^A-Za-z0-9._ -]"), "_")

    override fun open() { pending = { openUri(it, insert = false) }; opener.launch(arrayOf("*/*")) }
    override fun insert() { pending = { openUri(it, insert = true) }; opener.launch(arrayOf("*/*")) }

    override fun exportDiagnostics() {
        diagnosticsExporter.launch("GLUform-diagnostics-" + System.currentTimeMillis() + ".txt")
    }

    override fun save() {
        val u = saveUri
        if (u == null) saveAs() else writeOut("file.save_as", JSONObject().put("overwrite", true), File(filesDir, "work/${name(u).removeSuffix(".sc")}.sc"), u, "Saved", true)
    }

    override fun saveAs() {
        pending = target@{ u ->
            if (FusionInput.isArchive(name(u))) {
                Cad.message = "Fusion files are import-only. Choose a new .sc file."
                return@target
            }
            runCatching { contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
            saveUri = u; prefs.edit().putString("saveUri", u.toString()).apply()
            writeOut("file.save_as", JSONObject().put("overwrite", true), File(filesDir, "work/${name(u).removeSuffix(".sc")}.sc"), u, "Saved", true)
        }
        creator.launch(base() + ".sc")
    }

    override fun export(format: String, quality: String) {
        if (Cad.scene.bodies.isEmpty()) { Cad.message = "There is nothing to export yet: the design has no bodies."; return }
        pending = { u ->
            val f = File(cacheDir, "out/${base()}.$format")
            if (format == "stl") writeOut("file.export_stl", JSONObject().put("quality", quality), f, u, "Exported STL", false)
            else writeOut("file.export", JSONObject().put("format", format), f, u, "Exported ${format.uppercase()}", false)
        }
        creator.launch(base() + "." + format)
    }

    companion object { private var started = false }
}
