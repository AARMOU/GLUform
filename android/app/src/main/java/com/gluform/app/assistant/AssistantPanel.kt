package com.gluform.app.assistant

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.gluform.app.Cad
import com.gluform.app.PickMode

@Composable
internal fun rememberAssistant(): AssistantController {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val a = remember { AssistantController(app, scope) }
    LaunchedEffect(Cad.design.uid) { a.designChanged(Cad.design.uid) }
    DisposableEffect(a) { onDispose { a.dispose() } }
    BackHandler(a.visible && !a.setup && a.preview == null) { a.visible = false }
    if (a.setup) Settings(a)
    a.preview?.let { PreviewDialog(a, it) }
    return a
}

@Composable
internal fun AssistantPanel(a: AssistantController, modifier: Modifier) {
    val focus = LocalFocusManager.current
    val picks = Cad.selection.toList()
    var photoFor by remember { mutableStateOf<Long?>(null) }
    val photo = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null && photoFor == Cad.design.uid) a.reference(uri)
        photoFor = null
    }
    val list = rememberLazyListState()
    val plan = a.pending
    val service = a.provider
    val enabled = !a.working && !a.paused && plan == null && !a.settingsBusy
    Surface(modifier, tonalElevation = 3.dp) {
        Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Assistant", fontWeight = FontWeight.Bold, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(service?.let { "${it.uri.host} · ${it.model}" } ?: "Choose a provider",
                        fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (a.canUndo) TextButton(onClick = a::undo, enabled = a.canUseDesign) { Text("Undo") }
                TextButton(onClick = { a.clear() }, enabled = !a.working && !a.settingsBusy) { Text("New chat") }
                TextButton(onClick = { a.settingsError = ""; a.setup = true }, enabled = enabled) { Text("Settings") }
            }
            HorizontalDivider()
            LaunchedEffect(a.entries.size, a.status, plan, picks.size) {
                list.scrollToItem(a.entries.size)
            }
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list, contentPadding = PaddingValues(vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(a.entries.size) { i ->
                    val e = a.entries[i]
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Surface(Modifier.align(Alignment.End).widthIn(max = 330.dp),
                            shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.secondaryContainer) {
                            SelectionContainer {
                                Text(e.question + if (e.usedImage) "\nImage attached" else "",
                                    Modifier.padding(10.dp), fontSize = 14.sp)
                            }
                        }
                        if (e.answer.isNotBlank()) SelectionContainer { Text(e.answer, fontSize = 14.sp) }
                        if (e.calls > 1) Text("${e.calls} provider requests", fontSize = 11.sp)
                        if (e.result.isNotBlank()) Text(e.result, fontSize = 13.sp, color = MaterialTheme.colorScheme.primary)
                    }
                }
                item {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (plan != null) {
                            Text("Review ${plan.descriptions.size} edits · ${plan.stageEnds.size} stages",
                                fontWeight = FontWeight.Bold)
                            Text(plan.effect, fontSize = 13.sp, color = MaterialTheme.colorScheme.primary)
                            var details by remember(plan) { mutableStateOf(plan.descriptions.size <= 6) }
                            if (plan.descriptions.size > 6) TextButton(onClick = { details = !details }) {
                                Text(if (details) "Hide steps" else "Show all steps and dimensions")
                            }
                            if (details) plan.descriptions.forEachIndexed { i, s ->
                                if (plan.stageEnds.size > 1 && (i == 0 || i in plan.stageEnds))
                                    Text("Stage ${plan.stageEnds.indexOf(i) + 2}", fontWeight = FontWeight.Bold)
                                Text("${i + 1}. $s",fontSize=14.sp)
                            }
                            if (!a.working && !a.fresh(plan)) Text("Design or selection changed. Decline and send a new request.",
                                color = MaterialTheme.colorScheme.error)
                        } else if (service == null) {
                            Text("Open Settings to choose your model and HTTPS endpoint.")
                        } else if (a.paused && !a.working) {
                            Text(a.resumeLabel, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                            a.previewPlan?.let { draftPlan ->
                                OutlinedButton(onClick = a::inspect, enabled = a.fresh(draftPlan)) {
                                    Text("Preview checked stages")
                                }
                            }
                        } else if (a.entries.isEmpty() && !a.working) {
                            Text("${Cad.book.size} CAD commands · Pick parts in the view or describe what to make.",
                                fontSize = 13.sp)
                            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                for (s in listOf("Drill a centered 3 mm through-hole along Z", "Raise this face 2 mm", "Make a 40 × 30 × 5 mm box", "Subtract body 2 from body 1")) {
                                    AssistChip(onClick = { a.draft = s }, label = { Text(s) })
                                }
                            }
                        }
                        if (!a.canUseDesign && !a.working) Text(
                            if (Cad.form != null || Cad.sketch != null) "Hide AI and finish or cancel the open tool first."
                            else "Waiting for the design to finish loading.", fontSize = 13.sp)
                        if (picks.size > CommandBook.PICKS && a.shareSelection) Text("Share up to 32 picks. Clear some or turn off Picks.", fontSize = 13.sp)
                        if (a.automatic && plan == null && !a.paused && !a.working) Text(
                            "#1 · Only visible body · ${Cad.scene.bodies.single().name.take(50)}", fontSize = 12.sp)
                        if (picks.isNotEmpty() && a.shareSelection && plan == null) {
                            Text(picks.take(CommandBook.PICKS).mapIndexed { i, p -> "#${i + 1} ${p.label}" }.joinToString("   "), fontSize = 12.sp)
                        }
                        if (a.status.isNotBlank()) Text(a.status, color = MaterialTheme.colorScheme.primary, fontSize = 13.sp)
                    }
                }
            }
            if (a.working) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (plan != null) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (a.canStop) OutlinedButton(onClick = a::stop) { Text("Stop") }
                    else TextButton(onClick = a::deny, enabled = !a.working) { Text("Decline") }
                    OutlinedButton(onClick = a::inspect, enabled = a.fresh(plan)) { Text("Preview") }
                    Button(onClick = a::apply, enabled = a.fresh(plan)) { Text("Apply") }
                }
            } else {
                if (a.paused) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = a::discard, enabled = !a.working) { Text("Discard") }
                        Text("Continue uses up to ${a.requestBudget} more billable requests with the same inputs.",fontSize=12.sp)
                    }
                } else {
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (mode in listOf(PickMode.FACE, PickMode.BODY, PickMode.EDGE, PickMode.AUTO)) {
                            FilterChip(selected = Cad.pickMode == mode && !Cad.measure, enabled = enabled, onClick = {
                                focus.clearFocus()
                                Cad.measure = false
                                Cad.pickMode = mode
                            }, label = { Text(mode.title) })
                        }
                        TextButton(onClick = { Cad.selection.clear(); Cad.push() }, enabled = enabled && picks.isNotEmpty()) { Text("Clear") }
                    }
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(a.allowFollowups && !a.readOnly, { a.allowFollowups = !a.allowFollowups },
                            label = { Text(if (a.requestBudget == 1) "Single request" else "Auto · up to ${a.requestBudget} calls") },
                            enabled = enabled && !a.readOnly)
                        FilterChip(a.shareSelection, { a.shareSelection = !a.shareSelection }, label = { Text(if (a.automatic) "Only body" else "Picks (${picks.size})") }, enabled = enabled)
                        FilterChip(a.readOnly, { a.readOnly = !a.readOnly }, label = { Text("Read only") }, enabled = enabled)
                        FilterChip(a.shareSummary, { a.shareSummary = !a.shareSummary }, label = { Text("Dimensions") }, enabled = enabled)
                        FilterChip(a.shareView, { a.shareView = !a.shareView }, label = { Text("View") }, enabled = enabled)
                        FilterChip(a.hasPhoto, { if (a.hasPhoto) a.reference(null) else {
                            photoFor = Cad.design.uid
                            photo.launch("image/*")
                        } },
                            label = { Text(if (a.hasPhoto) "Remove photo" else "+ Photo") }, enabled = enabled)
                        FilterChip(a.historyEnabled, { a.historyEnabled = !a.historyEnabled }, label = { Text("Chat history") }, enabled = enabled)
                    }
                }
                Row(Modifier.fillMaxWidth().padding(bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(a.draft, { if (it.length <= 6000) a.draft = it },
                        enabled = !a.working, modifier = Modifier.weight(1f), maxLines = 3,
                        placeholder = { Text(if (a.paused) "Optional details" else if (a.readOnly) "Ask about the design" else "Describe a change") })
                    if (a.canStop) OutlinedButton(onClick = a::stop) { Text("Stop") }
                    else Button(onClick = { focus.clearFocus(); a.send() }, enabled = a.canSend) { Text(if (a.paused) "Continue" else "Send") }
                }
            }
        }
    }
}

