package com.gluform.app.assistant

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.gluform.app.Cad
import com.gluform.app.PickMode

@Composable
internal fun rememberAssistant(): AssistantController {
    val context = LocalContext.current
    // Process-wide on purpose. A paid job must not end with this screen.
    val a = remember { AssistantController.get(context) }
    LaunchedEffect(Cad.design) { a.designChanged() }
    BackHandler(a.visible && !a.setup) { a.visible = false }
    if (a.setup) Settings(a)
    return a
}

@Composable private fun Note(text: String) = Text(text,fontSize = 13.sp,color = MaterialTheme.colorScheme.onSurfaceVariant)
@Composable private fun Heading(text: String) = Text(text,fontSize = 16.sp,fontWeight = FontWeight.Bold)

@Composable
private fun RowScope.Choice(title: String, on: Boolean, tap: () -> Unit) {
    OutlinedButton(onClick = tap,modifier = Modifier.weight(1f).fillMaxHeight().heightIn(min = 52.dp).semantics { stateDescription = if (on) "Selected" else "Not selected" },
        shape = MaterialTheme.shapes.medium,contentPadding = PaddingValues(6.dp,6.dp),
        border = BorderStroke(if (on) 2.dp else 1.dp,if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline),
        colors = ButtonDefaults.outlinedButtonColors(containerColor = if (on) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface)) {
        Text(title,fontSize = 14.sp,fontWeight = FontWeight.Bold,textAlign = TextAlign.Center)
    }
}

@Composable
private fun Option(title: String, detail: String, on: Boolean, set: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { Text(title,fontSize = 14.sp); Note(detail) }
        Switch(on,set)
    }
}

