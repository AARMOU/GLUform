package com.gluform.app.assistant

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.gluform.app.Cad
import com.gluform.app.engine.Scene
import com.gluform.app.gl.CadView
import com.gluform.app.gl.Camera
import com.gluform.app.gl.RenderState
import com.gluform.app.gl.Renderer
import com.gluform.app.gl.ViewportHost

/** The preview can only orbit, pan, zoom and fit. No live design event handlers are installed. */
private class PreviewHost(private val scene: Scene, initial: Camera, private val density: Float) : ViewportHost {
    val renderer = Renderer()
    lateinit var surface: CadView
    override var camera = initial.fit(scene.bounds())
        set(value) { field = value; render() }
    fun render() {
        renderer.state = RenderState(scene = scene, camera = camera, density = density)
        surface.requestRender()
    }
    override fun panWithOneFinger() = false
    override fun toolOwnsDrag(x: Float, y: Float) = false
    override fun dragStart(x: Float, y: Float) {}
    override fun dragMove(x: Float, y: Float) {}
    override fun dragEnd(x: Float, y: Float) {}
    override fun dragCancel() {}
    override fun tap(x: Float, y: Float) {}
    override fun longPress(x: Float, y: Float) {}
    override fun doubleTap(x: Float, y: Float) { camera = camera.fit(scene.bounds()) }
}

@Composable
internal fun PreviewDialog(a: AssistantController, scene: Scene) {
    val plan = a.previewPlan ?: return
    Dialog(onDismissRequest = { a.preview = null }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize().systemBarsPadding()) {
            Column(Modifier.fillMaxSize()) {
                Text("Preview · ${plan.descriptions.size} proposed edits", Modifier.padding(14.dp))
                AndroidView(factory = { ctx ->
                    val host = PreviewHost(scene, Cad.camera, ctx.resources.displayMetrics.density)
                    CadView(ctx, host.renderer, host).also { host.surface = it; host.render() }
                }, modifier = Modifier.weight(1f).fillMaxWidth())
                Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { a.preview = null }) { Text("Back to review") }
                    if (a.pending != null) {
                        Button(onClick = a::apply, enabled = a.fresh(plan)) { Text(if (a.partialReview) "Apply checked steps" else "Apply") }
                    } else OutlinedButton(onClick = { a.preview = null; a.reviewChecked() }, enabled = a.fresh(plan)) {
                        Text("Review offline")
                    }
                }
            }
        }
    }
}
