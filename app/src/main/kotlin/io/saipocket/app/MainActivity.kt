package io.saipocket.app

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS
import android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import io.saipocket.core.ERROR_PREFIX
import java.text.DateFormat
import java.util.Date
import io.saipocket.core.Row as ChatRow

class MainActivity : ComponentActivity() {
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
    private val storage = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (!allowed) openAppSettings() // refused for good, Android does not ask again: the switch is only there
    }

    private fun openAppSettings() = startActivity(Intent(ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()))

    private fun openStorageSettings(engine: Engine) = when {
        Build.VERSION.SDK_INT >= 30 -> startActivity(Intent(ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, "package:$packageName".toUri()))
        engine.sharedStorage() -> openAppSettings()
        else -> storage.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }

    override fun onResume() {
        super.onResume()
        (application as SaiApp).resumes.intValue++
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(SystemBarStyle.dark(0), SystemBarStyle.dark(0))
        val engine = (application as SaiApp).engine
        // asked once at the first start: without it the approval call-back from the background is silent
        if (savedInstanceState == null && Build.VERSION.SDK_INT >= 33) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        setContent {
            App(engine) { openStorageSettings(engine) }
        }
    }

    /** The microphone never stays open behind another app. */
    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) (application as SaiApp).voice.stop()
    }
}

enum class Page { CHAT, CHATS, SETUP }

@Composable
fun App(engine: Engine, start: Page = Page.CHAT, openStorageSettings: () -> Unit) {
    var page by rememberSaveable { mutableStateOf(start) }
    BackHandler(page != Page.CHAT) { page = Page.CHAT }
    Box(Modifier.fillMaxSize().carbonBody().windowInsetsPadding(WindowInsets.safeDrawing.union(WindowInsets.ime)).padding(8.dp)) {
        when (page) {
            Page.CHAT -> ChatPage(engine, { page = Page.CHATS }, { page = Page.SETUP })
            Page.CHATS -> ChatsPage(engine) { page = Page.CHAT }
            Page.SETUP -> SetupPage(engine, openStorageSettings) { page = Page.CHAT }
        }
    }
}

