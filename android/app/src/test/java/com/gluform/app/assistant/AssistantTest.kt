package com.gluform.app.assistant

import com.gluform.app.engine.BodyMesh
import com.gluform.app.engine.Scene
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Offline fixtures only. No provider credentials, network or Android device required. */
class AssistantTest {
    private val face = Target("face", "private-body", 42, listOf(2.0, 3.0, 12.0), listOf(0.0, 0.0, 1.0))
    private val context = RequestContext(DesignStamp(7, 4), listOf(face), false, true)
    private val pull = """{"op":"pull_face","target":1,"distance":2}"""
    private fun steps(vararg ops: String) = JSONObject().put("steps", JSONArray(ops.map { JSONObject(it) }))
    private fun rejected(block: () -> Unit) { assertThrows(Exception::class.java) { block() } }

    @Test fun picksSendNumbersAndBoundsWithoutNames() {
        val body = BodyMesh(face.body, floatArrayOf(), 1f, floatArrayOf(0f, 0f, 0f, 10f, 11f, 12f),
            floatArrayOf(), intArrayOf(), intArrayOf(), emptyList())
        val scene = Scene(listOf(body), emptyList())
        val data = context.providerContext(scene, 2, 3)
        assertFalse(data.toString().contains(face.body))
        assertEquals(1, data.length())
        val pick = data.getJSONArray("selection").getJSONObject(0)
        assertEquals(1, pick.getInt("target"))
        assertEquals(12.0, pick.getJSONArray("mesh_size_mm").getDouble(2), 0.0)
        val off = context.copy(targets = emptyList(), shareSelection = false)
        assertEquals(0, off.providerContext(scene, 2, 3).length())
        assertEquals(1, off.copy(shareSummary = true).providerContext(scene, 2, 3).getInt("visible_bodies"))
        rejected { context.providerContext(Scene.EMPTY, 0, 0) }
        rejected { CadTools.validate(steps(pull), off) }
    }

    @Test fun editsResolveToTheOriginalPickOnly() {
        val plan = CadTools.validate(steps(pull), context)
        val local = JSONObject(plan.payload)
        assertEquals(face.body, local.getJSONArray("targets").getJSONObject(0).getString("body"))
        assertEquals(4, local.getInt("revision"))
        assertTrue(plan.descriptions.single().contains("2 mm"))
        assertTrue(context.isCurrent(DesignStamp(7, 4), listOf(face)))
        assertFalse(context.isCurrent(DesignStamp(8, 4), listOf(face)))
        assertFalse(context.isCurrent(DesignStamp(7, 5), listOf(face)))
        assertFalse(context.isCurrent(context.stamp, listOf(face.copy(index = 43))))
        assertFalse(context.isCurrent(context.stamp, emptyList()))
    }

    @Test fun rejectFabricatedCommandsInvalidNumbersAndAmbiguousTargets() {
        for (bad in listOf(
            """{"op":"doc.open","path":"fake.sc"}""",
            """{"op":"pull_face","body":"other","target":1,"distance":2}""",
            """{"op":"pull_face","target":2,"distance":2}""",
            """{"op":"pull_face","target":1.1,"distance":2}""",
            """{"op":"pull_face","target":1,"distance":"2"}""",
            """{"op":"pull_face","target":1,"distance":0}""",
            """{"op":"scale_body","target":1,"factor":101}""",
            """{"op":"chamfer_edge","target":1,"distance":1}""",
            """{"op":"sphere","diameter":-3,"x":0,"y":0,"z":0}"""
        )) rejected { CadTools.validate(steps(bad), context) }
        rejected { CadTools.validate(steps(pull).put("uid", 42), context) }
        assertEquals(2, CadTools.validate(steps(pull, pull), context).descriptions.size)
        rejected { CadTools.validate(steps(), context) }
        val box = """{"op":"box","length":4,"width":3,"height":1,"x":0,"y":0,"z":0}"""
        assertEquals(192, CadTools.validate(steps(*Array(192) { box }), context).descriptions.size)
        rejected { CadTools.validate(steps(*Array(193) { box }), context) }
    }

    private val book = CommandBook(
        listOf(JSONObject("""{"id":"solid.hole","label":"Hole","params":"position, diameter, targets"}"""),
            JSONObject("""{"id":"doc.open","label":"Open","params":"path"}""")),
        JSONArray(listOf("solid.hole","missing")))
    private val drill = """{"op":"bore","target":1,"axis":"Z","diameter":3}"""
    private val lookup = """{"commands":["solid.hole"],"geometry":"measure","target":1}"""
    private val hole = """{"op":"cad","command":"solid.hole","params":{"targets":["@1.body"],"position":"@1.point","diameter":3}}"""

