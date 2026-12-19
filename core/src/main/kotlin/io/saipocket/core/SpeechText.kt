package io.saipocket.core

/**
 * Turns the streamed answer into phrases to say aloud: whole sentences as soon as they are complete, without Markdown,
 * code, tables, addresses and emoji. One object per reply; [finish] ends a round and gives what is left.
 */
class SpeechText {
    private val pending = StringBuilder()
    private var lineStart = true
    private var inCode = false
    private var muted = false // after a tool call written into the text: the rest of the round is not for the ears
    private var codeAnnounced = false

    fun feed(text: String): List<String> {
        pending.append(text)
        val out = ArrayList<String>()
        while (true) {
            val end = boundary()
            if (end < 0) break
            val piece = pending.substring(0, end)
            pending.delete(0, end)
            take(piece, out)
        }
        return out
    }

    fun finish(): List<String> {
        val out = ArrayList<String>()
        take(pending.toString(), out)
        pending.clear()
        lineStart = true
        inCode = false
        muted = false
        return out
    }

    /** Where the first complete piece ends, or -1 while it is still growing. */
    private fun boundary(): Int {
        var lastComma = -1
        for (i in pending.indices) {
            val c = pending[i]
            if (c == '\n') return i + 1
            if (inCode || i + 1 >= pending.length || !pending[i + 1].isWhitespace()) continue
            if (c == '!' || c == '?' || c == '…' || (c == '.' && !abbreviation(i))) return i + 1
            if (c == ',' || c == ';' || c == ':') lastComma = i + 1
            if (i > LONG && lastComma > 0) return lastComma // a very long sentence: do not keep the listener waiting
        }
        return -1
    }

    /** "т. е.", "г. Казань", "1. пункт": a dot after one or two letters or a number does not end a sentence. */
    private fun abbreviation(dot: Int): Boolean {
        var i = dot
        while (i > 0 && pending[i - 1].isLetterOrDigit()) i--
        val word = pending.substring(i, dot)
        return word.length in 1..2 || (i == 0 && lineStart && word.all { it.isDigit() })
    }

    private fun take(piece: String, out: MutableList<String>) {
        val atLineStart = lineStart
        if (piece.isNotEmpty()) lineStart = piece.endsWith('\n')
        if (atLineStart && piece.trimStart().startsWith("```")) {
            inCode = !inCode
            if (inCode && !codeAnnounced && !muted) {
                codeAnnounced = true
                out += CODE_NOTE
            }
            return
        }
        if (inCode || muted) return
        val call = piece.indexOf("<tool_call>")
        if (call >= 0) muted = true
        val text = clean(if (call >= 0) piece.substring(0, call) else piece, atLineStart)
        if (text.any { it.isLetterOrDigit() }) out += text
    }

    private fun clean(raw: String, atLineStart: Boolean): String {
        var t = raw.trim()
        if (atLineStart) {
            if (t.startsWith("|")) return "" // a table row
            t = t.replace(BULLET, "")
        }
        return t.replace(LINK, "$1").replace(ADDRESS, "ссылка на экране").replace(SMILEY, "").replace(SYMBOLS, "")
            .replace(Regex("[*_`#]+"), "").replace(Regex("\\s+"), " ").trim()
    }

    companion object {
        const val CODE_NOTE = "Код на экране."
        private const val LONG = 220
        private val BULLET = Regex("^(#{1,6}|[-*•]|\\d+[.)])\\s+")
        private val LINK = Regex("\\[([^\\]]+)]\\([^)]*\\)")
        private val ADDRESS = Regex("https?://\\S+")
        private val SMILEY = Regex("(?<=\\s|^)[:;]-?[)(D]+")
        private val SYMBOLS = Regex("[\\p{So}\\p{Sk}\\uFE0F\\u200D→]")
    }
}
