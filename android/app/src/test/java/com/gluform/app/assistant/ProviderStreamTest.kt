package com.gluform.app.assistant

import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** A real local socket plays the provider: slow, dropped, rejected and complete replies.
 * No credentials and no contact with any actual provider. */
class ProviderStreamTest {
    private val key = "test-key-1234567890"
    private val names = listOf("solid.box","solid.hole")
    private val book = CommandBook(names.map { JSONObject().put("id",it).put("label",it) },JSONArray(names))
    private fun provider(format: Protocol = Protocol.MESSAGES) = Provider(format,format.example,"m",key)
    private fun ask(p: Provider = provider()) = ModelApi.request(p,emptyList(),"a box",JSONObject().put("stage_limit",8),emptyList(),false,book,true)

    private class Host(private val serve: (Socket) -> Unit) : AutoCloseable {
        private val socket = ServerSocket(0,8,InetAddress.getByName("127.0.0.1"))
        val hits = AtomicInteger()
        @Volatile var head = ""
        @Volatile var body = ""
        private val worker = thread(isDaemon = true) {
            while (!socket.isClosed) {
                val s = try { socket.accept() } catch (_: Exception) { break }
                hits.incrementAndGet()
                thread(isDaemon = true) { s.use { runCatching { take(it); serve(it) } } }
            }
        }
        private fun take(s: Socket) {
            val input = s.getInputStream()
            val h = StringBuilder()
            while (!h.endsWith("\r\n\r\n")) h.append(input.read().toChar())
            head = h.toString()
            val n = Regex("(?i)content-length: (\\d+)").find(head)!!.groupValues[1].toInt()
            body = String(input.readNBytes(n),Charsets.UTF_8)
        }
        fun open() = URL("http://127.0.0.1:${socket.localPort}/v1/messages").openConnection() as HttpURLConnection
        override fun close() { socket.close(); worker.join(1000) }
    }
    private fun Socket.say(text: String) { getOutputStream().write(text.toByteArray()); getOutputStream().flush() }
    private fun Socket.stream() = say("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\nConnection: close\r\n\r\n")
    private fun Socket.event(json: String) = say("event: x\ndata: $json\n\n")
    private fun Socket.json(status: String, json: String, extra: String = "") {
        say("HTTP/1.1 $status\r\nContent-Type: application/json\r\n${extra}Content-Length: ${json.toByteArray().size}\r\nConnection: close\r\n\r\n$json")
    }
    private fun failed(host: Host, idle: Int = 3000, total: Long = 8000, p: Provider = provider(), log: MutableList<String> = mutableListOf()) =
        assertThrows(RequestFailure::class.java) {
            ModelCall({ a,b -> log.add("$a $b") },idleMs=idle,totalMs=total,open={ host.open() }).send(p,ask(p),false)
        }

    private val start = """{"type":"message_start","message":{"content":[],"usage":{"input_tokens":25,"cache_read_input_tokens":4000,"output_tokens":1}}}"""
    private val toolStart = """{"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"t","name":"propose_cad_edits","input":{}}}"""
    private fun part(s: String) = JSONObject().put("type","content_block_delta").put("index",1)
        .put("delta",JSONObject().put("type","input_json_delta").put("partial_json",s)).toString()
    private fun stop(reason: String) = """{"type":"message_delta","delta":{"stop_reason":"$reason","stop_sequence":null},"usage":{"output_tokens":90}}"""
    private val end = """{"type":"message_stop"}"""

