package com.gluform.app.assistant

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Synthetic Messages replies only. The cross-stack test below runs the real CAD host. */
class AgentTest {
    private val ctx = RequestContext(DesignStamp(1,0),emptyList(),false,true)
    private val names = listOf("sketch.create","sketch.spline.fit_point","sketch.finish","solid.extrude","solid.box")
    private val book = CommandBook(names.map { JSONObject().put("id",it).put("label",it) },JSONArray(names))
    private val block = """{"op":"box","length":20,"width":20,"height":4,"x":0,"y":0,"z":0}"""
    private fun stage(vararg items: String, mode: String="stage", note: String="checked") =
        JSONObject().put("mode",mode).put("note",note).put("steps",JSONArray(items.map { JSONObject(it) }))
    private fun tool(input: JSONObject, name: String=CadTools.NAME) =
        JSONObject().put("type","tool_use").put("name",name).put("input",input)
    private fun messages(vararg items: JSONObject, reason: String="tool_use") =
        ModelApi.response(Protocol.MESSAGES,JSONObject().put("stop_reason",reason)
            .put("content",JSONArray(items.toList())),false)
    private fun finish() = messages(tool(stage(mode="finish",note="Review the design.")))
    private fun checked(payload: String, open: Boolean=false): JSONObject {
        val size=JSONObject(payload).getJSONObject("plan").getJSONArray("steps").length()
        return JSONObject("""{"ok":true,"result":{"before":0,"after":1,"draft":{"sketch_open":$open,"step_count":$size}}}""")
    }

    @Test fun messagesControlsParallelUseAndRejectsPartialOrAmbiguousEdits() {
        val provider=Provider(Protocol.MESSAGES,Protocol.MESSAGES.example,"any","")
        val input=JSONObject().put("stage_limit",8)
        val request=ModelApi.request(provider,emptyList(),"test",input,emptyList(),false,book,true)
        assertTrue(request.getJSONObject("tool_choice").getBoolean("disable_parallel_tool_use"))
        val schema=request.getJSONArray("tools").getJSONObject(0).getJSONObject("input_schema")
        assertEquals(8,schema.getJSONObject("properties").getJSONObject("steps").getInt("maxItems"))
        val read=ModelApi.request(provider,emptyList(),"test",JSONObject(),emptyList(),true,book,true)
        assertFalse(read.has("tool_choice"))
        val edit=tool(stage(block))
        val lookup=tool(JSONObject("""{"commands":["solid.box"]}"""),CommandBook.LOOKUP)
        val cutoff=assertThrows(RequestFailure::class.java) { messages(edit,reason="max_tokens") }
        assertTrue(cutoff.shorter)
        assertEquals(1,messages(lookup,lookup).extraLookups.size)
        for (second in listOf(edit,lookup)) {
            assertNotNull(assertThrows(RequestFailure::class.java) { messages(edit,second) }.repair)
        }
        assertNull(assertThrows(RequestFailure::class.java) { messages(edit,reason="refusal") }.repair)
    }

    @Test fun aLookupAfterTheLimitIsCorrectedWithoutLosingTheJob() {
        runBlocking {
            val agent=CadTurn(ctx,book,false,true,{true},{ _,payload -> checked(payload) },{})
            val lookup=tool(JSONObject("""{"commands":["solid.box"]}"""),CommandBook.LOOKUP)
            val result=agent.run(JSONObject()) { i,more,data ->
                when(i) {
                    1 -> messages(tool(stage(block)),reason="max_tokens")
                    2 -> { assertFalse(more); messages(lookup) }
                    3 -> {
                        assertTrue(data.getJSONObject("retry").getString("message").contains("No lookups"))
                        messages(tool(stage(block)))
                    }
                    else -> finish()
                }
            }
            assertEquals(4,result.calls)
            assertNotNull(result.proposal)
        }
    }

    @Test fun repairReplacesOnlyLastStageAndMasksLocalErrors() {
        runBlocking {
            var checkedCount=0
            val draft=CadDraft()
            val agent=CadTurn(ctx,book,false,true,{true},{ cmd,payload ->
                assertEquals("assistant.stage",cmd)
                checkedCount++
                if (checkedCount==2) JSONObject("""{"ok":false,"error":"Step 2: body secret-local-part failed"}""")
                else checked(payload)
            },{})
            val result=agent.run(JSONObject(),draft) { i,_,data ->
                assertFalse(data.toString().contains("secret-local-part"))
                when(i) {
                    1 -> messages(tool(stage(block)))
                    2 -> messages(tool(stage(block.replace(":20",":60"))))
                    3 -> {
                        assertEquals(1,draft.size)
                        assertEquals(2,data.getJSONObject("retry").getInt("failed_step"))
                        messages(tool(stage(block.replace(":20",":30"))))
                    }
                    4 -> messages(tool(stage(block.replace(":20",":40"),mode="revise")))
                    else -> finish()
                }
            }
            assertFalse(result.paused)
            assertEquals(4,checkedCount)
            val plan=checkNotNull(result.proposal)
            assertEquals(listOf(1,2),plan.stageEnds)
            val steps=JSONObject(plan.payload).getJSONArray("steps")
            assertEquals(20,steps.getJSONObject(0).getInt("length"))
            assertEquals(40,steps.getJSONObject(1).getInt("length"))
        }
    }

