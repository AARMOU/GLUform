package com.gluform.app.assistant

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AgentRecoveryTest {
    private val info = RequestContext(DesignStamp(7,1),emptyList(),false,true)
    private fun box(n: Int) = JSONObject("""{"op":"box","length":2,"width":2,"height":3,"x":$n,"y":0,"z":0}""")
    private fun stage(vararg steps: JSONObject) = Reply("",edits=JSONObject().put("mode","stage")
        .put("steps",JSONArray(steps.toList())).put("note","Checked"))
    private fun finish() = Reply("",edits=JSONObject("""{"mode":"finish","steps":[],"note":"ready"}"""))
    private fun checked(n: Int) =
        JSONObject("""{"ok":true,"result":{"before":0,"after":$n,"draft":{"step_count":$n,"sketch_open":false}}}""")
    private fun cutoff() = ModelApi.response(Protocol.MESSAGES,JSONObject("""{"stop_reason":"max_tokens",
        "content":[{"type":"tool_use","name":"propose_cad_edits","input":{"steps":[]}}]}"""),false)

    @Test fun capsArePerProviderAndCanBeReduced() {
        for (format in listOf(Protocol.MESSAGES,Protocol.RESPONSES)) {
            val key=if(format==Protocol.MESSAGES) "max_tokens" else "max_output_tokens"
            fun cap(provider:Provider) = ModelApi.request(provider,emptyList(),"ask",JSONObject(),emptyList(),false).getInt(key)
            assertEquals(16384,cap(Provider(format,format.example,"test","")))
            for (limit in Provider.limits) assertEquals(limit,cap(Provider(format,format.example,"test","",limit)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            Provider(Protocol.MESSAGES,Protocol.MESSAGES.example,"test","",-1)
        }
    }

    @Test fun reportOnlyUsesKnownLabelsAndNumericUsage() {
        val data=JSONObject("""{"stop_reason":"max_tokens","private":"sensitive",
            "content":[{"type":"tool_use","input":{"body":"sensitive"}}],
            "usage":{"input_tokens":410,"output_tokens":16384,"cache_read_input_tokens":50}}""")
        val safe=AgentReport.provider(Protocol.MESSAGES,data)
        for (field in listOf("stop=max_tokens","outputTokens=16384","inputTokens=410","cachedTokens=50","toolCalls=1"))
            assertTrue(safe,safe.contains(field))
        assertFalse(safe.contains("sensitive"))
        data.put("stop_reason","sensitive").getJSONObject("usage").put("output_tokens","sensitive")
        assertFalse(AgentReport.provider(Protocol.MESSAGES,data).contains("sensitive"))
        val chat=AgentReport.provider(Protocol.CHAT,JSONObject("""{"choices":[{"finish_reason":"length"}],"usage":{"completion_tokens":121}}"""))
        assertTrue(chat.contains("stop=length") && chat.contains("outputTokens=121"))
    }

    @Test fun repeatedCutoffStopsBillingAndContinueResumesAtOneStep() {
        runBlocking {
            val events=mutableListOf<String>()
            var calls=0
            var trials=0
            val agent=CadTurn(info,CommandBook.EMPTY,false,true,{true},{ cmd,_ ->
                assertEquals("assistant.stage",cmd)
                checked(++trials)
            },{},{e,m->events.add("$e $m")})
            val state=JSONObject()
            val draft=CadDraft()
            val paused=agent.run(state,draft) { round,lookup,data ->
                calls++
                when(round) {
                    1 -> stage(box(1))
                    2 -> cutoff()
                    else -> {
                        assertFalse(lookup)
                        assertEquals(2,data.getInt("stage_limit"))
                        cutoff()
                    }
                }
            }
            assertEquals(3,calls)
            assertEquals(1,trials)
            assertTrue(paused.paused)
            assertNull(paused.proposal)
            assertTrue(events.any { it.contains("ai.pause") && it.contains("cutoffs=2") })
            val outcome=agent.run(state,draft) { round,_,data ->
                if (round==1) {
                    assertEquals(1,data.getInt("stage_limit"))
                    assertEquals(2,data.getJSONObject("draft").getInt("next_step"))
                    stage(box(4))
                } else finish()
            }
            assertEquals(2,outcome.proposal!!.descriptions.size)
        }
    }

    @Test fun aCompleteRejectedBatchCanKeepOnlyAnIndependentlyVerifiedPrefix() {
        runBlocking {
            val lengths=mutableListOf<Int>()
            val agent=CadTurn(info,CommandBook.EMPTY,false,true,{true},{ _,payload ->
                val n=JSONObject(payload).getJSONObject("plan").getJSONArray("steps").length()
                lengths.add(n)
                if (lengths.size == 1) JSONObject("""{"ok":false,"error":"Step 3: private-part failed"}""")
                else checked(n)
            },{})
            val done=agent.run(JSONObject()) { i,_,data ->
                when(i) {
                    1 -> stage(box(3),box(6),box(7))
                    2 -> {
                        assertFalse(data.toString().contains("private-part"))
                        assertEquals(3,data.getJSONObject("draft").getInt("next_step"))
                        assertTrue(data.getJSONObject("draft").getBoolean("repair_needed"))
                        assertEquals(2,data.getInt("stage_limit"))
                        stage(box(9))
                    }
                    else -> finish()
                }
            }
            assertEquals(listOf(3,2,3),lengths)
            val plan=checkNotNull(done.proposal)
            assertEquals(listOf(2,3),plan.stageEnds)
            assertEquals(9,JSONObject(plan.payload).getJSONArray("steps").getJSONObject(2).getInt("x"))
        }
    }

    @Test(timeout=10000) fun timeoutCancelsOnlyTheScratchJobAndDoesNotQueueAnother() {
        val worker=Executors.newSingleThreadExecutor()
        val started=CountDownLatch(1)
        val release=CountDownLatch(1)
        val cancelled=CountDownLatch(1)
        val runner=CadWorker(worker,{ id,_,_ ->
            if (id==1L) {
                started.countDown()
                release.await(5,TimeUnit.SECONDS)
            }
            """{"ok":true}""".toByteArray()
        },{ id -> if (id==1L) cancelled.countDown() },{_,_->},400)
        try {
            assertThrows(RequestFailure::class.java) { runBlocking { runner.query("assistant.stage","{}") } }
            assertEquals(0L,started.count)
            assertTrue(cancelled.await(2, TimeUnit.SECONDS))
            assertTrue(runner.occupied)
            assertThrows(RequestFailure::class.java) { runBlocking { runner.query("assistant.stage","{}") } }
            release.countDown()
            worker.submit { }.get(2,TimeUnit.SECONDS)
            assertTrue(runBlocking { runner.query("assistant.check","{}").getBoolean("ok") })
        } finally {
            release.countDown()
            worker.shutdownNow()
        }
    }
}