    @Test(timeout=20000) fun aSlowReplyOutlivesTheIdleLimitAndReportsProgress() {
        val notes = mutableListOf<String>()
        val log = mutableListOf<String>()
        Host { s ->
            s.stream()
            s.event(start)
            s.event("""{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":"","signature":""}}""")
            // 3 seconds in total against a 1 second limit on silence.
            repeat(6) { Thread.sleep(500); s.event("""{"type":"ping"}""") }
            s.event("""{"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"abc"}}""")
            s.event("""{"type":"content_block_stop","index":0}""")
            s.event(toolStart)
            s.event(part("""{"mode":"stage","note":"Ø é","st"""))
            s.event("""{"type":"future_event"}""")
            s.event(part("""eps":[{"op":"box"}]}"""))
            s.event("""{"type":"content_block_stop","index":1}""")
            s.event(stop("tool_use"))
            s.event(end)
        }.use { host ->
            val reply = ModelCall({ a,b -> log.add("$a $b") },{ synchronized(notes) { notes.add(it) } },idleMs=1000,totalMs=15000) { host.open() }
                .send(provider(),ask(),false)
            assertEquals("Ø é",reply.edits!!.getString("note"))
            assertEquals("box",reply.edits!!.getJSONArray("steps").getJSONObject(0).getString("op"))
            assertTrue(notes.contains("thinking"))
            assertTrue(host.head.contains("x-api-key: $key",true))
            assertTrue(JSONObject(host.body).getBoolean("stream"))
            assertTrue(log.any { it.contains("cachedTokens=4000") && it.contains("outputTokens=90") && it.contains("inputTokens=25") })
            assertFalse(log.toString().contains(key))
        }
    }

    @Test(timeout=20000) fun silenceAndEndlessStreamsTimeOutOnceWithoutARetry() {
        Host { s -> s.stream(); s.event(start); Thread.sleep(6000) }.use { host ->
            val log = mutableListOf<String>()
            val e = failed(host,idle=500,log=log)
            assertTrue(e.display.startsWith("Provider timed out"))
            assertNull(e.repair)
            assertEquals(RequestFailure.Kind.DROPPED,e.kind)
            assertEquals(1,host.hits.get())
            assertTrue(log.last().contains("state=timeout"))
        }
        Host { s -> s.stream(); s.event(start); while (true) { s.event("""{"type":"ping"}"""); Thread.sleep(50) } }.use { host ->
            assertTrue(failed(host,idle=2000,total=800).display.startsWith("Provider timed out"))
            assertEquals(1,host.hits.get())
        }
    }

    @Test(timeout=20000) fun aDroppedReplyNeverYieldsEditsEvenWhenTheToolCallLooksComplete() {
        val whole = """{"mode":"stage","steps":[{"op":"box"}]}"""
        for (last in listOf(listOf(part("{\"steps\":[")),listOf(part(whole),"""{"type":"content_block_stop","index":1}"""),
            listOf(part(whole),stop("tool_use")))) {
            Host { s -> s.stream(); s.event(start); s.event(toolStart); last.forEach { s.event(it) } }.use { host ->
                val e = failed(host)
                assertTrue(e.display,e.display.contains("dropped"))
                assertNull(e.repair)
                assertEquals(1,host.hits.get())
            }
        }
    }

    @Test(timeout=20000) fun cutoffAndBrokenArgumentsAskForASmallerStage() {
        for ((reason,truncated) in listOf("max_tokens" to true,"tool_use" to false)) {
            Host { s -> s.stream(); s.event(start); s.event(toolStart); s.event(part("{\"steps\":[{\"op\"")); s.event(stop(reason)); s.event(end) }.use {
                val e = failed(it)
                assertNotNull(e.repair)
                assertTrue(e.shorter)
                assertEquals(truncated,e.truncated)
            }
        }
    }