    @Test fun pausedTrialKeepsRepairAdviceAndRedactsNativeText() {
        runBlocking {
            val draft=CadDraft()
            val state=JSONObject()
            var allow=false
            val agent=CadTurn(ctx,book,false,true,{true},{ _,payload ->
                if (allow || draft.count==0) checked(payload)
                else JSONObject("""{"ok":false,"error":"Step 2: private-model-name doesn't intersect"}""")
            },{})
            val next=block.replace(":20",":35")
            val pause=agent.run(state,draft) { i,_,_ ->
                messages(tool(stage(if (i==1) block else next)))
            }
            assertTrue(pause.paused)
            assertFalse(pause.answer.contains("private-model-name"))
            assertFalse(state.toString().contains("private-model-name"))
            assertTrue(state.getJSONObject("retry").getString("guidance").contains("overlap"))
            assertEquals(1,draft.size)
            allow=true
            val done=agent.run(state,draft) { i,_,data ->
                if (i==1) {
                    assertEquals(2,data.getJSONObject("retry").getInt("failed_step"))
                    messages(tool(stage(next)))
                } else finish()
            }
            assertEquals(2,done.proposal!!.descriptions.size)
        }
    }

    @Test fun budgetAndOpenSketchPauseWithoutApplyThenResume() {
        runBlocking {
            val draft=CadDraft()
            val state=JSONObject()
            val agent=CadTurn(ctx,book,false,true,{true},{ cmd,data ->
                assertEquals("assistant.stage",cmd)
                checked(data)
            },{})
            val paused=agent.run(state,draft,12) { round,_,_ ->
                messages(tool(stage(*Array(5) { i -> block.replace("\"x\":0","\"x\":${round*100+i}") })))
            }
            assertTrue(paused.paused)
            assertNull(paused.proposal)
            assertEquals(12,paused.calls)
            assertEquals(60,draft.size)
            val resumed=agent.run(state,draft) { _,_,data ->
                assertEquals(61,data.getJSONObject("draft").getInt("next_step"))
                finish()
            }
            assertEquals(60,resumed.proposal!!.descriptions.size)
            val open=CadTurn(ctx,book,false,true,{true},{ _,payload -> checked(payload,true) },{})
            val unfinished=open.run(JSONObject()) { round,_,_ ->
                if (round==1) messages(tool(stage(block))) else finish()
            }
            assertTrue(unfinished.paused)
            assertNull(unfinished.proposal)
        }
    }

    @Test fun cancellationAndStalePicksStopBeforeAnotherCall() {
        var current=true
        var calls=0
        val agent=CadTurn(ctx,book,false,true,{current},{ _,payload ->
            current=false
            checked(payload)
        },{})
        assertThrows(RequestFailure::class.java) {
            runBlocking {
                agent.run(JSONObject()) { _,_,_ ->
                    calls++
                    messages(tool(stage(block)))
                }
            }
        }
        assertEquals(1,calls)
    }

