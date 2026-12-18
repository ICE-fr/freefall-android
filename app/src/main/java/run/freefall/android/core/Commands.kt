package run.freefall.android.core

import kotlin.math.roundToLong

enum class Button { LEFT, RIGHT, MIDDLE }
enum class Mode(val wire: String) {
    DRY_RUN("dry-run"), BACKGROUND("background"), DRIVE("drive"), GUIDE("guide");

    companion object {
        fun parse(s: String): Mode? = entries.firstOrNull { it.wire == s }
    }
}

class BadCommand(message: String) : Exception(message)

/**
 * The command grammar from the brain (`computer.commands` lines), ported from
 * clients/core/src/lines.rs so Android reads lines exactly as the macOS,
 * Windows and Linux clients do.
 */
sealed class Line {
    data class Move(val x: Long, val y: Long) : Line()
    data class Click(val x: Long, val y: Long, val button: Button, val count: Int) : Line()
    data class DoubleClick(val x: Long, val y: Long) : Line()
    data class Drag(val x1: Long, val y1: Long, val x2: Long, val y2: Long) : Line()
    data class Scroll(val x: Long, val y: Long, val dx: Long, val dy: Long) : Line()
    data class TypeText(val text: String) : Line()
    data class Press(val keys: List<String>) : Line()
    data class Hold(val key: String) : Line()
    data class Release(val key: String) : Line()
    data class Wait(val ms: Long) : Line()
    data class PressElement(val n: Int) : Line()
    data class TypeElement(val n: Int, val text: String) : Line()
    data class FocusElement(val n: Int) : Line()
    data class Open(val target: String) : Line()
    /** Android native: alarm HH:MM ["label"] [tomorrow|daily|weekdays|weekends|mon,tue,...] */
    data class Alarm(val hour: Int, val minute: Int, val label: String?, val days: String?) : Line()
    /** Android native: timer SECONDS ["label"] */
    data class Timer(val seconds: Int, val label: String?) : Line()
    /** Android native: sms NUMBER "text" */
    data class Sms(val number: String, val text: String) : Line()
    /** Android native: call NUMBER (opens the dialer) */
    data class Call(val number: String) : Line()
    /** Android native: url URL */
    data class Url(val url: String) : Line()
    /** Android native: volume 0-100|up|down|mute */
    data class Volume(val value: String) : Line()
    /** Android native: brightness 0-100|up|down */
    data class Brightness(val value: String) : Line()
    /** Android native: flashlight on|off */
    data class Flashlight(val on: Boolean) : Line()
    /** Android native: navigate "place" */
    data class Navigate(val place: String) : Line()
    /** Android native: share "text" */
    data class Share(val text: String) : Line()
    data class NoInput(val verb: String) : Line()

    fun isElement(): Boolean = this is PressElement || this is TypeElement || this is FocusElement
    fun point(): Pair<Long, Long>? = when (this) {
        is Move -> x to y
        is Click -> x to y
        is DoubleClick -> x to y
        is Scroll -> x to y
        is Drag -> x1 to y1
        else -> null
    }
    fun postsInput(): Boolean = this !is NoInput && this !is Wait
    /** Android native commands (executed by Executor.native, not by gestures). */
    fun isNative(): Boolean = when (this) {
        is Alarm, is Timer, is Sms, is Call, is Url, is Volume, is Brightness, is Flashlight, is Navigate, is Share -> true
        else -> false
    }
}

object Commands {
    const val MAX_TYPE_CHARS = 2_000
    const val MAX_WAIT_MS = 10_000L
    const val MAX_OPEN_CHARS = 200

    private fun isWord(c: Char): Boolean = c.isLetterOrDigit() || c == '_'

    private fun tokens(rest: String): List<String> =
        rest.split(Regex("[\\s,]+")).filter { it.isNotEmpty() }

    /** Whole or decimal number in i32 range, rounded half to even (like Python round). */
    internal fun parseNumber(tok: String?): Long {
        val t = tok ?: throw BadCommand("missing number")
        val unsigned = if (t.startsWith('-')) t.substring(1) else t
        val parts = unsigned.split('.', limit = 2)
        val whole = parts[0]
        val part = if (parts.size > 1) parts[1] else "0"
        if (whole.isEmpty() || part.isEmpty() || !whole.all { it in '0'..'9' } || !part.all { it in '0'..'9' }) {
            throw BadCommand("not a number")
        }
        val v = t.toDoubleOrNull() ?: throw BadCommand("not a number")
        if (v < Int.MIN_VALUE.toDouble() || v > Int.MAX_VALUE.toDouble()) throw BadCommand("number out of range")
        return Math.rint(v).toLong()
    }

