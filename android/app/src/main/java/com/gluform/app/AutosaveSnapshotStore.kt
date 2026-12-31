package com.gluform.app

import java.io.File
import java.util.UUID

/**
 * Save to a distinct candidate. Never discard the last known-good document before the engine
 * has produced a non-empty file and the new path has been durably recorded.
 * A native success callback does not prove that a non-empty file can be reopened; keep prior
 * recovery snapshots until a separate, safe validation/retention policy exists.
 *
 * This class deliberately does not interact with Android lifecycle or Native: it can be tested
 * with ordinary JVM tests and used by the native save completion callback.
 */
internal class AutosaveSnapshotStore(
    private val directory: File,
    private val setCommittedPath: (String) -> Boolean
) {
    data class Candidate(val target: File, val previous: File?)

    fun stage(previousPath: String?): Candidate {
        check(directory.isDirectory || directory.mkdirs()) { "Could not create autosave directory" }
        return Candidate(
            target = File(directory, "autosave-" + UUID.randomUUID() + ".sc"),
            previous = previousPath?.let(::File)
        )
    }

    /**
     * Cold-start recovery order: preferred snapshot first, then newest managed snapshots.
     * Never inspect arbitrary paths from preferences or follow symlinks outside our directory.
     * File size is only a cheap candidate filter; the engine must still reopen each candidate.
     */
    fun recoveryCandidates(preferredPath: String?): List<File> {
        val root = runCatching { directory.canonicalFile }.getOrNull() ?: return emptyList()
        val snapshots = directory.listFiles().orEmpty().filter { file ->
            file.name.startsWith("autosave-") && file.name.endsWith(".sc") &&
                file.isFile && file.length() > 0L &&
                runCatching { file.canonicalFile.parentFile == root }.getOrDefault(false)
        }.sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
        val preferred = preferredPath?.let(::File)?.takeIf { file ->
            file.name.startsWith("autosave-") && file.name.endsWith(".sc") &&
                file.isFile && file.length() > 0L &&
                runCatching { file.canonicalFile.parentFile == root }.getOrDefault(false)
        }
        return (listOfNotNull(preferred) + snapshots).distinctBy { it.canonicalPath }
    }

    /** An unsuccessful native save or preference commit cannot destroy the previous document. */
    fun finish(candidate: Candidate, nativeSaveSucceeded: Boolean): Boolean {
        if (!nativeSaveSucceeded || !candidate.target.isFile || candidate.target.length() <= 0L) {
            candidate.target.delete()
            return false
        }
        // The preference backend can report failure (or throw) after persisting the
        // pointer. Never delete a completed candidate in that ambiguous state:
        // doing so could leave a durable pointer referencing a missing snapshot.
        // Recovery enumeration can still discover this retained candidate.
        val committed = runCatching { setCommittedPath(candidate.target.absolutePath) }
            .getOrDefault(false)
        if (!committed) return false
        // Do not prune the previous snapshot here. A successful native callback and nonzero
        // length do not prove the replacement can be parsed or recovered after process death.
        // Retention cleanup needs a separately verified document reader and a bounded policy.
        return true
    }
}

/** Ignore stale save callbacks if backgrounding scheduled a newer snapshot. */
internal class AutosaveGeneration {
    private val serial = java.util.concurrent.atomic.AtomicLong(0L)
    fun next(): Long = serial.incrementAndGet()
    fun isLatest(value: Long): Boolean = value == serial.get()
}

/** Callback-driven cold-start recovery; attempts are sequential and stale callbacks are ignored.
 * Native doc.open success is the only acceptance signal, not file existence or length.
 */
internal class AutosaveRecoverySequence(
    private val candidates: List<File>,
    private val open: (File, (Boolean) -> Unit) -> Unit,
    private val onRecovered: (File) -> Unit,
    private val onUnavailable: () -> Unit
) {
    private var index = 0
    @Volatile private var active = true
    fun isActive(): Boolean = active
    private var started = false

    fun start() {
        synchronized(this) {
            check(!started) { "Recovery can be started only once" }
            started = true
        }
        // Native submission may block; do not hold the recovery monitor while calling it.
        // Manual Open must be able to cancel recovery independently of that adapter.
        attemptNext()
    }

    @Synchronized fun cancel() { active = false }

    private fun attemptNext() {
        // Claim the next candidate (or terminal exhaustion) atomically with cancel().
        // Never hold this monitor across native submission or external callbacks.
        val selection = synchronized(this) {
            if (!active) return
            val next = candidates.getOrNull(index)
            if (next == null) {
                active = false
            } else {
                index++
            }
            next
        }
        if (selection == null) {
            onUnavailable()
            return
        }
        val file = selection
        var completed = false
        val finish: (Boolean) -> Unit = { success ->
            // Ignore duplicated or late completions after cancellation/user document open.
            val accepted = synchronized(this) {
                if (!active || completed) false else {
                    completed = true
                    // Success owns terminal recovery before external publication.
                    // Cancellation after acceptance cannot leave recovery active.
                    if (success) active = false
                    true
                }
            }
            if (accepted) {
                if (success) {
                    onRecovered(file)
                } else attemptNext()
            }
        }
        // A synchronous failure to submit a native open must not strand recovery.
        // The completion guard also handles an implementation that calls back then throws.
        try {
            open(file, finish)
        } catch (_: Exception) {
            finish(false)
        }
    }
}

/** A failed user document open must never turn unknown native state into a new autosave. */
internal class ManualOpenAutosaveGate {
    // Native admission and completion can run on different threads. Keep the save
    // eligibility flag visible to the autosave caller and serialize transitions so
    // a stale success cannot race a newer begin() into re-enabling autosave.
    @Volatile private var safe = true
    @Volatile private var generation = 0L
    @Volatile private var awaitingSuccess = false
    private var restorable = false

    /** [resumable] is false while another document is still being restored. */
    @Synchronized fun begin(resumable: Boolean = true): Long {
        // An earlier open that is still pending leaves safe false, so it is never restored.
        restorable = safe && resumable
        safe = false
        awaitingSuccess = true
        return ++generation
    }

    /** Accept each matching native open completion once, never a duplicate or stale callback. */
    @Synchronized fun succeeded(request: Long): Boolean {
        if (request != generation || !awaitingSuccess) return false
        awaitingSuccess = false
        safe = true
        return true
    }

    /** The chosen file failed before any native open. The current document is untouched, so
     * autosave returns to its earlier state. Must not be called once doc.open was queued. */
    @Synchronized fun abandoned(request: Long): Boolean {
        if (request != generation || !awaitingSuccess || !restorable) return false
        awaitingSuccess = false
        restorable = false
        safe = true
        return true
    }

    /** A superseded request must not enqueue another native doc.open after file preparation. */
    // Read generation and pending state atomically with begin()/succeeded().
    // Separate volatile reads could otherwise observe a mixed request transition.
    @Synchronized fun isPending(request: Long): Boolean = request == generation && awaitingSuccess

    /** Ignore recovery exhaustion that was superseded by a newer manual document open. */
    @Synchronized fun inhibitIfGenerationUnchanged(expected: Long): Boolean {
        if (generation != expected) return false
        safe = false
        awaitingSuccess = true
        generation++
        return true
    }

    @Synchronized fun currentGeneration(): Long = generation

    /**
     * Serialize a short preference publication with begin(). Do not call JNI or camera fitting
     * inside this block: those operations can reenter the engine or block indefinitely.
     */
    @Synchronized fun publishIfCurrent(expected: Long, publish: () -> Unit): Boolean {
        if (generation != expected) return false
        publish()
        return true
    }

    fun mayAutosave(): Boolean = safe
}