@Composable
private fun Settings(a: AssistantController) {
    val previous = a.provider
    var format by remember { mutableStateOf(previous?.format ?: Protocol.CHAT) }
    var endpoint by remember { mutableStateOf(previous?.endpoint ?: format.example) }
    var model by remember { mutableStateOf(previous?.model.orEmpty()) }
    var secret by remember { mutableStateOf(previous?.secret.orEmpty()) }
    var outputLimit by remember { mutableStateOf(previous?.outputLimit ?: Provider.DEFAULT_OUTPUT) }
    var keep by remember { mutableStateOf(a.remembered) }
    fun close() { if (!a.settingsBusy) a.setup = false }
    Dialog(onDismissRequest = { close() }, properties = DialogProperties(usePlatformDefaultWidth = false,
        securePolicy = androidx.compose.ui.window.SecureFlagPolicy.SecureOn)) {
        Surface(Modifier.padding(12.dp).widthIn(max = 500.dp).fillMaxWidth().imePadding(), shape = MaterialTheme.shapes.large) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Connect a model", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Text("Use your provider’s full HTTPS URL and a model with tool support. Your provider may charge for requests.", fontSize = 13.sp)
                for (protocol in Protocol.entries) {
                    FilterChip(format == protocol, {
                        if (format != protocol) {
                            format = protocol
                            endpoint = protocol.example
                            model = ""
                            secret = ""
                        }
                    }, label = { Text(protocol.title) }, enabled = !a.settingsBusy)
                }
                OutlinedTextField(endpoint, {
                    if (endpoint != it) secret = ""
                    endpoint = it
                }, label = { Text("Full endpoint URL") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(), enabled = !a.settingsBusy)
                OutlinedTextField(model, { model = it }, label = { Text("Model ID") },
                    singleLine = true, modifier = Modifier.fillMaxWidth(), enabled = !a.settingsBusy)
                if (format != Protocol.CHAT) {
                    Text("Output tokens per reply",fontWeight=FontWeight.Bold,fontSize=14.sp)
                    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                        for (cap in Provider.limits) FilterChip(outputLimit==cap,{outputLimit=cap},
                            label={ Text("${cap/1024}k") },enabled = !a.settingsBusy)
                    }
                    Text("Higher limits allow longer replies and may cost more. Choose a limit your model supports.",fontSize=12.sp)
                }
                OutlinedTextField(secret, { secret = it }, label = { Text("API key if required") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    visualTransformation = PasswordVisualTransformation(), singleLine = true,
                    modifier = Modifier.fillMaxWidth(), enabled = !a.settingsBusy)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(keep, { keep = it }, enabled = !a.settingsBusy)
                    Text("Remember on this device", fontSize = 14.sp)
                }
                Text("Send shares your prompt, up to six prior exchanges when enabled, and checked attachments. Picks share geometry and approximate dimensions. View shares the 3D canvas. Original CAD files stay on the phone. Only Apply changes the design.", fontSize = 13.sp)
                Text("With Picks on, a single visible body is shared automatically when nothing is picked. The model can request measurements and face or edge geometry for shared parts. Turn off Picks to withhold them.", fontSize = 12.sp)
                Text("Auto checks a temporary model in stages. Each Send or Continue can make up to ${CommandBook.MAX_CALLS} billable requests, including retries and repeated attachments. With Picks on, measurements of new and picked parts can be shared. Tap Auto for a single request. New chat discards drafts.", fontSize = 12.sp)
                if (a.settingsError.isNotBlank()) Text(a.settingsError, color = MaterialTheme.colorScheme.error)
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Button(onClick = {
                        val p = runCatching { Provider(format, endpoint.trim(), model.trim(), secret.trim(),outputLimit) }.getOrNull()
                        if (p == null) a.settingsError = "Enter an HTTPS URL with a path, a model ID and a valid key if required."
                        else a.configure(p, keep)
                    }, enabled = !a.settingsBusy) { Text("Use provider") }
                    TextButton(onClick = { close() }, enabled = !a.settingsBusy) { Text("Cancel") }
                    TextButton(onClick = { a.configure(null, false) }, enabled = !a.settingsBusy) { Text("Forget") }
                }
            }
        }
    }
}