    @Test(timeout=20000) fun rejectedRequestsSayWhyAndHideTheKey() {
        fun error(type: String, message: String, more: String = "") =
            """{"type":"error","error":{"type":"$type","message":"$message"$more}}"""
        val cases = listOf(
            Triple("401 Unauthorized",error("authentication_error","invalid key $key"),"rejected the API key"),
            Triple("402 Payment Required",error("billing_error","Payment problem"),"Billing"),
            Triple("404 Not Found",error("not_found_error","model: m"),"Check the model ID"),
            Triple("400 Bad Request",error("invalid_request_error","max_tokens: too high"),"max_tokens: too high"),
            Triple("429 Too Many",error("rate_limit_error","cap",""","details":{"error_code":"enforced_spend_limit_reached"}"""),"spend limit"),
            Triple("429 Too Many",error("rate_limit_error","slow down"),"30 seconds"),
            Triple("529 Overloaded",error("overloaded_error","Overloaded"),"overloaded"),
            Triple("500 Oops","<html>not json</html>","temporary problem"))
        for ((status,json,expected) in cases) {
            val log = mutableListOf<String>()
            Host { it.json(status,json,"Retry-After: 30\r\n") }.use { host ->
                val e = failed(host,log=log)
                assertTrue("$status ${e.display}",e.display.contains(expected))
                assertNull(e.repair)
                assertFalse(e.display.contains(key))
                assertFalse(log.toString().contains("model: m") || log.toString().contains("not json") || log.toString().contains(key))
                assertEquals(1,host.hits.get())
            }
        }
        Host { it.say("HTTP/1.1 302 Found\r\nLocation: https://example.org/\r\nContent-Length: 0\r\nConnection: close\r\n\r\n") }.use {
            assertTrue(failed(it).display.contains("Redirect blocked"))
            assertEquals(1,it.hits.get())
        }
        Host { s -> s.stream(); s.event(start); s.event(error("overloaded_error","Overloaded")) }.use {
            assertTrue(failed(it).display.contains("overloaded"))
        }
    }

    @Test(timeout=20000) fun otherFormatsStreamAndPlainJsonStillWorks() {
        val args = """{"steps":[{"op":"box"}]}"""
        fun chat(delta: JSONObject, finish: Any = JSONObject.NULL) = JSONObject().put("choices",JSONArray().put(
            JSONObject().put("index",0).put("delta",delta).put("finish_reason",finish))).toString()
        fun call(s: String, name: String? = null) = JSONObject().put("tool_calls",JSONArray().put(JSONObject().put("index",0)
            .put("function",JSONObject().put("arguments",s).also { if (name!=null) it.put("name",name) })))
        val done = JSONObject().put("type","response.completed").put("response",JSONObject().put("status","completed")
            .put("output",JSONArray().put(JSONObject().put("type","function_call").put("name",CadTools.NAME).put("arguments",args))))
        val replies = listOf<Pair<Protocol,(Socket)->Unit>>(
            Protocol.CHAT to { s -> s.stream(); s.event(chat(call("",CadTools.NAME))); s.event(chat(call(args.take(9))))
                s.event(chat(call(args.drop(9)))); s.event(chat(JSONObject(),"tool_calls")); s.say("data: [DONE]\n\n") },
            Protocol.CHAT to { s -> s.stream(); s.event(chat(call(args,CadTools.NAME))); s.event(chat(JSONObject(),"tool_calls")) },
            Protocol.RESPONSES to { s -> s.stream(); s.event("""{"type":"response.created","response":{}}"""); s.event(done.toString()) },
            Protocol.MESSAGES to { s -> s.json("200 OK","""{"stop_reason":"tool_use","content":[{"type":"tool_use","name":"propose_cad_edits","input":$args}]}""") })
        for ((format,serve) in replies) Host(serve).use { host ->
            val p = provider(format)
            val reply = ModelCall(idleMs=3000,totalMs=8000) { host.open() }.send(p,ask(p),false)
            assertEquals(format.name,1,reply.edits!!.getJSONArray("steps").length())
        }
        Host { s -> s.stream(); s.event("""{"type":"response.failed","response":{"status":"failed","error":{"code":"server_error","message":"broke"}}}""") }.use {
            assertTrue(failed(it,p=provider(Protocol.RESPONSES)).display.contains("broke"))
        }
        Host { s -> s.stream(); s.event("""{"unexpected":[1]""") }.use { assertTrue(failed(it).display.contains("could not read")) }
    }