    @Test fun catalogAndStepReferencesAreCheckedLocally() {
        assertEquals(1, book.size)
        assertEquals("solid.hole", book.index)
        val proposal = CadTools.validate(steps(drill,hole),context,book)
        assertTrue(proposal.descriptions.first().contains("Ø3 mm"))
        assertTrue(proposal.descriptions.last().contains("solid.hole"))
        val later = hole.replace("@1.body","@step.1.created_bodies.0")
        assertEquals(2, CadTools.validate(steps(hole,later),context,book).descriptions.size)
        for (bad in listOf(later, hole.replace("solid.hole","doc.open"), hole.replace("@1.body","@2.body"),
            hole.replace("@1.point","@1.secret"), drill.replace("Z","Q"),drill.replace(":3",":0"))) {
            rejected { CadTools.validate(steps(bad),context,book) }
        }
        rejected { Lookup.parse(JSONObject(lookup),context.copy(shareSelection=false)) }
        rejected { Lookup.parse(JSONObject(lookup).put("target",2),context) }
        rejected { Lookup.parse(JSONObject(lookup).put("geometry","doc.open"),context) }
    }

    @Test fun allProtocolsExposeAndParseLookupOnlyWhenEnabled() {
        val args = JSONObject(lookup)
        val call = JSONObject().put("name",CommandBook.LOOKUP).put("arguments",args.toString())
        val chat = JSONObject("""{"choices":[{"finish_reason":"tool_calls","message":{"tool_calls":[]}}]}""")
        chat.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getJSONArray("tool_calls")
            .put(JSONObject().put("type","function").put("function",call))
        val responses = JSONObject().put("status","completed").put("output",
            JSONArray().put(JSONObject(call.toString()).put("type","function_call")))
        val messages = JSONObject().put("stop_reason","tool_use").put("content",JSONArray().put(
            JSONObject().put("type","tool_use").put("name",CommandBook.LOOKUP).put("input",args)))
        for ((format,fixture) in listOf(Protocol.CHAT to chat, Protocol.RESPONSES to responses,Protocol.MESSAGES to messages)) {
            val provider = Provider(format,"https://example.org/model","m","")
            fun request(read: Boolean, more: Boolean) = ModelApi.request(provider,emptyList(),"drill",
                JSONObject(),emptyList(),read,book,more)
            val req = request(false,true)
            assertTrue(req.toString().contains("solid.hole"))
            assertFalse(req.toString().contains("doc.open"))
            assertEquals(2,req.getJSONArray("tools").length())
            assertEquals(1,request(false,false).getJSONArray("tools").length())
            assertFalse(request(true,true).has("tools"))
            val reply = ModelApi.response(format,fixture,false)
            assertNull(reply.edits)
            assertEquals("measure", Lookup.parse(checkNotNull(reply.lookup),context).kind)
            rejected { ModelApi.response(format,fixture,true) }
        }
    }

    @Test fun lookupThenFailedTrialThenCorrectedPlanNeverApplies() {
        runBlocking {
            val commands = mutableListOf<String>()
            val turn = CadTurn(context,book,false,true,{true},{ cmd,payload ->
                commands.add(cmd)
                assertTrue(payload.contains(face.body))
                when(commands.size) {
                    1 -> JSONObject("""{"ok":true,"result":{"volume_mm3":196}}""")
                    2 -> JSONObject("""{"ok":false,"error":"Step 1 failed private-body"}""")
                    else -> JSONObject("""{"ok":true,"result":{"before":1,"after":1,"draft":{"step_count":1,"sketch_open":false}}}""")
                }
            },{})
            val outcome = turn.run(JSONObject()) { round,more,data ->
                assertTrue(more)
                assertFalse(data.toString().contains(face.body))
                when(round) {
                    1 -> Reply("",lookup=JSONObject(lookup))
                    2 -> {
                        assertTrue(data.toString().contains("volume_mm3"))
                        assertTrue(data.toString().contains("position, diameter"))
                        Reply("",edits=steps(hole))
                    }
                    3 -> {
                        assertEquals(1,data.getJSONObject("retry").getInt("failed_step"))
                        Reply("",edits=steps(drill))
                    }
                    else -> {
                        assertEquals(2,data.getJSONObject("draft").getInt("next_step"))
                        Reply("",edits=steps().put("mode","finish"))
                    }
                }
            }
            assertEquals(listOf("assistant.geometry","assistant.stage","assistant.stage"),commands)
            assertEquals(4,outcome.calls)
            assertTrue(checkNotNull(outcome.proposal).effect.contains("1 → 1"))
        }
    }