/** The one place that starts paid work, so the notification question is never skipped. */
@Composable
private fun rememberPaidAction(a: AssistantController): (() -> Unit) -> Unit {
    val context = LocalContext.current
    var next by remember { mutableStateOf<(() -> Unit)?>(null) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { next?.invoke(); next = null }
    return { action ->
        val granted = Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (granted || a.askedNotifications) action() else {
            a.askedNotifications = true
            next = action
            ask.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

@Composable
internal fun AssistantPanel(a: AssistantController, modifier: Modifier) {
    val job = a.job
    val paid = rememberPaidAction(a)
    var exporting by rememberSaveable { mutableStateOf<String?>(null) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val id = exporting
        exporting = null
        if (uri != null && id != null) a.exportCopy(id,uri)
    }
    val saveCopy: (Job) -> Unit = { exporting = it.id; export.launch("GLUform-AI-part.sc") }
    var deleting by remember { mutableStateOf<Job?>(null) }
    deleting?.let { item ->
        AlertDialog(onDismissRequest = { deleting = null },title = { Text("Delete this AI work?") },
            text = { Text("“${item.title}” cost ${item.spend.label()}. Deleting it cannot be undone. Anything already added to a design stays there.") },
            confirmButton = { TextButton(onClick = { a.delete(item); deleting = null }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Keep") } })
    }
    Surface(modifier,tonalElevation = 3.dp) {
        Column(Modifier.fillMaxSize().padding(horizontal = 14.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp),verticalAlignment = Alignment.CenterVertically) {
                Text(when {
                    job == null -> "AI assistant"
                    a.working -> if (job.kind == JobKind.ASK) "Answering" else "Working on your part"
                    job.state == JobState.PLANNED -> "Plan and price"
                    a.pending != null && job.state == JobState.READY -> "Ready to review"
                    a.pending != null -> "Checked steps so far"
                    job.state == JobState.ANSWERED -> "Answer"
                    else -> "Paused"
                },Modifier.weight(1f),fontWeight = FontWeight.Bold,fontSize = 17.sp,maxLines = 1,overflow = TextOverflow.Ellipsis)
                if (a.canUndo) TextButton(onClick = a::undo) { Text("Undo") }
                if (job != null && !a.working) TextButton(onClick = a::close) { Text(if (job.state == JobState.ANSWERED) "Done" else "Save for later") }
                if (!a.working) TextButton(onClick = { a.settingsError = ""; a.settingsNote = ""; a.setup = true }) { Text("Settings") }
            }
            HorizontalDivider()
            when {
                job != null && a.working -> Running(a,job)
                job == null -> Request(a,paid,saveCopy) { deleting = it }
                job.state == JobState.PLANNED -> Approve(a,job,paid) { deleting = job }
                a.pending != null -> Review(a,job,paid,saveCopy)
                job.state == JobState.ANSWERED -> Answer(job)
                else -> Paused(a,job,paid,saveCopy) { deleting = job }
            }
        }
    }
}

@Composable
private fun ColumnScope.Body(content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),content = content)

@Composable
private fun ColumnScope.Request(a: AssistantController, paid: (() -> Unit) -> Unit, saveCopy: (Job) -> Unit, delete: (Job) -> Unit) {
    val focus = LocalFocusManager.current
    val picks = Cad.selection.toList()
    var more by rememberSaveable { mutableStateOf(false) }
    var past by rememberSaveable { mutableStateOf(false) }
    var replacing by remember { mutableStateOf<Job?>(null) }
    val photo = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri -> if (uri != null) a.reference(uri) }
    replacing?.let { item ->
        AlertDialog(onDismissRequest = { replacing = null },title = { Text("Open this saved work?") },
            text = { Text("Your open design has unsaved changes, and this replaces it on screen. Save your design first if you want to keep it.") },
            confirmButton = { TextButton(onClick = { a.open(item); replacing = null }) { Text("Open anyway") } },
            dismissButton = { TextButton(onClick = { replacing = null }) { Text("Go back") } })
    }
    Body {
        if (a.status.isNotBlank()) Text(a.status,fontSize = 14.sp,color = MaterialTheme.colorScheme.primary)
        if (a.provider == null) Text("Open Settings to connect Claude first.",fontSize = 14.sp)
        val waiting = a.saved.filter { it.state in setOf(JobState.PAUSED,JobState.READY,JobState.PLANNED) }
        if (waiting.isNotEmpty() && !past) TextButton(onClick = { past = true }) { Text("You have ${waiting.size} unfinished AI " + if (waiting.size == 1) "job" else "jobs") }
        Text("What do you want to do?",fontSize = 14.sp)
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min),horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Choice("Make something new",a.kind == JobKind.NEW) { a.kind = JobKind.NEW }
            Choice("Change this part",a.kind == JobKind.CHANGE) { a.kind = JobKind.CHANGE }
            Choice("Ask a question",a.kind == JobKind.ASK) { a.kind = JobKind.ASK }
        }
        Note(when (a.kind) {
            JobKind.NEW -> "Describe the part and its size."
            JobKind.CHANGE -> "Tap the part first, then describe the change."
            JobKind.ASK -> "Your design will not change."
        })
        if (a.kind != JobKind.NEW) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(when {
                    Cad.scene.bodies.isEmpty() -> "There is no part in this design yet."
                    picks.isNotEmpty() -> "Selected: " + picks.take(4).joinToString(", ") { it.label } + if (picks.size > 4) " and ${picks.size-4} more" else ""
                    a.automatic -> "Using the only part in your design."
                    else -> "Nothing selected. Tap a part above."
                },Modifier.weight(1f),fontSize = 13.sp)
                if (picks.isNotEmpty()) TextButton(onClick = { Cad.selection.clear(); Cad.push() }) { Text("Unselect") }
            }
        }
        OutlinedTextField(a.draft,{ if (it.length <= 6000) a.draft = it },Modifier.fillMaxWidth().testTag("request"),enabled = !a.working,minLines = 2,maxLines = 6,
            placeholder = { Text(when (a.kind) {
                JobKind.NEW -> "Example: a tube 40 mm long, 20 mm wide, with 3 mm walls"
                JobKind.CHANGE -> "Example: drill a 3 mm hole through the center"
                JobKind.ASK -> "Example: how thick is this wall?"
            }) })
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            TextButton(onClick = { if (a.hasPhoto) a.reference(null) else photo.launch("image/*") }) { Text(if (a.hasPhoto) "Remove photo" else "Add photo") }
            TextButton(onClick = { more = !more }) { Text(if (more) "Fewer options" else "More options") }
            if (a.saved.isNotEmpty()) TextButton(onClick = { past = !past }) { Text("Saved AI work (${a.saved.size})") }
        }
        if (more) {
            Text("When you tap the model, select:",fontSize = 14.sp)
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for ((mode,label) in listOf(PickMode.AUTO to "Best guess",PickMode.BODY to "Whole part",PickMode.FACE to "One side",PickMode.EDGE to "One edge"))
                    FilterChip(Cad.pickMode == mode && !Cad.measure,{ focus.clearFocus(); Cad.measure = false; Cad.pickMode = mode },label = { Text(label) })
            }
            Option("Plan bigger parts first","Claude writes a short plan, so the price is more accurate. One small paid call.",a.planFirst) { a.planFirst = it }
            Option("Let Claude measure your parts","Shares the size and shape of what you selected. Usually needed.",a.shareSelection) { a.shareSelection = it }
            Option("Share the whole design's sizes","Overall size and recent steps.",a.shareSummary) { a.shareSummary = it }
            Option("Send a picture of the screen","Only the 3D view, for this request.",a.shareView) { a.shareView = it }
            Option("Remember recent requests","Includes your last few questions and results.",a.historyEnabled) { a.historyEnabled = it }
        }
        if (past) for (item in a.saved) {
            HorizontalDivider()
            Text(item.title,fontSize = 14.sp,fontWeight = FontWeight.Bold)
            Note(when (item.state) {
                JobState.READY -> "Ready to add"
                JobState.APPLIED -> "Added to a design"
                JobState.ANSWERED -> "Answered"
                JobState.PLANNED -> "Waiting for your OK"
                else -> "Paused after ${item.steps} steps"
            } + " · ${item.spend.label()} · ${DateUtils.getRelativeTimeSpanString(item.created)}")
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                TextButton(onClick = { if (item.state != JobState.ANSWERED && a.replacesWork(item)) replacing = item else a.open(item) }) { Text("Open") }
                if (a.copyOf(item) != null) TextButton(onClick = { saveCopy(item) }) { Text("Save as .sc") }
                TextButton(onClick = { delete(item) }) { Text("Delete") }
            }
        }
    }
    a.blocker?.let { Note(it) }
    Button(onClick = { focus.clearFocus(); if (a.kind == JobKind.ASK || a.needsPlan) paid { a.begin() } else a.begin() },enabled = a.canStart,
        modifier = Modifier.fillMaxWidth().testTag("start")) {
        Text(if (a.kind == JobKind.ASK) "Ask" else if (a.needsPlan) "See plan and price" else "See price")
    }
    Note(when {
        a.kind == JobKind.ASK -> a.askEstimate.label()
        a.needsPlan -> "Writing the plan: ${a.planEstimate.label().replaceFirstChar { it.lowercase() }}. Nothing is built until you say so."
        else -> "Free. Nothing is sent until you say so."
    })
    Spacer(Modifier.height(8.dp))
}

