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

    @Test fun threeCheckedStepsSurviveTimeoutAndOnePaidResumeCannotRetry() {
        runBlocking {
            val draft=CadDraft()
            val state=JSONObject()
            var paid=0
            var checks=0
            val turn=CadTurn(info,CommandBook.EMPTY,false,true,{true},{ _,body ->
                checks++
                checked(JSONObject(body).getJSONObject("plan").getJSONArray("steps").length())
            },{})
            val paused=turn.run(state,draft) { round,_,_ ->
                paid++
                if (round==1) stage(box(0),box(5),box(10))
                else throw RequestFailure("Provider timed out.")
            }
            assertTrue(paused.paused)
            assertEquals(2,paid)
            assertEquals(1,checks)
            assertNull(paused.proposal)
            assertNull(draft.interrupted)
            val local=checkNotNull(draft.localReview)
            assertEquals(3,local.descriptions.size)
            assertTrue(local.effect.contains("Partial draft"))
            assertEquals(listOf(3),local.stageEnds)
            assertFalse(local.context.isCurrent(DesignStamp(7,2),emptyList()))
            assertEquals(2,paid)
            val more=turn.run(state,draft,1) { round,lookup,input ->
                paid++
                assertEquals(1,round)
                assertFalse(lookup)
                assertEquals(1,input.getInt("requests_left_including_this"))
                assertEquals(4,input.getJSONObject("draft").getInt("next_step"))
                stage(box(15))
            }
            assertTrue(more.paused)
            assertEquals(3,paid)
            assertEquals(2,checks)
            assertEquals(4,draft.localReview!!.descriptions.size)
            val stopped=turn.run(state,draft,1) { _,_,_ -> paid++; cutoff() }
            assertTrue(stopped.paused)
            assertEquals(4,paid)
            assertEquals(2,checks)
            assertEquals(4,draft.localReview!!.descriptions.size)
        }
    }

    @Test fun aLongJobIsNotCutOffAndStagesGrowBackAfterARepair() {
        runBlocking {
            val limits=mutableListOf<Int>()
            var n=0
            val turn=CadTurn(info,CommandBook.EMPTY,false,true,{true},{ _,body ->
                checked(JSONObject(body).getJSONObject("plan").getJSONArray("steps").length())
            },{})
            val done=turn.run(JSONObject()) { round,_,data ->
                limits.add(data.getInt("stage_limit"))
                assertFalse(data.has("requests_left_including_this"))
                when {
                    round==2 -> cutoff()
                    round<=30 -> stage(box(n++))
                    else -> finish()
                }
            }
            assertEquals(31,done.calls)
            assertEquals(29,done.proposal!!.descriptions.size)
            assertEquals(listOf(8,8,2,4,8,8),limits.take(6))
        }
    }

    @Test fun aStuckJobStopsPayingForTheSameWork() {
        runBlocking {
            // The same step fails every time.
            val failing=CadTurn(info,CommandBook.EMPTY,false,true,{true},{ _,body ->
                val size=JSONObject(body).getJSONObject("plan").getJSONArray("steps").length()
                if (size==1) checked(1) else JSONObject("""{"ok":false,"error":"Step 2 failed"}""")
            },{})
            var calls=0
            val stuck=failing.run(JSONObject()) { _,_,_ -> calls++; stage(box(calls)) }
            assertTrue(stuck.paused && stuck.answer.startsWith("Stuck"))
            assertEquals(4,calls)
            // Every step passes, but the model keeps redoing the same stage.
            calls=0
            val circling=CadTurn(info,CommandBook.EMPTY,false,true,{true},{ _,_ -> checked(1) },{})
            val loop=circling.run(JSONObject()) { round,_,_ ->
                calls++
                stage(box(calls)).also { if (round>1) it.edits!!.put("mode","revise") }
            }
            assertTrue(loop.paused && loop.answer.startsWith("Stuck"))
            assertEquals(1+CadTurn.NO_PROGRESS,calls)
        }
    }

    @Test fun retryInterruptedCadUsesExactLocalReplyOnlyAndStillRequiresFreshness() {
        runBlocking {
            val draft=CadDraft()
            val state=JSONObject()
            var requests=0
            var received=""
            val turn=CadTurn(info,CommandBook.EMPTY,false,true,{true},{ _,payload ->
                received=payload
                throw RequestFailure("CAD calculation timed out.")
            },{})
            try {
                turn.run(state,draft) { _,_,_ -> requests++;stage(box(5)) }
                fail()
            } catch (_: RequestFailure) {}
            assertNull(draft.localReview)
            assertNotNull(draft.interrupted)
            assertFalse(draft.retryCheck(state,{false}) { _,_ -> error("stale") })
            assertTrue(draft.retryCheck(state,{true}) { cmd,data ->
                assertEquals("assistant.stage",cmd)
                assertEquals(received,data)
                checked(1)
            })
            assertEquals(1,requests)
            assertEquals(1,draft.localReview!!.descriptions.size)
            assertNull(draft.interrupted)
            assertFalse(draft.retryCheck(state,{true}) { _,_ -> error("already checked") })
        }
    }

    @Test fun openSketchCannotApplyUntilExplicitLocalFinishIsChecked() {
        runBlocking {
            val draft=CadDraft()
            val state=JSONObject()
            val ids=listOf("sketch.create","sketch.finish")
            val book=CommandBook(ids.map { JSONObject().put("id",it) },JSONArray(ids))
            val turn=CadTurn(info,book,false,true,{true},{ _,_ ->
                checked(1).also { it.getJSONObject("result").getJSONObject("draft").put("sketch_open",true) }
            },{})
            val create=JSONObject("""{"op":"cad","command":"sketch.create","params":{"plane":"XY"}}""")
            turn.run(state,draft,1) { _,_,_ -> stage(create) }
            assertTrue(draft.inSketch)
            assertNull(draft.localReview)
            assertTrue(draft.offerFinishSketch(info,book))
            assertNull(draft.localReview)
            assertTrue(draft.retryCheck(state,{true}) { _,body ->
                val steps=JSONObject(body).getJSONObject("plan").getJSONArray("steps")
                assertEquals("sketch.finish",steps.getJSONObject(1).getString("command"))
                checked(2)
            })
            assertNotNull(draft.localReview)
            assertFalse(draft.offerFinishSketch(info,book))
        }
    }

    @Test fun offlineCopySurvivesRestartAndBusyDesignWithoutLeakingPathsOrReplacingGoodCopy() {
        val dir=java.nio.file.Files.createTempDirectory("offline").toFile()
        try {
            runBlocking {
                val store=OfflineDrafts(dir)
                val payload=JSONObject().put("plan",JSONObject().put("steps",JSONArray(listOf(box(0),box(5),box(10)))))
                    .put("geometry",true).toString()
                var copy: OfflineDrafts.Copy?=null
                suspend fun compute(cmd:String,data:String):JSONObject {
                    assertEquals("assistant.checkpoint",cmd)
                    val wrapper=JSONObject(data)
                    assertFalse(wrapper.getJSONObject("stage").toString().contains(dir.path))
                    java.io.File(wrapper.getString("destination")).writeText("valid design")
                    return checked(3).also { it.getJSONObject("result").put("copy_saved",true) }
                }
                store.check(payload,{true},::compute) { copy=it }
                val first=checkNotNull(copy)
                assertEquals(3,first.steps)
                val afterRestart=OfflineDrafts(dir)
                assertEquals(first,afterRestart.latest())
                store.check(payload,{false},::compute) { error("stale") }
                store.check(payload,{true},{ _,_ -> checked(3) }) { assertNull(it) }
                store.check(payload,{true},{ _,_ -> JSONObject().put("ok",false) }) { error("rejected") }
                store.check(payload,{true},{ _,_ ->
                    checked(3).also { it.getJSONObject("result").getJSONObject("draft").put("sketch_open",true) }
                }) { error("open") }
                store.check(JSONObject(payload).put("query",JSONObject()).toString(),{true},{ cmd,_ ->
                    assertEquals("assistant.stage",cmd)
                    JSONObject()
                }) { error("lookup") }
                checkNotNull(store.candidate()).writeText("incomplete")
                afterRestart.cleanInterruptedWrites()
                assertEquals(1,dir.listFiles()!!.size)
                assertEquals("valid design",checkNotNull(afterRestart.latest()).file.readText())
                store.check(payload,{true},::compute) { copy=it }
                assertNotEquals(first,copy)
                assertFalse(first.file.exists())
                assertEquals(copy,afterRestart.latest())
            }
        } finally { dir.deleteRecursively() }
    }
}