@Composable
fun Header(title: String, led: Boolean, status: String, buttons: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().plate(1).padding(horizontal = 22.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Led(led)
        Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
            BasicText(title.uppercase(), style = Carbon.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (status.isNotEmpty()) BasicText(status, style = Carbon.mono.copy(color = Carbon.engraving), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        buttons()
    }
}

// --- chat ---

@Composable
private fun ChatPage(engine: Engine, openChats: () -> Unit, openSetup: () -> Unit) {
    val state by engine.state.collectAsState()
    var input by rememberSaveable { mutableStateOf("") }
    var problem by remember { mutableStateOf("") }
    var adding by rememberSaveable { mutableStateOf(false) }
    val connection = engine.settings.current
    val voice = (LocalContext.current.applicationContext as SaiApp).voice
    val talk by voice.state.collectAsState()
    val startVoice = rememberVoiceStart(voice) { problem = it }
    BackHandler(talk.phase != Phase.OFF) { voice.stop() }
    val picker = rememberAttachmentPicker(engine) { adding = false; problem = it }

    Column(Modifier.fillMaxSize(), Arrangement.spacedBy(8.dp)) {
        val limit = state.contextLimit
        val tokens = if (state.usedTokens == 0) "" else if (limit != null) "${state.usedTokens * 100L / limit}% of context" else "${state.usedTokens} tokens"
        Header(connection?.name ?: "SaiPocket", state.running, state.status.ifEmpty { tokens.ifEmpty { connection?.model.orEmpty() } }) {
            LedButton("Chats", enabled = !state.running && talk.phase == Phase.OFF, onClick = openChats)
            LedButton("Setup", enabled = !state.running && talk.phase == Phase.OFF, onClick = openSetup)
        }
        Messages(state, Modifier.weight(1f).fillMaxWidth())
        val pending = state.pending
        if (pending != null) Approval(pending) { engine.decide(pending, it) }
        else if (talk.phase != Phase.OFF) VoicePanel(voice, talk)
        else Column(Modifier.fillMaxWidth().plate(2).padding(horizontal = 22.dp, vertical = 14.dp)) {
            if (problem.isNotEmpty()) BasicText(problem, Modifier.padding(bottom = 8.dp), Carbon.body.copy(color = Carbon.amber))
            if (state.draftNote.isNotEmpty()) BasicText(state.draftNote, Modifier.padding(bottom = 8.dp), Carbon.mono.copy(color = Carbon.amber))
            for (path in state.draft) AttachmentLine(path) { LedButton("✕", description = "Remove ${java.io.File(path).name}", minWidth = 48.dp) { engine.detach(path) } }
            if (adding) Row(Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
                LedButton("File", Modifier.weight(1f)) { picker.files() }
                LedButton("Gallery", Modifier.weight(1.25f)) { picker.gallery() }
                LedButton("Camera", Modifier.weight(1.2f)) { picker.camera() }
            }
            Row(verticalAlignment = Alignment.Bottom) {
                LedButton(if (adding) "–" else "+", description = "Add a file or a picture", minWidth = 48.dp) { adding = !adding }
                DisplayField(input, { input = it; problem = "" }, Modifier.weight(1f).padding(horizontal = 4.dp), "Task for the agent", singleLine = false)
                if (state.running) LedButton("Stop") { engine.stop() }
                else if (input.isBlank() && state.draft.isEmpty()) LedButton("Voice", description = "Talk with the agent") {
                    problem = if (connection == null || connection.model.isBlank()) "Add a server and choose a model in Setup first" else ""
                    if (problem.isEmpty()) startVoice()
                } else LedButton("Send") {
                    problem = engine.send(input).orEmpty()
                    if (problem.isEmpty()) input = ""
                }
            }
        }
    }
}

@Composable
private fun Messages(state: UiState, modifier: Modifier) {
    val list = rememberLazyListState()
    // follow the text while the user is at the bottom; scrolling up stops it
    var follow by remember(state.chatId) { mutableStateOf(true) }
    LaunchedEffect(list) {
        snapshotFlow { list.isScrollInProgress }.collect { moving -> if (!moving) follow = !list.canScrollForward }
    }
    val lastIsUser = state.rows.lastOrNull()?.role == "user"
    LaunchedEffect(state.rows.size, state.live.length, state.liveReasoning.length) {
        val count = list.layoutInfo.totalItemsCount
        if ((follow || lastIsUser) && count > 0) list.scrollToItem(count - 1, Int.MAX_VALUE / 2)
    }
    SelectionContainer(modifier.display()) {
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 14.dp), list, verticalArrangement = Arrangement.spacedBy(14.dp)) {
            item { Spacer(Modifier) }
            if (state.rows.isEmpty()) item {
                BasicText("Ready. The agent reads files on its own and asks before it writes or runs a command. Add files and photos with +.", style = Carbon.body.copy(color = Carbon.dim))
            }
            itemsIndexed(state.rows) { _, row -> Message(row) }
            if (state.liveReasoning.isNotEmpty() && state.live.isEmpty()) item { BasicText(state.liveReasoning.takeLast(600), style = Carbon.mono) }
            if (state.live.isNotEmpty()) item { BasicText(markdown(state.live), style = Carbon.body) }
            item { Spacer(Modifier) }
        }
    }
}

@Composable
private fun Message(row: ChatRow) {
    when (row.role) {
        "user" -> Column {
            BasicText("YOU", style = Carbon.label)
            if (row.content.isNotEmpty()) BasicText(row.content, style = Carbon.body.copy(color = androidx.compose.ui.graphics.Color(0xFFE4FFF2)))
            for (path in row.attachments) AttachmentLine(path)
        }
        "assistant" -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (row.reasoning.isNotBlank()) Fold("Reasoning", row.reasoning.trim(), Carbon.dim)
            if (row.content.isNotBlank()) BasicText(markdown(row.content.trim()), style = Carbon.body)
        }
        "tool" -> Fold(
            row.toolName + " " + row.toolArguments.replace('\n', ' ').take(80), row.toolArguments + "\n\n" + row.content,
            if (row.content.startsWith(ERROR_PREFIX)) Carbon.red else Carbon.dim,
        )
        "note" -> BasicText(row.content, style = Carbon.mono.copy(color = Carbon.amber))
    }
}

