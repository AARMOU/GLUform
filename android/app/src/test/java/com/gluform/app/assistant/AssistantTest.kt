package com.gluform.app.assistant

import com.gluform.app.engine.BodyMesh
import com.gluform.app.engine.Scene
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
        rejected { CadTools.validate(steps(pull, pull), context) }
        rejected { CadTools.validate(steps(), context) }
        val box = """{"op":"box","length":4,"width":3,"height":1,"x":0,"y":0,"z":0}"""
        assertEquals(6, CadTools.validate(steps(*Array(6) { box }), context).descriptions.size)
        rejected { CadTools.validate(steps(*Array(7) { box }), context) }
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