    private fun unquote(raw: String): String {
        val s = raw.trim()
        if (s.isEmpty() || (s[0] != '"' && s[0] != '\'')) return s
        val quote = s[0]
        var escaped = false
        var closed = false
        for (i in 1 until s.length) {
            val c = s[i]
            if (!escaped && c == quote) { closed = true; break }
            escaped = !escaped && c == '\\'
        }
        if (!closed) throw BadCommand("unterminated string")
        if (s.length < 2 || s.last() != quote) return s
        val out = StringBuilder()
        var i = 1
        val end = s.length - 1
        while (i < end) {
            val c = s[i++]
            if (c != '\\') { out.append(c); continue }
            if (i >= end) { out.append('\\'); break }
            when (val e = s[i++]) {
                'n' -> out.append('\n')
                't' -> out.append('\t')
                '"', '\'', '\\' -> out.append(e)
                else -> { out.append('\\'); out.append(e) }
            }
        }
        return out.toString()
    }

    private fun typed(text: String): String {
        when {
            text.isEmpty() -> throw BadCommand("type needs text")
            text.length > MAX_TYPE_CHARS -> throw BadCommand("text too long")
        }
        return text
    }

    private fun combo(rest: String): List<String> {
        if (!rest.contains('+')) {
            return listOf((tokens(rest).firstOrNull() ?: throw BadCommand("missing key")).lowercase())
        }
        val text = rest.filterNot { it.isWhitespace() }.lowercase()
        var keys = text.split('+')
        if (text.endsWith("++")) {
            keys = keys.take((keys.size - 2).coerceAtLeast(0)) + "+"
        }
        if (keys.any { it.isEmpty() }) throw BadCommand("empty key in combo")
        return keys
    }

    private fun canonical(verb: String): String = when (verb) {
        "doubleclick", "double_click", "dblclick" -> "double"
        "rightclick", "right_click" -> "click"
        "mouse_move", "hover" -> "move"
        "key", "hotkey", "keypress" -> "press"
        "sleep" -> "wait"
        "finish" -> "done"
        "write" -> "type"
        else -> verb
    }

    private fun isQuoted(s: String): Boolean =
        s.length >= 2 && (s[0] == '"' || s[0] == '\'') && s.last() == s[0]

    private fun validNumber(s: String): Boolean {
        val t = s.trim()
        return t.length in 1..40 && Regex("[0-9+*#()\\-\\s]+").matches(t) && t.count { it.isDigit() } >= 2
    }

    /** Unquote the leading quoted string; returns (text, chars consumed) or null when unterminated. */
    private fun quotedAt(s: String): Pair<String, Int>? {
        if (s.isEmpty() || (s[0] != '"' && s[0] != '\'')) return null
        val q = s[0]
        var i = 1
        var escaped = false
        while (i < s.length) {
            val c = s[i]
            if (!escaped && c == q) return unquote(s.substring(0, i + 1)) to (i + 1)
            escaped = !escaped && c == '\\'
            i++
        }
        return null
    }

    private fun elementId(rest: String): Pair<Int, String> {
        if (!rest.startsWith("#")) throw BadCommand("missing #N")
        val digits = rest.substring(1)
        var end = 0
        while (end < digits.length && digits[end] in '0'..'9') end++
        val n = digits.substring(0, end).toIntOrNull() ?: throw BadCommand("bad element id")
        val tail = digits.substring(end).trim()
        if (n !in 1..100_000 || (tail.isNotEmpty() && isWord(tail[0]))) throw BadCommand("bad element id")
        return n to tail
    }

    private fun element(verb: String, right: Boolean, rest: String): Line {
        val (n, tail) = elementId(rest)
        if (verb == "type") {
            if (!isQuoted(tail)) throw BadCommand("type #N needs quoted text")
            return Line.TypeElement(n, typed(unquote(tail)))
        }
        if (right || tail.isNotEmpty()) throw BadCommand("$verb #N takes no options")
        return if (verb == "focus") Line.FocusElement(n) else Line.PressElement(n)
    }

