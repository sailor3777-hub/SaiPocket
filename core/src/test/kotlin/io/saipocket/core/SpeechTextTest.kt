package io.saipocket.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechTextTest {
    /** Letter by letter, the hardest way a stream can come. */
    private fun say(text: String): List<String> = SpeechText().run { text.flatMap { feed(it.toString()) } + finish() }

    @Test fun sentencesComeAsSoonAsTheyAreComplete() {
        val s = SpeechText()
        assertEquals(emptyList<String>(), s.feed("Привет, Сай!"))
        assertEquals(listOf("Привет, Сай!"), s.feed(" Панда на"))
        assertEquals(listOf("Панда на связи."), s.feed(" связи.\n"))
        assertEquals(listOf("Слушаю"), s.feed("Слушаю") + s.finish())
    }

    @Test fun numbersAndAbbreviationsStayWhole() = assertEquals(
        listOf("Сейчас 3.5 градуса, т. е. холодно.", "Это г. Казань.", "Всё?"), say("Сейчас 3.5 градуса, т. е. холодно. Это г. Казань. Всё?"))

    @Test fun markupIsNotRead() = assertEquals(
        listOf("Итог", "Файл notes.md готов", "Первый пункт", "Смотри сайт, ссылка на экране"),
        say("## Итог\n- **Файл** `notes.md` готов 🐼 :)\n1. Первый пункт\n| a | b |\n|---|---|\nСмотри [сайт](https://a.b/c), https://example.org/x?y=1"))

    @Test fun codeIsOnlyMentioned() = assertEquals(
        listOf("Вот.", SpeechText.CODE_NOTE, "И ещё.", "Готово."), say("Вот.\n```sh\nrm -rf x. Y\n```\nИ ещё.\n```\nls\n```\nГотово."))

    @Test fun callsWrittenAsTextAreSilent() {
        val s = SpeechText()
        assertEquals(listOf("Смотрю."), s.feed("Смотрю. <tool_call>\n{\"name\": \"x\"}\n</tool_call>\nещё. ") + s.finish())
        assertEquals(listOf("Нашла."), s.feed("Нашла.") + s.finish()) // the next round speaks again
    }

    @Test fun endlessSentenceIsSplit() {
        val parts = say("слово и ещё слово, ".repeat(40))
        assertTrue(parts.size > 2 && parts.all { it.length < 260 })
    }

    @Test fun voiceMessagesAreMarkedAndThePrefixStays() {
        val first = listOf(Row("user", "привет", voice = true))
        val later = first + Row("assistant", "да") + Row("user", "текстом")
        assertEquals("$VOICE_MARK привет", historyMessages(first).single().str("content"))
        assertEquals(historyMessages(first), historyMessages(later).take(1))
        assertTrue(HARNESS_RULES.contains(VOICE_MARK))
        println("system prompt: " + estimateTokens(systemPrompt("", "/storage/emulated/0/SaiPocket", "Android 16", true)) + " tokens, tools: " + estimateTokens(ToolRouter(toolbox(FileTools(java.io.File("."), emptyList()), ShellJobs("sh", emptyMap(), {}), WebTools(Searx("http://x"), emptyList()))) { _, _ -> false }.schema.toString()) + " tokens")
    }
}
