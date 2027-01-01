package com.gluform.app

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.view.WindowInsets
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import com.gluform.app.assistant.AssistantController
import com.gluform.app.assistant.JobState
import com.gluform.app.assistant.ModelCall
import com.gluform.app.assistant.Protocol
import com.gluform.app.assistant.Provider
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The real app, real CAD engine and real Android. Only the provider is played by this test,
 * inside the phone, so nothing is sent anywhere or paid for. */
@RunWith(AndroidJUnit4::class)
class DeviceCheck {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private val app: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val assistant get() = AssistantController.get(app)
    private val calls = AtomicInteger()

    private class Scripted(uri: URI, private val reply: (OutputStream) -> Unit) : HttpURLConnection(uri.toURL()) {
        private val sent = java.io.ByteArrayOutputStream()
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getOutputStream(): OutputStream = sent
        override fun getResponseCode() = 200
        override fun getContentType() = "text/event-stream"
        override fun getInputStream(): InputStream {
            val out = PipedOutputStream()
            val input = PipedInputStream(out,65536)
            thread { out.use { runCatching { reply(it) } } }
            return input
        }
    }
    private fun OutputStream.event(json: String) { write("data: $json\n\n".toByteArray()); flush() }
    private fun OutputStream.turn(kind: String, body: String, seconds: Int) {
        event("""{"type":"message_start","message":{"content":[],"usage":{"input_tokens":2000,"cache_read_input_tokens":6000,"output_tokens":1}}}""")
        repeat(seconds) { Thread.sleep(1000); event("""{"type":"ping"}""") }
        val tool = kind == "tool"
        event(if (tool) """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"t","name":"propose_cad_edits","input":{}}}"""
            else """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""")
        val delta = if (tool) JSONObject().put("type","input_json_delta").put("partial_json",body) else JSONObject().put("type","text_delta").put("text",body)
        event(JSONObject().put("type","content_block_delta").put("index",0).put("delta",delta).toString())
        event("""{"type":"content_block_stop","index":0}""")
        event("""{"type":"message_delta","delta":{"stop_reason":"${if (tool) "tool_use" else "end_turn"}"},"usage":{"output_tokens":700}}""")
        event("""{"type":"message_stop"}""")
    }

    @Before fun playTheProvider() {
        ModelCall.connect = { uri ->
            val n = calls.incrementAndGet()
            Scripted(uri) { out ->
                when (n) {
                    1 -> out.turn("text","WHAT: A tube 40 mm long and 20 mm wide with 3 mm walls\nSTEP: A solid cylinder, 20 mm wide and 40 mm tall\nSTEP: A 14 mm hole straight through the middle\nGUESS: It stands upright",1)
                    2 -> out.turn("tool","""{"mode":"stage","note":"Solid cylinder made. Hole is next.","steps":[{"op":"cylinder","diameter":20,"height":40,"x":0,"y":0,"z":0}]}""",4)
                    // The connection drops in the middle of this reply.
                    3 -> { out.event("""{"type":"message_start","message":{"content":[],"usage":{"input_tokens":2000,"output_tokens":1}}}"""); Thread.sleep(1500) }
                    4 -> out.turn("tool","""{"mode":"stage","note":"Hole cut through the middle.","steps":[{"op":"cad","command":"solid.hole","params":{"position":[0,0,40],"direction":[0,0,-1],"diameter":14,"targets":["@step.1.created_bodies.0"]}}]}""",4)
                    else -> out.turn("tool","""{"mode":"finish","steps":[],"note":"The tube is done: 40 mm long, 20 mm wide, 3 mm walls."}""",3)
                }
            }
        }
    }

    private fun shot(name: String) {
        ui.waitForIdle()
        Thread.sleep(900)
        val dir = File(app.getExternalFilesDir(null),"checks").apply { mkdirs() }
        picture(File(dir,"$name.jpg"))
    }
    private fun picture(to: File) {
        val full = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
        val soft = full.copy(Bitmap.Config.ARGB_8888,false)
        val small = Bitmap.createScaledBitmap(soft,520,520*soft.height/soft.width,true)
        to.outputStream().use { small.compress(Bitmap.CompressFormat.JPEG,55,it) }
    }
    private fun keyboard(): Boolean {
        var open = false
        ui.runOnUiThread { open = ui.activity.window.decorView.rootWindowInsets.isVisible(WindowInsets.Type.ime()) }
        return open
    }
    private fun until(what: String, seconds: Long = 30, check: () -> Boolean) {
        val end = System.currentTimeMillis() + seconds*1000
        while (!check()) {
            assertTrue("Waited for $what. Job: ${assistant.job?.state} ${assistant.job?.message} Status: ${assistant.status} Error: ${Cad.lastError}",System.currentTimeMillis() < end)
            Thread.sleep(150)
        }
    }

