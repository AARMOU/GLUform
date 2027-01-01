package com.gluform.app.assistant

import com.gluform.app.Diagnostics
import com.gluform.app.engine.Native
import com.gluform.app.engine.Scene
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** One bounded scratch computation at a time. Never enqueue behind an unresponsive
 * kernel call, and never occupy Cad's live-edit and recovery executor. */
internal class CadWorker(
    private val executor: Executor,
    private val compute: (Long,String,String) -> ByteArray?,
    private val cancel: (Long) -> Unit,
    private val log: (String,String) -> Unit,
    private val timeoutMs: Long = 90_000L
) {
    private val running = AtomicBoolean(false)
    private val serial = AtomicLong(0)
    val occupied get() = running.get()

    private suspend fun <T : Any> submit(cmd: String, payload: String, decode: (ByteArray) -> T): T {
        if (!running.compareAndSet(false,true))
            throw RequestFailure("A previous CAD calculation is still stopping. Wait before sending another request.")
        val ticket = serial.incrementAndGet()
        val started = System.nanoTime()
        val began = AtomicBoolean(false)
        val kind = cmd.removePrefix("assistant.")
        log("ai.cad.begin","job=$ticket operation=$kind")
        try {
            val answer = withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine<T> { waiter ->
                    waiter.invokeOnCancellation { cancel(ticket) }
                    executor.execute {
                        val result = try {
                            runCatching {
                                if (!waiter.isActive) throw RequestFailure("Stopped.")
                                val bytes = compute(ticket,cmd,payload)
                                    ?: throw RequestFailure("The CAD engine could not finish this $kind.")
                                decode(bytes)
                            }
                        } finally {
                            running.set(false)
                        }
                        val state = when {
                            !waiter.isActive -> "stopped"
                            result.isFailure -> "failed"
                            (result.getOrNull() as? JSONObject)?.optBoolean("ok")==false -> "rejected"
                            else -> "ok"
                        }
                        log("ai.cad.end","job=$ticket operation=$kind state=$state elapsedMs=${(System.nanoTime()-started)/1_000_000}")
                        if (waiter.isActive) waiter.resumeWith(result)
                    }
                    began.set(true)
                }
            }
            if (answer != null) return answer
            log("ai.cad.timeout","job=$ticket operation=$kind timeoutMs=$timeoutMs")
            throw RequestFailure("The CAD calculation timed out. No change was applied. Try a simpler feature.")
        } finally {
            if (!began.get()) running.set(false)
        }
    }

    suspend fun query(cmd: String, payload: String): JSONObject {
        require(cmd in setOf("assistant.geometry","assistant.check","assistant.stage","assistant.checkpoint"))
        return submit(cmd,payload) { JSONObject(it.toString(Charsets.UTF_8)) }
    }

    suspend fun preview(payload: String): Scene =
        submit("assistant.preview",payload) { Scene.parse(it) }

    suspend fun prepare(payload: String): Long =
        submit("assistant.prepare",payload) {
            val result=JSONObject(it.toString(Charsets.UTF_8))
            if (!result.optBoolean("ok")) throw RequestFailure("Could not prepare the edit. Check the design and picks.")
            result.getJSONObject("result").getLong("ticket")
        }

    fun discard(ticket: Long) = cancel(ticket)

    companion object {
        val phone by lazy {
            CadWorker(Executors.newSingleThreadExecutor { r -> Thread(null,r,"ai-cad",64L shl 20) },
                { id,cmd,payload -> Native.assistantWork(id,cmd,payload) },
                { id -> Native.cancelAssistant(id) }, Diagnostics::event,
                // A 26-step part has needed 60 seconds. Waiting is free, losing the step is not.
                300_000L)
        }
    }
}