@Composable
private fun Reply(a: AssistantController, hint: String) =
    OutlinedTextField(a.reply,{ if (it.length <= 3000) a.reply = it },Modifier.fillMaxWidth().testTag("reply"),minLines = 1,maxLines = 4,placeholder = { Text(hint) })

@Composable
private fun ColumnScope.Approve(a: AssistantController, job: Job, paid: (() -> Unit) -> Unit, delete: () -> Unit) {
    a.revision
    val focus = LocalFocusManager.current
    Body {
        Text(job.question,fontSize = 14.sp)
        if (job.plan.isNotBlank()) { Heading("The plan"); SelectionContainer { Text(job.plan,fontSize = 14.sp) } }
        Heading("The price")
        Text(job.estimate?.label().orEmpty(),fontSize = 16.sp)
        Note((if ((job.estimate?.basedOn ?: 0) > 0) "Based on your last ${job.estimate?.basedOn} jobs. " else "An early guess. It gets better as you finish jobs. ") +
            "It may go over. You can stop at any time and keep the finished steps." + if (job.spend.calls > 0) " Spent so far: ${job.spend.label()}." else "")
        if (!a.attached) Note("The design changed after this was made. Open it again from Saved AI work.")
        Reply(a,"Anything to change? This is free.")
    }
    Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = delete) { Text("Delete") }
        Button(onClick = { focus.clearFocus(); paid { a.proceed() } },enabled = a.attached && a.blocker == null,modifier = Modifier.weight(1f).testTag("approve")) { Text("Start building") }
    }
    Spacer(Modifier.height(8.dp))
}

