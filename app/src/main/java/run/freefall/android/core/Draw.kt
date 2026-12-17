package run.freefall.android.core

/**
 * Draw lines the brain sends on its drawing capability (`x-draw` in
 * protocol/freefall-protocol.v1.json, src/freefall/draw.py format_line):
 *
 *   box X Y W H ["label"] | circle X Y R | ellipse X Y W H | line / arrow X1 Y1 X2 Y2
 *   stroke X1 Y1 ... | step K X Y ["label"] | label / card / text X Y "text"
 *   pen / marker X Y DX DY ... | erase @id | erase X Y W H | clear
 *   answer "markdown" | answer X Y "markdown"
 *
 * followed by the options @id, color=, icon=, width=, speed=, straight, keep.
 * The brain always formats these lines canonically before sending them.
 */
data class DrawSpec(
    val verb: String,
    val x: Double? = null,
    val y: Double? = null,
    val w: Double? = null,
    val h: Double? = null,
    val r: Double? = null,
    val x1: Double? = null,
    val y1: Double? = null,
    val x2: Double? = null,
    val y2: Double? = null,
    val pts: List<Pair<Double, Double>> = emptyList(),
    val moves: List<Pair<Double, Double>> = emptyList(),
    val step: Int? = null,
    val text: String? = null,
    val label: String? = null,
    val id: String? = null,
    val color: String? = null,
    val width: Int? = null,
    val keep: Boolean = false,
    val straight: Boolean = false,
)

object Draw {
    val VERBS = setOf(
        "box", "highlight", "circle", "ellipse", "line", "arrow", "stroke", "step",
        "label", "card", "text", "pen", "marker", "erase", "clear", "answer",
    )
    val ALIASES = mapOf(
        "rect" to "box", "rectangle" to "box", "oval" to "ellipse", "polyline" to "stroke",
        "highlighter" to "marker", "badge" to "step", "eraser" to "erase", "callout" to "card",
    )
    val COLORS = mapOf(
        "red" to "#FF453A", "orange" to "#FF9F0A", "yellow" to "#FFD60A", "green" to "#30D158",
        "mint" to "#63E6E2", "teal" to "#40C8E0", "cyan" to "#64D2FF", "blue" to "#0A84FF",
        "indigo" to "#5E5CE6", "purple" to "#BF5AF2", "pink" to "#FF375F", "brown" to "#AC8E68",
        "gray" to "#8E8E93", "white" to "#FFFFFF", "black" to "#000000",
    )
    const val MAX_DRAWINGS = 24
    const val MAX_KEPT = 8
    const val DEFAULT_TTL_MS = 6_000L

