package io.saipocket.app

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp

/** Starts the conversation, asking for the microphone the first time. */
@Composable
fun rememberVoiceStart(voice: Voice, problem: (String) -> Unit): () -> Unit {
    val context = LocalContext.current
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) voice.start() else problem("The conversation needs the microphone. Allow it in Android's settings of this app")
    }
    return {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) voice.start()
        else ask.launch(Manifest.permission.RECORD_AUDIO)
    }
}

/** Takes the place of the input while the conversation lasts. */
@Composable
fun VoicePanel(voice: Voice, state: VoiceState) {
    val view = LocalView.current
    DisposableEffect(Unit) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    val (title, action) = when (state.phase) {
        Phase.LISTENING -> "Listening" to "Pause"
        Phase.THINKING, Phase.ASKING -> "Thinking" to "Interrupt" // while a question is open its own panel is shown
        Phase.SPEAKING -> "Speaking" to "Interrupt"
        Phase.PAUSED, Phase.OFF -> "Paused" to "Talk"
    }
    Column(Modifier.fillMaxWidth().plate(9).padding(horizontal = 22.dp, vertical = 16.dp), Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Led(state.phase != Phase.PAUSED, color = if (state.phase == Phase.LISTENING) Carbon.red else Carbon.led) // red: the microphone is open
            BasicText(title.uppercase(), Modifier.padding(start = 8.dp), Carbon.label)
        }
        Column(Modifier.fillMaxWidth().display().clickable { voice.tap() }.defaultMinSize(minHeight = 96.dp).padding(14.dp)) {
            BasicText(state.heard.ifEmpty { if (state.phase == Phase.LISTENING) "Say something…" else "Tap to $action".lowercase().replaceFirstChar { it.uppercase() } },
                style = Carbon.body.copy(color = if (state.heard.isEmpty()) Carbon.dim else Carbon.text))
            if (state.note.isNotEmpty()) BasicText(state.note, Modifier.padding(top = 6.dp), Carbon.mono.copy(color = Carbon.amber))
        }
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
            LedButton(action, Modifier.weight(1f)) { voice.tap() }
            LedButton("End", Modifier.weight(1f)) { voice.stop() }
        }
    }
}
