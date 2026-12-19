package io.saipocket.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.saipocket.core.Connection
import io.saipocket.core.LlmClient
import io.saipocket.core.LlmException
import io.saipocket.core.Searx
import io.saipocket.core.ServerUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

@Composable
fun SetupPage(engine: Engine, openStorageSettings: () -> Unit, back: () -> Unit) {
    val settings = engine.settings
    var connections by remember { mutableStateOf(settings.connections) }
    var currentId by remember { mutableStateOf(settings.current?.id.orEmpty()) }
    var editing by remember { mutableStateOf(if (connections.isEmpty()) blank() else null) }

    fun refresh() {
        connections = settings.connections
        currentId = settings.current?.id.orEmpty()
    }

    Column(Modifier.fillMaxSize(), Arrangement.spacedBy(8.dp)) {
        Header("Setup", false, "") { LedButton("Back", onClick = back) }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
            Plate("Servers", 4) {
                for (c in connections) Row(verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(1f).clickable { settings.currentId = c.id; refresh() }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Led(c.id == currentId)
                        Column(Modifier.padding(horizontal = 10.dp)) {
                            BasicText(c.name, style = Carbon.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            BasicText(c.model.ifEmpty { "no model chosen" }, style = Carbon.mono, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    LedButton("Edit", description = "Edit ${c.name}") { editing = c }
                }
                if (editing == null) LedButton("Add server") { editing = blank() }
            }
            editing?.let { c ->
                androidx.compose.runtime.key(c.id) {
                    ServerEditor(engine, c, isNew = connections.none { it.id == c.id }) { saved ->
                        if (saved != null) settings.currentId = saved
                        editing = null
                        refresh()
                    }
                }
            }
            VoicePlate(settings)
            SearchPlate(settings)
            OptionsPlate(settings)
            val app = LocalContext.current.applicationContext as SaiApp
            Plate("Files", 7) {
                val open = app.resumes.intValue >= 0 && engine.sharedStorage() // read again when the window comes back
                BasicText(if (open) "The agent can work with all shared files on the phone." else "The agent works only in its own folder.", style = Carbon.body)
                BasicText(engine.workspace().path, style = Carbon.mono)
                LedButton(if (open) "Change access" else "Open all files", onClick = openStorageSettings)
            }
        }
    }
}

private fun blank() = Connection(UUID.randomUUID().toString(), "", "", "")

@Composable
private fun Plate(title: String, seed: Int, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().plate(seed).padding(horizontal = 22.dp, vertical = 18.dp), Arrangement.spacedBy(10.dp)) {
        BasicText(title.uppercase(), style = Carbon.label)
        content()
    }
}

@Composable
private fun ServerEditor(engine: Engine, connection: Connection, isNew: Boolean, done: (String?) -> Unit) {
    val settings = engine.settings
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(connection.name) }
    var address by remember { mutableStateOf(connection.url) }
    var key by remember { mutableStateOf<String?>(null) } // null: the saved key stays
    var model by remember { mutableStateOf(connection.model) }
    var models by remember { mutableStateOf(emptyList<String>()) }
    var status by remember { mutableStateOf("") }
    var failed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var sure by remember { mutableStateOf(false) }
    val saved = settings.hasKey(connection.id)
    val url = runCatching { ServerUrl.normalize(address) }

    Plate(if (isNew) "New server" else "Edit server", 5) {
        DisplayField(name, { name = it }, hint = "Name (Claw, Home…)")
        DisplayField(address, { address = it; status = "" }, hint = "IP address or URL", keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
        url.getOrNull()?.let { BasicText("→ $it", style = Carbon.mono.copy(color = Carbon.engraving)) }
        DisplayField(key.orEmpty(), { key = it; status = "" }, hint = if (saved && key == null) "API key is saved, type to replace" else "API key (if the server needs one)",
            keyboard = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false), transform = PasswordVisualTransformation())
        if (url.getOrNull()?.let(ServerUrl::exposesKey) == true) {
            BasicText("This is plain http over the internet: the key and the chats can be read on the way. Use https.", style = Carbon.body.copy(color = Carbon.amber))
        }
        LedButton(if (busy) "Connecting…" else "Connect", Modifier.fillMaxWidth(), enabled = !busy && address.isNotBlank()) {
            url.onFailure { status = it.message.orEmpty(); failed = true }.onSuccess { base ->
                busy = true
                status = ""
                scope.launch {
                    val result = withContext(Dispatchers.IO) { runCatching { LlmClient(base, key ?: settings.key(connection.id)).listModels() } }
                    busy = false
                    result.onSuccess {
                        models = it
                        failed = it.isEmpty()
                        status = if (it.isEmpty()) "Connected, but the server lists no models" else "Connected. Choose a model:"
                        if (model !in it) model = it.singleOrNull().orEmpty()
                    }.onFailure {
                        failed = true
                        status = if (it is LlmException) it.message.orEmpty() else "Cannot connect: ${it.message}"
                    }
                }
            }
        }
        if (status.isNotEmpty()) BasicText(status, style = Carbon.body.copy(color = if (failed) Carbon.amber else Carbon.text))
        for (m in models) Row(Modifier.fillMaxWidth().clickable { model = m }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Led(m == model)
            BasicText(m, Modifier.padding(start = 10.dp), Carbon.mono.copy(color = if (m == model) Carbon.text else Carbon.dim))
        }
        if (models.isEmpty() && model.isNotEmpty()) BasicText("Model: $model", style = Carbon.mono)
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
            LedButton("Save", Modifier.weight(1f), enabled = url.isSuccess && model.isNotEmpty() && !busy) {
                val base = url.getOrThrow()
                settings.save(Connection(connection.id, name.trim().ifEmpty { base.substringAfter("://").substringBefore('/') }, base, model), key)
                done(connection.id)
            }
            LedButton("Cancel", Modifier.weight(1f)) { done(null) }
        }
        if (!isNew) LedButton(if (sure) "Delete for good?" else "Delete server", Modifier.fillMaxWidth()) {
            if (sure) {
                settings.delete(connection.id)
                done(null)
            } else sure = true
        }
    }
}