    private fun tokenize(rest: String): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < rest.length) {
            while (i < rest.length && (rest[i].isWhitespace() || rest[i] == ',')) i++
            if (i >= rest.length) break
            val c = rest[i]
            if (c == '"' || c == '\'') {
                val quote = c
                val sb = StringBuilder()
                sb.append(quote)
                i++
                var closed = false
                while (i < rest.length) {
                    val ch = rest[i++]
                    sb.append(ch)
                    if (ch == '\\' && i < rest.length) { sb.append(rest[i++]); continue }
                    if (ch == quote) { closed = true; break }
                }
                if (!closed) throw BadCommand("unterminated quoted string")
                out.add(sb.toString())
            } else {
                var j = i
                while (j < rest.length && !rest[j].isWhitespace() && rest[j] != ',') j++
                out.add(rest.substring(i, j))
                i = j
            }
        }
        return out
    }

    private fun unquote(s: String): String {
        if (s.length < 2 || (s[0] != '"' && s[0] != '\'') || s.last() != s[0]) return s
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

    private fun isQuoted(s: String) = s.length >= 2 && (s[0] == '"' || s[0] == '\'') && s.last() == s[0]
    private fun num(t: String): Double? = t.toDoubleOrNull()?.takeIf { it >= Int.MIN_VALUE && it <= Int.MAX_VALUE }
    private fun isNumberToken(t: String) = Regex("-?\\d+(?:\\.\\d+)?").matches(t)

    /** Returns null when the line is not a draw line at all (plain prose verb). */
    fun parse(line: String): DrawSpec? {
        val text = line.trim()
        if (text.isEmpty()) return null
        var end = 0
        while (end < text.length && (text[end] in 'a'..'z' || text[end] in 'A'..'Z' || text[end] == '_')) end++
        val word0 = text.substring(0, end).lowercase()
        val verb = ALIASES[word0] ?: word0
        if (verb !in VERBS) return null
        if (word0 != word0.lowercase() && verb in setOf("label", "card", "step", "text", "answer") && word0[0].isUpperCase() && text.length > end) {
            // Prose such as "Label the field" is a sentence, not a drawing.
        }
        val rest = text.substring(end).trim()
        if (verb == "clear") {
            if (rest.isNotEmpty()) return null
            return DrawSpec("clear")
        }
        val toks = tokenize(rest)
        if (toks.isEmpty()) throw BadCommand("$verb needs arguments")
        val first = toks[0]
        val starts = isNumberToken(first) || first.startsWith("#") || isQuoted(first) || (verb == "erase" && first.startsWith("@"))
        if (!starts) {
            // Lowercase prose like "step 1: open it" is not a drawing; the brain formats real ones.
            if (line.first().isUpperCase()) return null
            throw BadCommand("$verb needs arguments")
        }
        var i = 0
        var spec = DrawSpec(verb)
        if (verb == "step") {
            val k = num(first)?.toInt() ?: throw BadCommand("step needs K X Y")
            if (k !in 1..99) throw BadCommand("step number must be 1-99")
            spec = spec.copy(step = k)
            i = 1
        }
        if (verb == "erase" && i < toks.size && toks[i].startsWith("@")) {
            val id = toks[i].substring(1)
            if (!Regex("[A-Za-z0-9_-]{1,24}").matches(id)) throw BadCommand("bad id @$id")
            return DrawSpec("erase", id = id)
        }
        val nums = ArrayList<Double>()
        while (i < toks.size && isNumberToken(toks[i])) {
            nums.add(num(toks[i])!!)
            i++
        }
        var label: String? = null
        var body: String? = null
        if (i < toks.size && isQuoted(toks[i])) {
            val txt = unquote(toks[i])
            if (verb in setOf("label", "box", "circle", "ellipse", "arrow", "step", "highlight")) label = txt.trim()
            else body = txt
            i++
        }
        // Options.
        var id: String? = null
        var color: String? = null
        var width: Int? = null
        var keep = false
        var straight = false
        while (i < toks.size) {
            val o = toks[i++]
            when {
                o.startsWith("#") -> throw BadCommand("element drawings need ax.elements")
                o.startsWith("@") -> id = o.substring(1)
                o.startsWith("id=") -> id = o.substring(3)
                o == "keep" -> keep = true
                o == "straight" -> straight = true
                o.startsWith("color=") || o.startsWith("colour=") -> color = o.substringAfter('=')
                o in COLORS -> color = o
                o.startsWith("width=") -> width = num(o.substringAfter('='))?.toInt()
                o.startsWith("icon=") || o.startsWith("speed=") -> {}
                else -> throw BadCommand("unknown $verb option $o")
            }
        }
        if (id != null && !Regex("[A-Za-z0-9_-]{1,24}").matches(id)) throw BadCommand("bad id $id")
        val opts = DrawSpec(verb, id = id, color = color, width = width, keep = keep, straight = straight)
        val n = nums.size
        fun need(count: Int, what: String) {
            if (n != count) throw BadCommand("$verb needs $what")
        }
        return when (verb) {
            "box", "highlight", "ellipse" -> { need(4, "X Y W H"); opts.copy(x = nums[0], y = nums[1], w = nums[2], h = nums[3], label = label) }
            "circle" -> { need(3, "X Y R"); opts.copy(x = nums[0], y = nums[1], r = nums[2], label = label) }
            "line" -> { need(4, "X1 Y1 X2 Y2"); opts.copy(x1 = nums[0], y1 = nums[1], x2 = nums[2], y2 = nums[3]) }
            "arrow" -> { need(4, "X1 Y1 X2 Y2"); opts.copy(x1 = nums[0], y1 = nums[1], x2 = nums[2], y2 = nums[3], label = label) }
            "stroke" -> {
                if (n < 4 || n % 2 != 0 || n > 96) throw BadCommand("stroke needs 2-48 points")
                opts.copy(pts = (0 until n step 2).map { nums[it] to nums[it + 1] })
            }
            "pen", "marker" -> {
                if (n < 4 || n % 2 != 0 || n > 130) throw BadCommand("pen needs X Y then 1-64 moves DX DY")
                val moves = (2 until n step 2).map { nums[it] to nums[it + 1] }
                opts.copy(x = nums[0], y = nums[1], moves = moves)
            }
            "step" -> { need(2, "K X Y"); opts.copy(x = nums[0], y = nums[1], step = spec.step, label = label) }
            "label", "card", "text" -> {
                if (n != 2) throw BadCommand("$verb needs X Y \"text\"")
                val t = body ?: label ?: throw BadCommand("$verb needs text")
                opts.copy(x = nums[0], y = nums[1], text = t)
            }
            "answer" -> {
                val t = body ?: label ?: throw BadCommand("answer needs text")
                if (n == 2) opts.copy(x = nums[0], y = nums[1], text = t) else opts.copy(text = t)
            }
            "erase" -> { need(4, "X Y W H"); opts.copy(x = nums[0], y = nums[1], w = nums[2], h = nums[3]) }
            else -> throw BadCommand("unknown draw verb $verb")
        }
    }

    /** Parse the color option to an ARGB int (names and #RRGGBB / #RRGGBBAA). */
    fun colorArgb(color: String?, fallback: Int): Int {
        val c = color ?: return fallback
        COLORS[c.lowercase()]?.let { return parseHex(it) ?: fallback }
        return parseHex(c) ?: fallback
    }

    private fun parseHex(c: String): Int? {
        if (!c.startsWith("#")) return null
        return try {
            when (c.length) {
                7 -> (0xFF000000L or c.substring(1).toLong(16)).toInt()
                9 -> {
                    val rgb = c.substring(1, 7).toLong(16)
                    val alpha = c.substring(7, 9).toLong(16)
                    ((alpha shl 24) or rgb).toInt()
                }
                else -> null
            }
        } catch (_: NumberFormatException) { null }
    }
}