@Composable
private fun Progress(job: Job) {
    job.draft.notes.forEach { note -> Text("✓ " + note.substringBefore('.').ifBlank { "Step checked" }.take(90),fontSize = 14.sp) }
}

@Composable
private fun ColumnScope.Running(a: AssistantController, job: Job) {
    a.revision
    LinearProgressIndicator(Modifier.fillMaxWidth())
    Body {
        Text(a.status,fontSize = 14.sp,color = MaterialTheme.colorScheme.primary)
        if (job.kind != JobKind.ASK) Progress(job)
        Heading(job.spend.label() + " so far")
        if (job.state != JobState.PLANNING) job.estimate?.let { Note("Estimate: ${it.label().replaceFirstChar { c -> c.lowercase() }}") }
        val over = job.estimate?.high?.let { job.spend.priced && job.spend.cost > it } == true
        if (over) Text("This is over the estimate. It will keep going unless you stop it.",fontSize = 14.sp)
        Note("You can use other apps. GLUform keeps working and will notify you.")
    }
    OutlinedButton(onClick = a::stop,enabled = !a.stopping,modifier = Modifier.fillMaxWidth().testTag("stop")) { Text(if (a.stopping) "Stopping…" else "Stop and keep work") }
    Spacer(Modifier.height(8.dp))
}

@Composable
private fun ColumnScope.Review(a: AssistantController, job: Job, paid: (() -> Unit) -> Unit, saveCopy: (Job) -> Unit) {
    a.revision
    val plan = a.pending ?: return
    val focus = LocalFocusManager.current
    var details by rememberSaveable { mutableStateOf(false) }
    Body {
        if (a.status.isNotBlank()) Text(a.status,fontSize = 14.sp,color = MaterialTheme.colorScheme.primary)
        if (job.message.isNotBlank()) SelectionContainer { Text(job.message,fontSize = 14.sp) }
        Text("Cost: ${job.spend.label()}",fontSize = 14.sp)
        job.estimate?.let { Note("Estimate was ${it.label().replaceFirstChar { c -> c.lowercase() }}") }
        Note("The view above shows a preview. Drag to turn it and pinch to zoom.")
        if (!a.attached) Text("Your design changed, so this can't be added to it. Open it again from Saved AI work, or save it as its own .sc file.",fontSize = 14.sp)
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            TextButton(onClick = { details = !details }) { Text(if (details) "Hide steps" else "Show all ${plan.descriptions.size} steps") }
            if (a.copyOf(job) != null) TextButton(onClick = { saveCopy(job) }) { Text("Save as .sc") }
            if (Cad.ghost == null) TextButton(onClick = a::review) { Text("Show preview") }
        }
        if (details) plan.descriptions.forEachIndexed { i,s -> Text("${i+1}. $s",fontSize = 13.sp) }
        Reply(a,"Want something different? Describe it here.")
    }
    Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (a.reply.isNotBlank()) Button(onClick = { focus.clearFocus(); paid { a.proceed() } },enabled = a.fresh(plan),modifier = Modifier.weight(1f)) { Text("Ask Claude to change it · paid") }
        else {
            if (job.state != JobState.READY) OutlinedButton(onClick = a::back) { Text("Back") }
            Button(onClick = a::apply,enabled = a.fresh(plan),modifier = Modifier.weight(1f).testTag("apply")) { Text("Add to my design") }
        }
    }
    Spacer(Modifier.height(8.dp))
}