    fun parse(line: String): Line {
        val text = line.trim()
        if (text.isEmpty()) throw BadCommand("empty line")
        var end = 0
        while (end < text.length && (text[end] in 'a'..'z' || text[end] in 'A'..'Z' || text[end] == '_')) end++
        val word = text.substring(0, end)
        val rest0 = text.substring(end)
        if (rest0.isNotEmpty() && isWord(rest0[0])) {
            throw BadCommand("unknown verb ${text.split(Regex("\\s+")).firstOrNull().orEmpty()}")
        }
        val lower = word.lowercase()
        val right = lower == "rightclick" || lower == "right_click"
        val verb = canonical(lower)
        val rest = rest0.trim()
        if (verb == "focus" || ((verb == "press" || verb == "click" || verb == "type") && rest.startsWith("#"))) {
            return element(verb, right, rest)
        }
        val quoted = if (rest.startsWith(":")) rest.substring(1) else rest
        val toks = tokens(rest)
        return when (verb) {
            "move" -> Line.Move(parseNumber(toks.getOrNull(0)), parseNumber(toks.getOrNull(1)))
            "click" -> {
                val x = parseNumber(toks.getOrNull(0)); val y = parseNumber(toks.getOrNull(1))
                var button = if (right) Button.RIGHT else Button.LEFT
                var count = 1
                for (t in toks.drop(2)) {
                    when (t.lowercase()) {
                        "left" -> button = Button.LEFT
                        "right" -> button = Button.RIGHT
                        "middle" -> button = Button.MIDDLE
                        "x1" -> count = 1
                        "x2" -> count = 2
                        "x3" -> count = 3
                        else -> throw BadCommand("unknown click option $t")
                    }
                }
                Line.Click(x, y, button, count)
            }
            "double" -> Line.DoubleClick(parseNumber(toks.getOrNull(0)), parseNumber(toks.getOrNull(1)))
            "drag" -> Line.Drag(
                parseNumber(toks.getOrNull(0)), parseNumber(toks.getOrNull(1)),
                parseNumber(toks.getOrNull(2)), parseNumber(toks.getOrNull(3)),
            )
            "scroll" -> Line.Scroll(
                parseNumber(toks.getOrNull(0)), parseNumber(toks.getOrNull(1)),
                parseNumber(toks.getOrNull(2)), parseNumber(toks.getOrNull(3)),
            )
            "type" -> Line.TypeText(typed(unquote(quoted)))
            "press" -> Line.Press(combo(rest))
            "hold", "release" -> {
                var key = (toks.firstOrNull() ?: throw BadCommand("missing key")).lowercase()
                if (key == "mouse") {
                    val button = toks.getOrNull(1)?.lowercase() ?: "left"
                    if (button !in setOf("left", "right", "middle")) throw BadCommand("unknown mouse button \"$button\"")
                    key = "mouse_$button"
                }
                if (verb == "hold") Line.Hold(key) else Line.Release(key)
            }
            "wait" -> {
                val ms = parseNumber(toks.getOrNull(0))
                if (ms < 0 || ms > MAX_WAIT_MS) throw BadCommand("wait out of range")
                Line.Wait(ms)
            }
            "open" -> {
                val target = unquote(quoted)
                if (target.isBlank() || target.length > MAX_OPEN_CHARS || target.any { it.code < 0x20 || it.code == 0x7f }) {
                    throw BadCommand("open needs an app or folder name")
                }
                Line.Open(target)
            }
            "alarm" -> {
                val m = Regex("^(\\d{1,2})\\s*[:：]\\s*(\\d{2})(?:\\s+(.*))?$").matchEntire(rest)
                    ?: throw BadCommand("alarm needs HH:MM")
                val hour = m.groupValues[1].toInt()
                val minute = m.groupValues[2].toInt()
                if (hour !in 0..23 || minute !in 0..59) throw BadCommand("alarm time out of range")
                var tail = m.groupValues[3].trim()
                var label: String? = null
                if (tail.startsWith("\"") || tail.startsWith("'")) {
                    val q = tail[0]
                    var i = 1
                    var escaped = false
                    var close = -1
                    while (i < tail.length) {
                        val c = tail[i]
                        if (!escaped && c == q) {
                            close = i
                            break
                        }
                        escaped = !escaped && c == '\\'
                        i++
                    }
                    if (close < 0) throw BadCommand("unterminated string")
                    label = unquote(tail.substring(0, close + 1)).take(120)
                    tail = tail.substring(close + 1).trim()
                }
                val days = tail.lowercase().replace(Regex("\\s+"), "").takeIf { it.isNotEmpty() }
                if (days != null) {
                    val week = "(mon|tue|wed|thu|fri|sat|sun)"
                    val ok = days == "tomorrow" || days == "daily" || days == "weekdays" || days == "weekends" ||
                        Regex("^$week(,$week)*$").matches(days)
                    if (!ok) throw BadCommand("alarm days must be tomorrow, daily, weekdays, weekends or mon,tue,...")
                }
                Line.Alarm(hour, minute, label, days)
            }
            "timer" -> {
                val m = Regex("^(\\d+)(?:\\s+(.*))?$").matchEntire(rest) ?: throw BadCommand("timer needs seconds")
                val seconds = m.groupValues[1].toIntOrNull() ?: throw BadCommand("timer needs seconds")
                if (seconds !in 1..86400) throw BadCommand("timer must be 1-86400 seconds")
                val tail = m.groupValues[2].trim()
                if (tail.isNotEmpty() && !isQuoted(tail)) throw BadCommand("timer takes an optional quoted label")
                val label = if (tail.isEmpty()) null else unquote(tail).take(120)
                Line.Timer(seconds, label)
            }
            "sms" -> {
                val quoteIdx = listOf(rest.indexOf('"'), rest.indexOf('\'')).filter { it >= 0 }.minOrNull()
                if (quoteIdx == null) {
                    throw BadCommand(
                        if (Regex("\\S+\\s+\\S").containsMatchIn(rest)) "sms text must be quoted: sms 10086 \"hello\""
                        else "sms needs a number and text: sms 10086 \"hello\"",
                    )
                }
                val number = rest.substring(0, quoteIdx).trim()
                if (!validNumber(number)) throw BadCommand("sms needs a phone number and text: sms 10086 \"hello\"")
                val tail = rest.substring(quoteIdx)
                val parsed = quotedAt(tail) ?: throw BadCommand("unterminated quoted string")
                if (parsed.second != tail.length) throw BadCommand("sms takes only a number and one quoted text")
                val text = parsed.first.trim()
                if (text.isEmpty() || text.length > 1000) throw BadCommand("sms text must be 1-1000 characters")
                Line.Sms(number, text)
            }
            "call" -> {
                val number = rest.trim()
                if (!validNumber(number)) throw BadCommand("call needs a phone number, e.g. call 10086")
                Line.Call(number)
            }
            "url" -> {
                val tail = rest.trim()
                val url = if (tail.startsWith("\"") || tail.startsWith("'")) {
                    val parsed = quotedAt(tail) ?: throw BadCommand("unterminated quoted string")
                    if (parsed.second != tail.length) throw BadCommand("url takes one address, e.g. url https://example.com")
                    parsed.first
                } else tail
                if (!Regex("(?i)^https?://\\S+$").matches(url) || url.length > 2000) {
                    throw BadCommand("url needs an http:// or https:// address, e.g. url https://example.com")
                }
                Line.Url(url)
            }
            "volume", "brightness" -> {
                val setting = rest.trim().lowercase()
                val words = if (verb == "volume") setOf("up", "down", "mute") else setOf("up", "down")
                val value = if (setting in words) setting else {
                    val n = if (Regex("\\d{1,3}").matches(setting)) setting.toIntOrNull() else null
                    if (n == null || n !in 0..100) {
                        throw BadCommand(if (verb == "volume") "volume needs 0-100, up, down | mute" else "brightness needs 0-100, up, down")
                    }
                    n.toString()
                }
                if (verb == "volume") Line.Volume(value) else Line.Brightness(value)
            }
            "flashlight" -> when (rest.trim().lowercase()) {
                "on" -> Line.Flashlight(true)
                "off" -> Line.Flashlight(false)
                else -> throw BadCommand("flashlight needs on or off")
            }
            "navigate" -> {
                val tail = rest.trim()
                var place = if (tail.startsWith("\"") || tail.startsWith("'")) {
                    val parsed = quotedAt(tail) ?: throw BadCommand("unterminated quoted string")
                    if (parsed.second != tail.length) throw BadCommand("navigate takes one quoted place")
                    parsed.first
                } else tail
                place = place.trim().replace(Regex("\\s+"), " ")
                if (place.isEmpty() || place.length > 300) throw BadCommand("navigate needs a place")
                Line.Navigate(place)
            }
            "share" -> {
                val tail = rest.trim()
                val textValue = if (tail.startsWith("\"") || tail.startsWith("'")) {
                    val parsed = quotedAt(tail) ?: throw BadCommand("unterminated quoted string")
                    if (parsed.second != tail.length) throw BadCommand("share takes one quoted text")
                    parsed.first
                } else tail
                if (textValue.isBlank() || textValue.length > 2000) throw BadCommand("share needs text")
                Line.Share(textValue)
            }
            "inspect", "say", "done", "note", "task", "point" -> Line.NoInput(verb)
            "" -> throw BadCommand("empty line")
            else -> throw BadCommand("unknown verb $verb")
        }
    }
}