    @Test(timeout = 180000) fun scriptedClaudeBuildsAndChecksGuitarAcrossTheNativeBridge() {
        val exe=System.getenv("GLUFORM_AGENT_HOST")
        org.junit.Assume.assumeTrue("requires the desktop CAD bridge",!exe.isNullOrEmpty())
        val proc=ProcessBuilder(checkNotNull(exe)).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            val input=proc.outputStream.bufferedWriter()
            val output=proc.inputStream.bufferedReader()
            fun host(cmd:String,data:String="{}"):JSONObject {
                input.write(JSONObject().put("cmd",cmd).put("data",JSONObject(data)).toString())
                input.newLine()
                input.flush()
                while (true) {
                    val line=output.readLine() ?: error("CAD test bridge exited on $cmd")
                    if (line.startsWith("RESULT ")) return JSONObject(line.removePrefix("RESULT "))
                }
            }
            fun stamp():DesignStamp {
                val s=host("state")
                return DesignStamp(s.getLong("uid"),s.getLong("revision"))
            }
            fun ok(cmd:String,data:String="{}"):JSONObject {
                val answer=host(cmd,data)
                assertTrue("$cmd · $answer",answer.optBoolean("ok"))
                return answer.optJSONObject("result") ?: JSONObject()
            }
            fun z(y:Int):Double = host("probe","""{"y":$y}""").getJSONObject("face").getJSONArray("point").getDouble(2)
            fun volume()=ok("inspect.measure").getJSONObject("total").getDouble("volume_mm3")
            val initial=stamp()
            val info=ctx.copy(stamp=initial)
            val draft=CadDraft()
            val engine=CadTurn(info,book,false,true,{stamp()==initial},{ cmd,payload ->
                assertEquals("assistant.stage",cmd)
                val res=host(cmd,payload)
                assertTrue("$cmd · $res",res.optBoolean("ok"))
                res
            },{})
            val profile="""{"op":"cad","command":"sketch.spline.fit_point","params":{"periodic":true,"points":[
                [0,-245],[76,-235],[130,-196],[163,-124],[151,-51],[115,18],[111,63],
                [135,119],[113,166],[83,173],[62,135],[34,147],[0,161],[-37,150],
                [-62,164],[-81,206],[-115,197],[-144,143],[-135,87],[-110,22],
                [-132,-30],[-164,-110],[-145,-188],[-78,-233]]}}"""
            val start="""{"op":"cad","command":"sketch.create","params":{"plane":"XY"}}"""
            val end="""{"op":"cad","command":"sketch.finish","params":{}}"""
            val solid="""{"op":"cad","command":"solid.extrude","params":{"sketch":"@step.1.sketch","distance":45,"operation":"new"}}"""
            val ref="@step.4.created_bodies.0"
            fun rout(y:Int) = """{"op":"cad","command":"solid.box","params":{"center":[0,$y,36],"length":72,"width":40,"height":22,"operation":"cut","targets":["$ref"]}}"""
            val neck="""{"op":"cad","command":"solid.box","params":{"center":[0,174,39],"length":56,"width":132,"height":20,"operation":"cut","targets":["$ref"]}}"""
            val inspect=tool(JSONObject("""{"commands":[],"body_ref":"$ref","geometry":"faces"}"""),CommandBook.LOOKUP)
            fun measurement(data:JSONObject):JSONObject {
                val body=data.getJSONObject("draft").getJSONObject("facts").getJSONArray("bodies").getJSONObject(0)
                assertEquals(ref,body.getString("ref"))
                return body.getJSONObject("measurement")
            }
            var blank=0.0
            var routed=0.0
            val outcome=runBlocking {
                engine.run(JSONObject(),draft) { round,_,data ->
                    assertEquals(initial,stamp())
                    assertFalse(host("state").getBoolean("can_undo"))
                    when(round) {
                        1 -> messages(tool(stage(start,profile,note="Body outline")))
                        2 -> {
                            assertTrue(draft.inSketch)
                            messages(tool(stage(end,solid,note="45 mm body")))
                        }
                        3 -> {
                            blank=measurement(data).getDouble("volume_mm3")
                            assertTrue(blank>1000000.0)
                            messages(inspect)
                        }
                        4 -> {
                            val faces=data.getJSONArray("requested_references").getJSONObject(0).getJSONObject("faces")
                            assertTrue(faces.getInt("total")>=3)
                            // A partial reply must not sneak a single pickup into the trial.
                            messages(tool(stage(rout(65))),reason="max_tokens")
                        }
                        5 -> {
                            assertEquals(4,draft.size)
                            assertEquals(2,data.getInt("stage_limit"))
                            messages(tool(stage(rout(65),rout(-30),note="Two pickup cavities")))
                        }
                        6 -> {
                            routed=measurement(data).getDouble("volume_mm3")
                            assertEquals(2.0*72*40*20,blank-routed,0.5)
                            messages(tool(stage(neck,note="Neck recess")))
                        }
                        7 -> {
                            assertTrue(measurement(data).getDouble("volume_mm3")<routed)
                            finish()
                        }
                        else -> error("Unexpected request $round")
                    }
                }
            }
            val plan=checkNotNull(outcome.proposal)
            assertEquals(listOf(2,4,6,7),plan.stageEnds)
            assertTrue(host("preview",plan.payload).getInt("size")>12)
            assertEquals(initial,stamp())
            ok("assistant.apply",plan.payload)
            val finalVolume=volume()
            assertEquals(25.0,z(65),0.02)
            assertEquals(25.0,z(-30),0.02)
            assertEquals(29.0,z(130),0.02)
            assertEquals(45.0,z(-80),0.02)
            val stamp=stamp()
            ok("assistant.undo",stamp.json().toString())
            assertFalse(host("state").getBoolean("can_undo"))
            assertEquals(0.0,volume(),0.01)
            ok("edit.redo")
            ok("demo")
            assertEquals(finalVolume,volume(),0.1)
            assertEquals(25.0,z(65),0.02)
        } finally {
            proc.destroyForcibly()
        }
    }
}