    @Test fun staleRequestsReadOnlyAndRequestBudgetsStopTheLoop() {
        for ((read,multi,stale,budget) in listOf(
            listOf(0,1,0,3),listOf(0,0,0,1),listOf(1,1,0,1),listOf(0,1,1,1))) {
            var calls = 0
            var checks = 0
            val turn = CadTurn(context,book,read==1,multi==1,{ stale==0 || calls==0 },{cmd,_ ->
                assertEquals(if (multi == 1) "assistant.stage" else "assistant.check",cmd)
                checks++
                JSONObject().put("ok",false)
            },{})
            assertThrows(RequestFailure::class.java) {
                runBlocking {
                    turn.run(JSONObject()) { _,_,_ ->
                        calls++
                        Reply("",edits=steps(drill))
                    }
                }
            }
            assertEquals(budget,calls)
            assertEquals(if(read==1 || stale==1) 0 else budget,checks)
        }
    }

    @Test fun onlyFullHttpsEndpointsAreAllowed() {
        for (url in listOf("http://example.org/chat", "https://example.org", "https://key@example.org/chat",
            "https://example.org/chat?token=key", "https://example.org/chat#anchor")) {
            rejected { Provider(Protocol.CHAT, url, "m", "") }
        }
        rejected { Provider(Protocol.CHAT, Protocol.CHAT.example, "m", "abc\r\nInjected") }
    }

    @Test fun requestFormatsLimitHistoryAndOmitToolsInReadOnlyMode() {
        val history = (1..7).map { Exchange("question-$it", "answer-$it") }
        for (format in Protocol.entries) {
            val provider = Provider(format, "https://example.org/model", "m", "test-secret")
            val request = ModelApi.request(provider, history, "ask", JSONObject(), listOf("AQI="), false)
            val wire = request.toString()
            assertFalse(wire.contains(provider.secret))
            assertFalse(wire.contains("question-1"))
            assertTrue(wire.contains("question-2"))
            assertTrue(wire.contains("AQI="))
            val tool = request.getJSONArray("tools").getJSONObject(0)
            val function = if (format == Protocol.CHAT) tool.getJSONObject("function") else tool
            assertEquals(CadTools.NAME, function.getString("name"))
            val messages = request.getJSONArray(if (format == Protocol.RESPONSES) "input" else "messages")
            val image = messages.getJSONObject(messages.length() - 1).getJSONArray("content").getJSONObject(1)
            when (format) {
                Protocol.CHAT -> assertEquals("image_url", image.getString("type"))
                Protocol.RESPONSES -> {
                    assertFalse(request.getBoolean("store"))
                    assertEquals("input_image", image.getString("type"))
                }
                Protocol.MESSAGES -> assertEquals("AQI=", image.getJSONObject("source").getString("data"))
            }
            val read = ModelApi.request(provider, emptyList(), "ask", JSONObject(), emptyList(), true)
            assertFalse(read.has("tools"))
        }
    }

    @Test fun singleToolProposalsAndRefusals() {
        val call = JSONObject().put("name", CadTools.NAME).put("arguments", steps(pull).toString())
        val chat = JSONObject("""{"choices":[{"finish_reason":"tool_calls","message":{"tool_calls":[]}}]}""")
        val calls = chat.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getJSONArray("tool_calls")
        calls.put(JSONObject().put("type", "function").put("function", call))
        val responses = JSONObject().put("status", "completed").put("output",
            JSONArray().put(JSONObject(call.toString()).put("type", "function_call")))
        val messages = JSONObject().put("stop_reason", "tool_use").put("content", JSONArray().put(
            JSONObject().put("type", "tool_use").put("name", CadTools.NAME).put("input", steps(pull))))
        for ((protocol, fixture) in listOf(Protocol.CHAT to chat, Protocol.RESPONSES to responses,
            Protocol.MESSAGES to messages)) {
            val edits = checkNotNull(ModelApi.response(protocol, fixture, false).edits)
            assertEquals(1, CadTools.validate(edits, context).descriptions.size)
            rejected { ModelApi.response(protocol, fixture, true) }
        }
        call.put("name", "doc.open")
        rejected { ModelApi.response(Protocol.CHAT, chat, false) }
        call.put("name", CadTools.NAME)
        calls.put(calls.getJSONObject(0))
        rejected { ModelApi.response(Protocol.CHAT, chat, false) }
        rejected { ModelApi.response(Protocol.RESPONSES, responses.put("status", "incomplete"), false) }
        rejected { ModelApi.response(Protocol.MESSAGES, messages.put("stop_reason", "max_tokens"), false) }
        val plain = JSONObject("""{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"Ready."}]}]}""")
        val reply = ModelApi.response(Protocol.RESPONSES, plain, true)
        assertEquals("Ready.", reply.answer)
        assertNull(reply.edits)
    }
}