@Composable
private fun VoicePlate(settings: Settings) {
    val mouth = (LocalContext.current.applicationContext as SaiApp).mouth
    var language by remember { mutableStateOf(settings.voiceLanguage) }
    var status by remember { mutableStateOf(settings.voiceName) }
    Plate("Voice", 10) {
        DisplayField(language, { language = it; settings.voiceLanguage = it.trim(); settings.voiceName = ""; status = "" }, hint = "Language: ru-RU, en-US, de-DE")
        LedButton("Try next voice", Modifier.fillMaxWidth()) { status = mouth.nextVoice() }
        if (status.isNotEmpty()) BasicText(status, style = Carbon.mono)
    }
}

@Composable
private fun SearchPlate(settings: Settings) {
    val scope = rememberCoroutineScope()
    var address by remember { mutableStateOf(settings.searchUrl) }
    var id by remember { mutableStateOf<String?>(null) } // null: the saved one stays
    var secret by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf("") }
    var failed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val plain = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false)
    fun hint(saved: Boolean, name: String) = if (saved) "$name is saved" else "$name (optional)"

    Plate("Web search (SearXNG)", 8) {
        DisplayField(address, { address = it; status = "" }, hint = "IP address or URL", keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
        BasicText("Cloudflare Access service token, if the tunnel is closed with one:", style = Carbon.mono.copy(color = Carbon.engraving))
        DisplayField(id.orEmpty(), { id = it; status = "" }, hint = hint(id == null && settings.hasKey(Settings.SEARCH_ID), "Client ID"), keyboard = plain)
        DisplayField(secret.orEmpty(), { secret = it; status = "" }, hint = hint(secret == null && settings.hasKey(Settings.SEARCH_SECRET), "Client Secret"),
            keyboard = plain, transform = PasswordVisualTransformation())
        LedButton(if (busy) "Searching…" else "Save and test", Modifier.fillMaxWidth(), enabled = !busy) {
            id?.let { settings.saveKey(Settings.SEARCH_ID, it) }
            secret?.let { settings.saveKey(Settings.SEARCH_SECRET, it) }
            if (address.isBlank()) {
                settings.searchUrl = ""
                failed = false
                status = "Search is off"
            } else runCatching { ServerUrl.site(address) }.onFailure { failed = true; status = it.message.orEmpty() }.onSuccess { url ->
                settings.searchUrl = url
                address = url
                busy = true
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching { Searx(url, settings.key(Settings.SEARCH_ID), settings.key(Settings.SEARCH_SECRET)).search("android", "general") }
                    }
                    busy = false
                    failed = result.getOrNull().isNullOrEmpty()
                    status = result.fold({ if (it.isEmpty()) "Connected, but nothing was found: check the engines of SearXNG" else "Works: ${it.size} results" }, { it.message.orEmpty() })
                }
            }
        }
        if (status.isNotEmpty()) BasicText(status, style = Carbon.body.copy(color = if (failed) Carbon.amber else Carbon.text))
    }
}

@Composable
private fun OptionsPlate(settings: Settings) {
    val old = remember { settings.options }
    var temperature by remember { mutableStateOf(old.temperature.toString()) }
    var tokens by remember { mutableStateOf(old.maxTokens.toString()) }
    var steps by remember { mutableStateOf(old.maxSteps.toString()) }
    var prompt by remember { mutableStateOf(old.prompt) }
    var status by remember { mutableStateOf("") }
    val number = KeyboardOptions(keyboardType = KeyboardType.Decimal)

    Plate("Model", 6) {
        for ((label, value, set) in listOf(
            Triple("Temperature, 0 to 2", temperature) { v: String -> temperature = v },
            Triple("Reply limit, tokens (0: no limit)", tokens) { v: String -> tokens = v },
            Triple("Tool steps per reply", steps) { v: String -> steps = v },
        )) Row(verticalAlignment = Alignment.CenterVertically) {
            BasicText(label, Modifier.weight(1f), Carbon.body.copy(color = Carbon.engraving))
            DisplayField(value, { set(it); status = "" }, Modifier.weight(0.6f), keyboard = number)
        }
        DisplayField(prompt, { prompt = it; status = "" }, Modifier.fillMaxWidth(), "Own character (empty: Red Panda)", singleLine = false)
        LedButton("Save model settings", Modifier.fillMaxWidth()) {
            val t = temperature.replace(',', '.').toDoubleOrNull()?.takeIf { it in 0.0..2.0 }
            val n = tokens.toIntOrNull()?.takeIf { it == 0 || it in 256..262144 }
            val s = steps.toIntOrNull()?.takeIf { it in 1..500 }
            status = if (t == null || n == null || s == null) "Check the numbers: temperature 0–2, tokens 0 or 256–262144, steps 1–500" else {
                settings.options = ModelOptions(t, n, s, prompt)
                "Saved"
            }
        }
        if (status.isNotEmpty()) BasicText(status, style = Carbon.body)
    }
}
