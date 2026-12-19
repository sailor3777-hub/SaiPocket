package io.saipocket.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import androidx.activity.compose.setContent
import com.sun.net.httpserver.HttpServer
import io.saipocket.core.Connection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.net.InetSocketAddress
import java.time.Duration

/** The whole app against a fake server, with pictures of every page in app/build/shots. */
abstract class AppTest {
    protected val bodies = ArrayList<String>()

    protected fun sse(vararg deltas: String, finish: String = "stop") = deltas.joinToString("") { "data: {\"choices\":[{\"delta\":$it}]}\n\n" } +
        "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"$finish\"}]}\n\ndata: {\"choices\":[],\"usage\":{\"prompt_tokens\":900,\"completion_tokens\":60}}\n\ndata: [DONE]\n\n"

    protected fun wait(what: String, ready: () -> Boolean) {
        val end = System.currentTimeMillis() + 20_000
        while (!ready()) {
            assertTrue("timed out: $what; ${(RuntimeEnvironment.getApplication() as SaiApp).engine.state.value}", System.currentTimeMillis() < end)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            Thread.sleep(20)
        }
    }

    protected fun shot(activity: MainActivity, name: String) {
        repeat(10) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100)) }
        val view = activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        File("build/shots").apply { mkdirs() }.let { File(it, name + (if (android.os.Build.VERSION.SDK_INT == 35) "" else "-api${android.os.Build.VERSION.SDK_INT}") + ".png").outputStream().use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) } }
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xxhdpi")
open class ConversationTest : AppTest() {
    @Test fun conversationWithApproval() {
        val replies = listOf(
            sse("""{"reasoning_content":"The user wants a script."}""", """{"content":"Сначала создам файл."}""",
                """{"tool_calls":[{"index":0,"id":"c1","function":{"name":"fs_write","arguments":"{\"path\":\"hello.sh\",\"content\":\"#!/system/bin/sh\\necho \\\"Привет, Claw\\\"\\ndf -h /sdcard\"}"}}]}""", finish = "tool_calls"),
            sse("""{"content":"Готово. **Файл создан:** `hello.sh`\n\n```\nsh hello.sh\n```\nЗапусти его командой выше, и увидишь свободное место."}"""),
        )
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { x ->
            val body = x.requestBody.readBytes().toString(Charsets.UTF_8)
            val answer = if (x.requestURI.path.endsWith("/chat/completions")) {
                synchronized(bodies) { bodies += body; replies[bodies.size - 1] }
            } else """{"data":[{"id":"qwen","state":"loaded","loaded_context_length":16384}]}"""
            x.sendResponseHeaders(200, 0)
            x.responseBody.use { it.write(answer.toByteArray()) }
        }
        server.start()
        try {
            val engine = (RuntimeEnvironment.getApplication() as SaiApp).engine
            val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
            assertTrue(engine.send("x")!!.contains("Setup"))
            shot(activity, "1-empty")

            engine.settings.save(Connection("a", "Claw tunnel", "http://127.0.0.1:${server.address.port}/v1", "qwen"), null)
            engine.settings.save(Connection("b", "Claw home", "http://192.168.1.5:1234/v1", "qwen"), null)
            engine.settings.currentId = "a"
            assertNull(engine.send("Напиши скрипт, который здоровается и показывает свободное место"))
            wait("approval") { engine.state.value.pending != null }
            val target = File(engine.workspace(), "hello.sh")
            assertTrue("nothing is written before the approval", !target.exists())
            activity.setContent { App(engine) {} }
            shot(activity, "2-approval")

            engine.decide(engine.state.value.pending!!, true)
            wait("the answer") { !engine.state.value.running }
            assertEquals("#!/system/bin/sh\necho \"Привет, Claw\"\ndf -h /sdcard\n", target.readText())
            assertEquals(listOf("user", "assistant", "tool", "assistant"), engine.state.value.rows.map { it.role })
            assertTrue(bodies[1].contains("\"role\":\"tool\""))
            shot(activity, "3-answer")

            val id = engine.state.value.chatId!!
            engine.newChat()
            assertEquals(0, engine.state.value.rows.size)
            engine.openChat(id)
            assertEquals(4, engine.state.value.rows.size)
            activity.setContent { App(engine, Page.CHATS) {} }
            shot(activity, "4-chats")
            activity.setContent { App(engine, Page.SETUP) {} }
            shot(activity, "5-setup")
        } finally {
            server.stop(0)
        }
    }
}

