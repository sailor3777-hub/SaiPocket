package io.saipocket.app

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/** Android's own recognizer: the one that works on the phone when there is one, otherwise the usual one (Google's goes online). */
class AndroidEars(private val context: Context, private val settings: Settings) : Ears {
    private var recognizer: SpeechRecognizer? = null
    private var events: Ears.Events? = null
    private var onDevice = Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

    override fun listen(events: Ears.Events) {
        this.events = events
        if (!onDevice && !SpeechRecognizer.isRecognitionAvailable(context)) {
            return events.failed("This phone has no speech recognition. Install or enable the Google app or another speech service")
        }
        val r = recognizer ?: (if (onDevice && Build.VERSION.SDK_INT >= 31) SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        else SpeechRecognizer.createSpeechRecognizer(context)).also {
            it.setRecognitionListener(listener)
            recognizer = it
        }
        r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, settings.voiceLanguage)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            // a person thinks in the middle of a phrase; recognizers may ignore this
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L))
    }

    override fun stop() {
        events = null
        drop()
    }

    private fun drop() {
        recognizer?.destroy()
        recognizer = null
    }

    private val listener = object : RecognitionListener {
        private fun text(bundle: Bundle?) = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
        override fun onPartialResults(partial: Bundle?) { text(partial).takeIf { it.isNotBlank() }?.let { events?.partial(it) } }
        override fun onResults(results: Bundle?) { events?.heard(text(results)) }

        override fun onError(error: Int) {
            val events = events ?: return
            drop()
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT, SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_CLIENT -> events.failed(null)
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> events.failed("The microphone is not allowed")
                SpeechRecognizer.ERROR_AUDIO -> events.failed("The microphone does not work or another app is using it")
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER -> events.failed("Speech recognition has no connection")
                else -> if (onDevice) { // no language pack on the phone: the usual recognizer may know the language
                    onDevice = false
                    listen(events)
                } else events.failed("Speech recognition failed (code $error). Check that it knows ${settings.voiceLanguage}")
            }
        }

        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rms: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(type: Int, params: Bundle?) {}
    }
}

/** Android's text to speech. */
class AndroidMouth(context: Context, private val settings: Settings) : Mouth {
    private val main = Handler(Looper.getMainLooper())
    override var onSilent: () -> Unit = {}
    override var problem = ""
        private set
    private var ready = false
    private val early = ArrayList<String>() // said before the engine was ready
    private val waiting = HashSet<String>()
    private var number = 0

    private val tts: TextToSpeech = TextToSpeech(context) { status -> main.post { opened(status == TextToSpeech.SUCCESS) } }

    private fun opened(ok: Boolean) {
        ready = ok
        if (!ok) {
            problem = "This phone has no text to speech"
            early.clear()
            return onSilent()
        }
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) {}
            override fun onDone(id: String) = finished(id)
            override fun onStop(id: String, interrupted: Boolean) = finished(id)
            override fun onError(id: String, code: Int) = finished(id)
            @Deprecated("the old form", ReplaceWith("onError(id, code)"))
            override fun onError(id: String) = finished(id)
        })
        configure()
        early.toList().also { early.clear() }.forEach(::say)
    }

    /** Takes the language and the voice from the settings. */
    fun configure() {
        if (!ready) return
        val known = tts.setLanguage(Locale.forLanguageTag(settings.voiceLanguage))
        problem = if (known >= TextToSpeech.LANG_AVAILABLE) "" else "There is no ${settings.voiceLanguage} voice. Install it in Android's text-to-speech settings"
        voices().firstOrNull { it.name == settings.voiceName }?.let { tts.voice = it }
    }

    private fun voices() = runCatching { tts.voices }.getOrNull().orEmpty()
        .filter { it.locale.language == Locale.forLanguageTag(settings.voiceLanguage).language && TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features }
        .sortedWith(compareBy({ it.isNetworkConnectionRequired }, { it.name }))

    /** Switches to the next voice of the language and says a sample. Returns its name, or why there is none. */
    fun nextVoice(): String {
        if (!ready) return problem.ifEmpty { "The speech engine is still starting" }
        configure()
        val all = voices()
        if (all.isEmpty()) return problem.ifEmpty { "No other voices for ${settings.voiceLanguage}" }
        val next = all[(all.indexOfFirst { it.name == settings.voiceName } + 1) % all.size]
        settings.voiceName = next.name
        tts.voice = next
        hush()
        say("Привет, Сай! Это я, Панда. Так тебе нравится?")
        return "${all.indexOf(next) + 1} of ${all.size}: ${next.name}" + if (next.isNetworkConnectionRequired) " (online)" else ""
    }

    override fun say(text: String) {
        if (!ready) {
            if (problem.isEmpty()) early += text else main.post { onSilent() }
            return
        }
        val id = "p${++number}"
        waiting += id
        if (tts.speak(text, TextToSpeech.QUEUE_ADD, null, id) != TextToSpeech.SUCCESS) finished(id)
    }

    override fun hush() {
        waiting.clear() // late reports of the stopped phrases mean nothing any more
        early.clear()
        if (ready) tts.stop()
    }

    private fun finished(id: String) {
        main.post { if (waiting.remove(id) && waiting.isEmpty()) onSilent() }
    }
}

/** Music goes quiet while the conversation lasts. */
class AudioFocus(context: Context) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(
        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()).build()

    fun set(on: Boolean) {
        if (on) manager.requestAudioFocus(request) else manager.abandonAudioFocusRequest(request)
    }
}
