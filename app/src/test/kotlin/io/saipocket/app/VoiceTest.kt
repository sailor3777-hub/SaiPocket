package io.saipocket.app

import androidx.activity.compose.setContent
import com.sun.net.httpserver.HttpServer
import io.saipocket.core.Connection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

private class FakeEars : Ears {
    var events: Ears.Events? = null
    var listens = 0
    override fun listen(events: Ears.Events) { this.events = events; listens++ }
    override fun stop() { events = null }
}

private class FakeMouth : Mouth {
    override var onSilent: () -> Unit = {}
    override val problem = ""
    val said = ArrayList<String>()
    var hushed = 0
    override fun say(text: String) { said += text }
    override fun hush() { hushed++ }
    fun takeAll() = said.toList().also { said.clear() }
}

/** A spoken conversation with fake ears and mouth; the engine, the network and the screen are real. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xxhdpi")
open class VoiceTest : AppTest() {
    private val ears = FakeEars()
    private val mouth = FakeMouth()

    @Test fun conversation() {
        val app = RuntimeEnvironment.getApplication() as SaiApp
        val engine = app.engine
        val voice = Voice(engine, ears, mouth)
        app.voice = voice
        val warmed = CountDownLatch(1)
        val replies = listOf(
            sse("""{"content":""}""", finish = "length"), // the warm-up
            sse("""{"content":"Привет, Сай! Панда"}""", """{"content":" на связи. Чем помочь?"}"""),
            sse("""{"content":"Запишу."}""", """{"tool_calls":[{"index":0,"id":"c1","function":{"name":"fs_write","arguments":"{\"path\":\"a.txt\",\"content\":\"x\"}"}}]}""", finish = "tool_calls"),
            sse("""{"content":"Записала."}"""),
            sse("""{"content":"Длинный рассказ. Ещё фраза."}"""),
        )
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val pool = Executors.newCachedThreadPool()
        server.executor = pool
        server.createContext("/") { x ->
            val body = x.requestBody.readBytes().toString(Charsets.UTF_8)
            val answer = if (x.requestURI.path.endsWith("/chat/completions")) {
                val n = synchronized(bodies) { bodies += body; bodies.size - 1 }
                if (n == 0) warmed.await()
                replies[n]
            } else """{"data":[{"id":"qwen","type":"llm","state":"loaded","loaded_context_length":16384}]}"""
            x.sendResponseHeaders(200, 0)
            x.responseBody.use { it.write(answer.toByteArray()) }
        }
        server.start()
        try {
            engine.settings.save(Connection("a", "Claw tunnel", "http://127.0.0.1:${server.address.port}/v1", "qwen"), null)
            val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
            voice.start()
            assertEquals(Phase.LISTENING, voice.state.value.phase)
            wait("the warm-up request") { synchronized(bodies) { bodies.size == 1 } }
            ears.events!!.partial("привет пан")
            activity.setContent { App(engine) {} }
            shot(activity, "10-listening")

            // the first phrase waits for the warm-up instead of racing it
            ears.events!!.heard("привет панда")
            repeat(5) { Thread.sleep(40) }
            assertEquals(1, synchronized(bodies) { bodies.size })
            assertEquals(Phase.THINKING, voice.state.value.phase)
            warmed.countDown()
            wait("the spoken answer") { mouth.said.size == 3 && !engine.state.value.running }
            assertEquals(listOf("Привет, Сай!", "Панда на связи.", "Чем помочь?"), mouth.takeAll())
            shot(activity, "11-speaking")
            assertTrue(bodies[0].contains("\"max_tokens\":1,") && bodies.take(2).all { it.contains("\"enable_thinking\":false") })
            assertTrue(bodies[1].contains("[голос] привет панда"))
            fun start(body: String) = body.substring(body.indexOf("\"messages\""), body.indexOf("[голос] "))
            assertEquals("the server can reuse its cache", start(bodies[0]), start(bodies[1]))
            assertEquals(1, ears.listens)
            mouth.onSilent()
            assertEquals(Phase.LISTENING, voice.state.value.phase)
            assertEquals(2, ears.listens)

            // a tool that needs approval: asked aloud, answered on the screen
            ears.events!!.heard("запиши файл")
            wait("the question") { engine.state.value.pending != null && mouth.said.contains(Voice.ASK_PHRASE) }
            assertEquals(listOf("Запишу.", Voice.ASK_PHRASE), mouth.takeAll())
            mouth.onSilent()
            assertEquals(Phase.ASKING, voice.state.value.phase)
            assertEquals("no listening while a decision is open", 2, ears.listens)
            engine.decide(engine.state.value.pending!!, true)
            wait("the rest") { mouth.said.contains("Записала.") && !engine.state.value.running }
            assertTrue(File(engine.workspace(), "a.txt").exists())
            mouth.takeAll()
            mouth.onSilent()

            // a tap interrupts the speech and listens at once
            ears.events!!.heard("расскажи")
            wait("the story") { mouth.said.size == 2 && !engine.state.value.running }
            wait("the end of the reply") { voice.state.value.phase == Phase.SPEAKING }
            val before = mouth.hushed
            voice.tap()
            assertEquals(before + 1, mouth.hushed)
            assertEquals(Phase.LISTENING, voice.state.value.phase)

            // silence: a few tries, then a pause instead of an open microphone
            repeat(Voice.QUIET_LIMIT) { n ->
                val count = ears.listens
                ears.events!!.failed(null)
                if (n < Voice.QUIET_LIMIT - 1) wait("another try") { ears.listens == count + 1 }
            }
            assertEquals(Phase.PAUSED, voice.state.value.phase)
            voice.tap()
            assertEquals(Phase.LISTENING, voice.state.value.phase)

            activity.setContent { App(engine, Page.SETUP) {} }
            shot(activity, "12-voice-setup")
            Robolectric.buildActivity(MainActivity::class.java).setup().pause().stop()
            assertEquals("the microphone closes with the window", Phase.OFF, voice.state.value.phase)
            assertEquals(null, ears.events)
            assertFalse(engine.state.value.running)
            assertTrue(engine.state.value.rows.filter { it.role == "user" }.all { it.voice })
        } finally {
            warmed.countDown()
            server.stop(0)
            pool.shutdownNow()
        }
    }
}