    @Test fun typePlanLeaveComeBackAndAdd() {
        until("the engine") { Cad.design.uid >= 0 && Cad.book.size > 100 }
        ui.runOnUiThread { assistant.configure(Provider(Protocol.MESSAGES,Protocol.MESSAGES.example,"claude-sonnet-5-6","test"),false) }
        ui.waitForIdle()
        until("settings") { !assistant.settingsBusy }
        ui.runOnUiThread { assistant.show() }
        ui.runOnUiThread { assistant.setup = false }
        shot("1-request")

        // The bug: on the unfolded screen the keyboard closed about 0.1 seconds after it opened.
        ui.onNodeWithTag("request").performScrollTo().performClick()
        until("the keyboard",10) { keyboard() }
        Thread.sleep(2000)
        assertTrue("The keyboard must stay open",keyboard())
        ui.onNodeWithTag("request").assertIsFocused().performTextInput("A tube 40 mm long, 20 mm wide, 3 mm walls")
        Thread.sleep(500)
        assertTrue("The keyboard must stay open while typing",keyboard())
        shot("2-typing")

        ui.onNodeWithTag("start").performClick()
        until("the plan") { assistant.job?.state == JobState.PLANNED && !assistant.working }
        assertEquals(2,assistant.job!!.plannedSteps)
        shot("3-plan")
        ui.onNodeWithTag("approve").performClick()
        until("the first call") { calls.get() >= 2 }
        shot("4-working")

        // Leave for the Home screen in the middle of a paid reply.
        device.pressHome()
        until("the background") { !Cad.foreground }
        val service = device.executeShellCommand("dumpsys activity services ${app.packageName}")
        assertTrue(service,service.contains("isForeground=true"))
        // Editing is refused instead of spoiling the job.
        ui.runOnUiThread { Cad.undo() }
        until("the finished part",90) { assistant.job?.state == JobState.READY && !assistant.working }
        assertFalse("This must have happened in the background",Cad.foreground)
        assertEquals("A dropped call is repeated once",5,calls.get())
        assertEquals(5,assistant.job!!.spend.calls)
        assertEquals(1,assistant.job!!.spend.guessed)
        until("the notification",10) { app.getSystemService(NotificationManager::class.java).activeNotifications.any { it.id == 42 } }
        until("the service to end",10) { !device.executeShellCommand("dumpsys activity services ${app.packageName}").contains("isForeground=true") }
        device.openNotification()
        Thread.sleep(1500)
        picture(File(File(app.getExternalFilesDir(null),"checks"),"5-notification.jpg"))
        device.pressBack()

        app.startActivity(Intent(app,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        until("the app") { Cad.foreground }
        Thread.sleep(1000)
        assertTrue("Nothing is added before approval",Cad.scene.bodies.isEmpty())
        ui.waitUntil(10000) { ui.onAllNodes(hasText("Show preview") or hasTestTag("apply")).fetchSemanticsNodes().isNotEmpty() }
        ui.runOnUiThread { assistant.review() }
        until("the preview") { !assistant.working && Cad.ghost != null }
        shot("6-review")
        assertNull("Old warnings must not stay on screen",Cad.message)
        ui.onNodeWithTag("apply").performClick()
        until("the tube") { Cad.scene.bodies.size == 1 && assistant.job == null && !assistant.working }
        shot("7-added")
        ui.onNodeWithText("Undo",useUnmergedTree = false)
        ui.runOnUiThread { assistant.undo() }
        until("undo") { Cad.scene.bodies.isEmpty() && !assistant.working }

        // The result is still there, with its own starting design.
        until("the saved list") { assistant.saved.isNotEmpty() }
        ui.runOnUiThread { assistant.open(assistant.saved.first()) }
        until("the saved part",60) { assistant.pending != null && !assistant.working }
        assertEquals("Opening saved work is free",5,calls.get())
        ui.runOnUiThread { assistant.apply() }
        until("the tube again") { Cad.scene.bodies.size == 1 && !assistant.working }
        ui.runOnUiThread { assistant.setup = true }
        Thread.sleep(800)
        shot("8-settings")
        ui.runOnUiThread { assistant.setup = false }
    }
}