    @Test(timeout=20000) fun everyBillableAttemptIsCountedExactlyOnce() {
        fun counted(serve: (Socket) -> Unit): List<Usage> {
            val seen = mutableListOf<Usage>()
            Host(serve).use { host -> runCatching { ModelCall(used={ seen.add(it) },idleMs=700,totalMs=8000) { host.open() }.send(provider(),ask(),false) } }
            return seen
        }
        assertEquals(listOf(Usage(25,4000,0,90)),counted { s -> s.stream(); s.event(start); s.event(stop("end_turn")); s.event(end) })
        val cut = counted { s -> s.stream(); s.event(start); s.event(toolStart); s.event(part("x".repeat(400))) }.single()
        assertEquals(Usage(25,4000,0,100,false),cut)
        // The request arrived but nothing came back. It may still be billed.
        assertFalse(counted { Thread.sleep(1500) }.single().exact)
        assertEquals(emptyList<Usage>(),counted { it.json("401 Unauthorized","{}") })
        val seen = mutableListOf<Usage>()
        val e = assertThrows(RequestFailure::class.java) {
            ModelCall(used={ seen.add(it) }) { URL("http://127.0.0.1:1/x").openConnection() as HttpURLConnection }.send(provider(),ask(),false)
        }
        assertEquals(RequestFailure.Kind.UNSENT,e.kind)
        assertTrue(seen.isEmpty())
    }

    @Test(timeout=20000) fun stopEndsAStreamInProgress() {
        val streaming = CountDownLatch(1)
        Host { s -> s.stream(); s.event(start); streaming.countDown(); while (true) { s.event("""{"type":"ping"}"""); Thread.sleep(30) } }.use { host ->
            val call = ModelCall(idleMs=5000,totalMs=15000) { host.open() }
            thread(isDaemon = true) { streaming.await(5,TimeUnit.SECONDS); Thread.sleep(100); call.stop() }
            assertEquals("Stopped.",assertThrows(RequestFailure::class.java) { call.send(provider(),ask(),false) }.display)
        }
    }

    @Test(timeout=20000) fun connectionTestSendsNoDesignDataAndExplainsFailure() {
        Host { s -> s.stream(); s.event(start); s.event(stop("end_turn")); s.event(end) }.use { host ->
            ModelCall(idleMs=3000,totalMs=8000) { host.open() }.test(provider())
            val sent = JSONObject(host.body)
            assertEquals(16384,sent.getInt("max_tokens"))
            assertEquals(1,sent.getJSONArray("tools").length())
            assertFalse(host.body.contains(CadTools.NAME) || host.body.contains(key))
            assertEquals(1,host.hits.get())
        }
        Host { it.json("401 Unauthorized","""{"error":{"type":"authentication_error","message":"no"}}""") }.use { host ->
            val e = assertThrows(RequestFailure::class.java) { ModelCall(idleMs=3000,totalMs=8000) { host.open() }.test(provider()) }
            assertTrue(e.display.contains("rejected the API key"))
        }
    }

    @Test fun everythingBeforeTheCheckpointStaysIdenticalAcrossAJob() {
        val p = provider()
        fun call(limit: Int, lookups: Boolean, n: Int) = ModelApi.request(p,listOf(Exchange("q","a")),"a guitar",
            JSONObject().put("stage_limit",limit).put("n",n),listOf("AQI="),false,book,lookups)
        val first = call(8,true,1)
        val last = call(1,false,12)
        assertEquals(first.getJSONArray("tools").toString(),last.getJSONArray("tools").toString())
        assertEquals(first.getJSONArray("system").toString(),last.getJSONArray("system").toString())
        assertTrue(first.getJSONArray("system").getJSONObject(0).has("cache_control"))
        fun content(r: JSONObject) = r.getJSONArray("messages").let { it.getJSONObject(it.length()-1).getJSONArray("content") }
        for (i in 0..1) assertEquals(content(first).get(i).toString(),content(last).get(i).toString())
        assertEquals("image",content(first).getJSONObject(0).getString("type"))
        assertTrue(content(first).getJSONObject(1).has("cache_control"))
        assertFalse(content(last).getJSONObject(2).has("cache_control"))
        assertTrue(content(last).getJSONObject(2).getString("text").contains("at most 1 new CAD steps"))
        assertTrue(content(last).getJSONObject(2).getString("text").contains("No lookups"))
        // Other hosts may reject fields they do not know.
        assertFalse(ask(provider(Protocol.CHAT)).toString().contains("cache_control"))
        assertFalse(ask(Provider(Protocol.CHAT,"https://example.org/chat","m","")).has("stream_options"))
    }
}