@Composable
private fun ColumnScope.Paused(a: AssistantController, job: Job, paid: (() -> Unit) -> Unit, saveCopy: (Job) -> Unit, delete: () -> Unit) {
    a.revision
    val focus = LocalFocusManager.current
    Body {
        SelectionContainer { Text(job.message.ifBlank { a.status },fontSize = 14.sp) }
        Progress(job)
        Text("Cost so far: ${job.spend.label()}",fontSize = 14.sp)
        job.estimate?.let { Note("Estimate: ${it.label().replaceFirstChar { c -> c.lowercase() }}") }
        if (!a.attached) Text("Your design changed after this started. Open it again from Saved AI work.",fontSize = 14.sp)
        Reply(a,"Add a detail or answer Claude (optional)")
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            if (job.steps > 0) TextButton(onClick = a::useChecked,enabled = a.attached) { Text("Use what's done · free") }
            if (a.copyOf(job) != null) TextButton(onClick = { saveCopy(job) }) { Text("Save as .sc") }
            TextButton(onClick = delete) { Text("Delete") }
        }
    }
    Button(onClick = { focus.clearFocus(); paid { a.proceed() } },enabled = a.attached && a.blocker == null && a.provider != null,
        modifier = Modifier.fillMaxWidth().testTag("continue")) { Text("Continue · paid") }
    Spacer(Modifier.height(8.dp))
}

@Composable
private fun ColumnScope.Answer(job: Job) = Body {
    Text(job.question,fontSize = 14.sp,fontWeight = FontWeight.Bold)
    SelectionContainer { Text(job.message,fontSize = 15.sp) }
    Note("Cost: ${job.spend.label()}")
}

@Composable
private fun Settings(a: AssistantController) {
    val previous = a.provider
    var format by remember { mutableStateOf(previous?.format ?: Protocol.MESSAGES) }
    var endpoint by remember { mutableStateOf(previous?.endpoint ?: format.example) }
    var model by remember { mutableStateOf(previous?.model ?: "claude-sonnet-5-6") }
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
                Text("What gets sent: your words, and the size and shape of the parts you select. Your design file stays on this phone. Nothing is added to your design until you approve it.",fontSize = 13.sp)
                a.month?.let { month ->
                    Text("What you have spent",fontWeight = FontWeight.Bold,fontSize = 14.sp)
                    Text("This month: ${month.label()}\nAll time: ${a.allTime?.label()}",fontSize = 14.sp)
                    val links = LocalUriHandler.current
                    Text("Worked out from Anthropic's prices on ${Prices.CHECKED}, for calls made in this app only. Interrupted calls are estimated.",fontSize = 12.sp)
                    TextButton(onClick = { links.openUri("https://platform.claude.com/") }) { Text("See the exact bill in Claude Console") }
                }
                if (a.settingsError.isNotBlank()) Text(a.settingsError, color = MaterialTheme.colorScheme.error)
                if (a.settingsNote.isNotBlank()) Text(a.settingsNote, fontSize = 13.sp)
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    fun typed(): Provider? {
                        a.settingsNote = ""
                        a.settingsError = ""
                        val p = runCatching { Provider(format, endpoint.trim(), model.trim(), secret.trim(),outputLimit) }.getOrNull()
                        if (p == null) a.settingsError = "Enter an HTTPS URL with a path, a model ID and a valid key if required."
                        return p
                    }
                    Button(onClick = { typed()?.let { a.configure(it, keep) } }, enabled = !a.settingsBusy) { Text("Use provider") }
                    OutlinedButton(onClick = { typed()?.let { a.testConnection(it) } }, enabled = !a.settingsBusy) { Text("Test · 1 small paid call") }
                    TextButton(onClick = { close() }, enabled = !a.settingsBusy) { Text("Cancel") }
                    TextButton(onClick = { a.configure(null, false) }, enabled = !a.settingsBusy) { Text("Forget") }
                }
            }
        }
    }
}
