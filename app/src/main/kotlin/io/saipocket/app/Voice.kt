package io.saipocket.app

import android.os.Handler
import android.os.Looper
import io.saipocket.core.SpeechText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Speech to text. Called on the main thread, answers on the main thread. */
interface Ears {
    interface Events {
        fun partial(text: String)
        fun heard(text: String)

        /** [problem] null: nothing was said. */
        fun failed(problem: String?)
    }

    fun listen(events: Events)
    fun stop()
}

/** Text to speech: phrases are queued. Called on the main thread. */
interface Mouth {
    /** Called on the main thread when everything queued has been said. */
    var onSilent: () -> Unit

    /** Why nothing can be heard, or empty. */
    val problem: String
    fun say(text: String)
    fun hush()
}

/** What the engine tells about a reply; called on the agent's thread. */
interface SpeechSink {
    fun onText(text: String)
    fun onRoundEnd()
    fun onAsk(tool: String)
    fun onDone(answer: String, failed: Boolean)
}

enum class Phase { OFF, LISTENING, THINKING, SPEAKING, ASKING, PAUSED }

data class VoiceState(val phase: Phase = Phase.OFF, val heard: String = "", val note: String = "")

/** A spoken conversation: listen -> send -> say the answer phrase by phrase -> listen again. Main thread only. */
class Voice(private val engine: Engine, private val ears: Ears, private val mouth: Mouth, private val audioFocus: (Boolean) -> Unit = {}) {
    private val main = Handler(Looper.getMainLooper())
    private val mutable = MutableStateFlow(VoiceState())
    val state: StateFlow<VoiceState> = mutable.asStateFlow()

    private var text = SpeechText()
    private var talking = false   // phrases are queued or being said
    private var replying = false  // the engine works on our message
    private var silenced = false  // the user interrupted: the rest of this reply is not said
    private var saidSomething = false
    private var quiet = 0

    private val phase get() = mutable.value.phase

    fun start() {
        if (phase != Phase.OFF || engine.state.value.running) return
        audioFocus(true)
        mouth.onSilent = ::silent
        engine.speech = sink
        engine.warmUp()
        quiet = 0
        listen()
    }

    fun stop() {
        if (phase == Phase.OFF) return
        mutable.value = VoiceState()
        main.removeCallbacksAndMessages(null)
        engine.speech = null
        ears.stop()
        hush()
        if (replying) engine.stop() else engine.coolDown()
        replying = false
        audioFocus(false)
    }

    /** A tap: interrupts the answer, pauses the listening, or goes on after a pause. */
    fun tap() {
        when (phase) {
            Phase.OFF -> Unit
            Phase.LISTENING -> {
                ears.stop()
                mutable.value = VoiceState(Phase.PAUSED)
            }
            Phase.PAUSED -> {
                quiet = 0
                listen()
            }
            else -> {
                silenced = true
                hush()
                if (replying) engine.stop() else listen() // a running reply first winds down, then onDone listens
            }
        }
    }

    private fun hush() {
        talking = false
        mouth.hush()
    }

    private fun listen() {
        mutable.value = VoiceState(Phase.LISTENING, note = mouth.problem)
        ears.listen(events)
    }

    private val events = object : Ears.Events {
        override fun partial(text: String) {
            if (phase == Phase.LISTENING) mutable.update { it.copy(heard = text) }
        }

        override fun heard(text: String) {
            if (phase != Phase.LISTENING) return
            if (text.isBlank()) return failed(null)
            quiet = 0
            this@Voice.text = SpeechText()
            silenced = false
            saidSomething = false
            replying = true
            mutable.value = VoiceState(Phase.THINKING, text)
            engine.send(text, voice = true)?.let { problem ->
                replying = false
                mutable.value = VoiceState(Phase.PAUSED, text, problem)
            }
        }

        override fun failed(problem: String?) {
            if (phase != Phase.LISTENING) return
            if (problem != null || ++quiet >= QUIET_LIMIT) mutable.value = VoiceState(Phase.PAUSED, note = problem.orEmpty())
            else main.postDelayed({ if (phase == Phase.LISTENING) listen() }, 300)
        }
    }

    private val sink = object : SpeechSink {
        override fun onText(text: String) = onMain { say(this@Voice.text.feed(text)) }
        override fun onRoundEnd() = onMain { say(text.finish()) }
        override fun onAsk(tool: String) = onMain {
            say(text.finish() + ASK_PHRASE)
            mutable.update { it.copy(phase = Phase.ASKING) }
        }

        override fun onDone(answer: String, failed: Boolean) = onMain {
            say(text.finish())
            if (!saidSomething) say(SpeechText().run { feed(answer) + finish() }) // the model put its answer into the reasoning
            if (failed) say(listOf(FAIL_PHRASE))
            replying = false
            if (!talking) listen()
        }
    }

    private fun onMain(block: () -> Unit) {
        main.post { if (phase != Phase.OFF) block() }
    }

    private fun say(phrases: List<String>) {
        if (silenced || phrases.isEmpty()) return
        saidSomething = true
        talking = true
        mutable.update { it.copy(phase = Phase.SPEAKING) }
        phrases.forEach(mouth::say)
    }

    private fun silent() {
        if (!talking) return
        talking = false
        when {
            phase == Phase.OFF || phase == Phase.PAUSED -> Unit
            !replying -> listen()
            phase == Phase.SPEAKING -> mutable.update { it.copy(phase = Phase.THINKING) }
        }
    }

    companion object {
        const val QUIET_LIMIT = 3
        const val ASK_PHRASE = "Сай, нужно твоё разрешение. Посмотри на экран."
        const val FAIL_PHRASE = "Что-то сломалось, подробности на экране."
    }
}