/** One line that opens on a tap. */
@Composable
private fun Fold(title: String, text: String, color: androidx.compose.ui.graphics.Color) {
    var open by remember { mutableStateOf(false) }
    Column {
        BasicText((if (open) "▾ " else "▸ ") + title, Modifier.fillMaxWidth().clickable { open = !open }.padding(vertical = 6.dp),
            Carbon.mono.copy(color = color), maxLines = if (open) 3 else 1, overflow = TextOverflow.Ellipsis)
        if (open) BasicText(text, style = Carbon.mono)
    }
}

@Composable
private fun Approval(pending: Pending, decide: (Boolean) -> Unit) {
    Column(Modifier.fillMaxWidth().plate(3).padding(horizontal = 22.dp, vertical = 16.dp), Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Led(true, color = Carbon.amber)
            BasicText("ALLOW ${pending.tool.uppercase()}?", Modifier.padding(start = 8.dp), Carbon.label.copy(color = Carbon.amber))
        }
        // everything is shown: what is approved must be what runs
        Column(Modifier.fillMaxWidth().heightIn(max = 280.dp).display().padding(12.dp).verticalScroll(rememberScrollState())) {
            for ((name, value) in pending.arguments) {
                BasicText(name, style = Carbon.mono)
                BasicText(value, Modifier.padding(bottom = 8.dp), Carbon.mono.copy(color = Carbon.text))
            }
        }
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp)) {
            LedButton("Deny", Modifier.weight(1f)) { decide(false) }
            LedButton("Allow", Modifier.weight(1f)) { decide(true) }
        }
    }
}

// --- list of chats ---

@Composable
private fun ChatsPage(engine: Engine, back: () -> Unit) {
    val state by engine.state.collectAsState()
    var deleting by remember { mutableStateOf<String?>(null) }
    val dates = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    Column(Modifier.fillMaxSize(), Arrangement.spacedBy(8.dp)) {
        Header("Chats", false, "") {
            LedButton("New") { engine.newChat(); back() }
            LedButton("Back", onClick = back)
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth().display().padding(horizontal = 14.dp)) {
            if (state.chats.isEmpty()) item { BasicText("No chats yet", Modifier.padding(vertical = 16.dp), Carbon.body.copy(color = Carbon.dim)) }
            items(state.chats, key = { it.id }) { chat ->
                Row(Modifier.fillMaxWidth().clickable { engine.openChat(chat.id); back() }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Led(chat.id == state.chatId)
                    Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                        BasicText(chat.title, style = Carbon.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        BasicText(dates.format(Date(chat.updated)), style = Carbon.mono)
                    }
                    val sure = deleting == chat.id
                    LedButton(if (sure) "Sure?" else "Del", description = "Delete ${chat.title}") {
                        if (sure) engine.deleteChat(chat.id) else deleting = chat.id
                    }
                }
            }
        }
    }
}

// --- text ---

/** Just enough Markdown for a small screen: code, bold, headings. */
fun markdown(text: String): AnnotatedString = buildAnnotatedString {
    val code = SpanStyle(fontFamily = FontFamily.Monospace, color = Carbon.led, fontSize = Carbon.mono.fontSize)
    var fenced = false
    text.lines().forEachIndexed { i, line ->
        if (line.trimStart().startsWith("```")) {
            fenced = !fenced
            return@forEachIndexed
        }
        if (i > 0 && length > 0) append('\n')
        if (fenced) {
            pushStyle(code); append(line); pop()
            return@forEachIndexed
        }
        val heading = Regex("^#{1,6}\\s+").find(line)
        if (heading != null) pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
        val rest = if (heading != null) line.substring(heading.range.last + 1) else line
        var at = 0
        for (m in Regex("`([^`]+)`|\\*\\*(.+?)\\*\\*").findAll(rest)) {
            append(rest.substring(at, m.range.first))
            val bold = m.groupValues[2]
            pushStyle(if (bold.isNotEmpty()) SpanStyle(fontWeight = FontWeight.Bold) else code)
            append(bold.ifEmpty { m.groupValues[1] })
            pop()
            at = m.range.last + 1
        }
        append(rest.substring(at))
        if (heading != null) pop()
    }
}