/** On a narrow phone. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h760dp-xxhdpi")
open class AttachmentTest : AppTest() {
    @Test fun photoFileAndSearch() {
        val app = RuntimeEnvironment.getApplication() as SaiApp
        val engine = app.engine
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${server.address.port}"
        val replies = listOf(
            sse("""{"tool_calls":[{"index":0,"id":"c1","function":{"name":"web_search","arguments":"{\"query\":\"torx\"}"}}]}""", finish = "tool_calls"),
            sse("""{"content":"Это шуруп **Torx**. Источник: https://example.org/torx"}"""),
        )
        server.createContext("/") { x ->
            val body = x.requestBody.readBytes().toString(Charsets.UTF_8)
            val answer = when {
                x.requestURI.path.endsWith("/chat/completions") -> synchronized(bodies) { bodies += body; replies[bodies.size - 1] }
                x.requestURI.path == "/search" -> """{"results":[{"title":"Torx","url":"https://example.org/torx","content":"A screw drive"}]}"""
                else -> """{"data":[{"id":"qwen-vl","type":"vlm","state":"loaded","loaded_context_length":16384}]}"""
            }
            x.sendResponseHeaders(200, 0)
            x.responseBody.use { it.write(answer.toByteArray()) }
        }
        server.start()
        try {
            engine.settings.save(Connection("a", "Claw tunnel", "$base/v1", "qwen-vl"), null)
            engine.settings.searchUrl = base
            val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()

            // plain file addresses: FileProvider compares paths with "/" and so does not work in a test on Windows
            val camera = File(app.cacheDir, "camera").apply { mkdirs() }
            val photo = File(camera, "photo.jpg")
            val big = Bitmap.createBitmap(3000, 1500, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF19A0D8.toInt()) }
            photo.outputStream().use { big.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            engine.attach(listOf(android.net.Uri.fromFile(photo)))
            wait("the photo") { engine.state.value.draft.size == 1 }
            val notes = File(camera, "notes.txt").apply { writeText("remember") }
            engine.attach(listOf(android.net.Uri.fromFile(notes)))
            wait("the file") { engine.state.value.draft.size == 2 && engine.state.value.draftNote.isEmpty() }
            val (picture, text) = engine.state.value.draft
            assertEquals(1280, Attachments.thumbnail(picture, 5000)!!.width)
            assertEquals("remember", File(text).readText())
            assertTrue(File(text).startsWith(engine.workspace()))
            shot(activity, "6-draft")

            assertNull(engine.send("Что это?"))
            wait("the answer") { !engine.state.value.running }
            assertEquals(listOf("user", "assistant", "tool", "assistant"), engine.state.value.rows.map { it.role })
            assertTrue(engine.state.value.rows[2].content.contains("https://example.org/torx"))
            assertTrue(bodies[0].contains("data:image/jpeg;base64,") && bodies[0].contains("notes.txt") && bodies[0].contains("web_search"))
            assertTrue(engine.state.value.draft.isEmpty())
            shot(activity, "7-photo-answer")
            val view = activity.window.decorView // the + button: 54 dp from the left, 46 dp from the bottom
            val now = android.os.SystemClock.uptimeMillis()
            for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
                view.dispatchTouchEvent(android.view.MotionEvent.obtain(now, now + 50, action, 162f, view.height - 138f, 0))
            }
            shot(activity, "8-add-menu")
            activity.setContent { App(engine, Page.SETUP) {} }
            shot(activity, "9-search-setup")
            assertEquals("_.._x.txt", Attachments.safeName("a/../:..:x.txt"))
        } finally {
            server.stop(0)
        }
    }
}
