package dev.starlight.music

import java.text.Normalizer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

// Works out when each syllable is sung: force-aligns the known lyrics against a speech model's output for the
// isolated voice (AiTimer runs the models). Pure logic, no Android: see LogicTest.

private fun tag(ms: Long) = "%02d:%02d.%03d".format(java.util.Locale.ROOT, ms / 60_000, ms / 1000 % 60, ms % 1000)

fun toLrc(lines: List<LyricLine>): String = lines.joinToString("\n") { l ->
    val body = l.words?.let { w -> w.joinToString("") { "<${tag(it.timeMs)}>${it.text}" } + (l.endMs?.let { "<${tag(it)}>" } ?: "") } ?: l.text
    "[${tag(l.timeMs)}]$body"
}

/** True when a noticeable share (10%+) of the sung lines has no word timing. */
fun lacksWordTiming(lyrics: String): Boolean {
    val sung = lyrics.lineSequence().filter { it.trim().contains(' ') }.toList()
    return sung.isNotEmpty() && sung.count { '<' !in it } * 10 >= sung.size
}

/** Drops word times, keeping line times. */
fun stripWords(lyrics: String) = lyrics.replace(Regex("<\\d{1,3}:\\d{1,2}(?:[.:]\\d{1,3})?>"), "")

private val DIGRAPHS = setOf("ch", "sh", "th", "ph", "wh", "bl", "br", "cl", "cr", "dr", "fl", "fr", "gl", "gr", "pl", "pr", "sc", "sk", "sl", "sm", "sn", "sp", "st", "sw", "tr", "tw", "qu")

/** Where the syllables of an English word start, as character positions. A rule of thumb, used only to split the fill. */
fun syllables(word: String): List<Int> {
    val w = word.lowercase()
    fun vowel(i: Int) = w[i] in "aeiou" || w[i] == 'y' && i > 0 && w[i - 1].isLetter()
    val groups = mutableListOf<IntRange>()
    var i = 0
    while (i < w.length) { if (vowel(i)) { val a = i; while (i < w.length && vowel(i)) i++; groups += a until i } else i++ }
    val end = w.indexOfLast { it.isLetter() }
    // Silent endings: "love", "liked" (not "wanted"), but "little" keeps its last syllable.
    if (groups.size > 1) {
        val g = groups.last()
        if (g.first == g.last && w[g.first] == 'e') {
            val before = w[g.first - 1]
            val le = g.first == end && before == 'l' && g.first >= 2 && !vowel(g.first - 2)
            if (g.first == end && !le || g.first == end - 1 && w[end] == 'd' && before !in "td") groups.removeAt(groups.lastIndex)
        }
    }
    return listOf(0) + groups.zipWithNext { a, b ->
        val gap = b.first - a.last - 1
        val onset = if (gap >= 2) w.substring(b.first - 2, b.first) else ""
        if (onset in DIGRAPHS || gap >= 2 && b.last == end && onset[1] == 'l' && w[end] == 'e') b.first - 2 else if (gap >= 1) b.first - 1 else b.first
    }
}

// ---------- Forced alignment ----------
/** wav2vec2-base-960h: one frame per 20 ms, 32 symbols; 0 = blank, 4 = word gap. */
const val FRAME_MS = 20L
const val SYMBOLS = 32
private const val ALPHABET = "ETAONIHSRDLUMWCFGYPBVK'XJQZ" // symbol 5, 6, 7...
private const val MIN_LINE_SCORE = -3f
private const val MIN_SONG_SCORE = -2.5f

/** [start]/[end] frame per word (-1 when the word has nothing to align, like "808"); [score] = mean log-probability. */
class Alignment(val start: IntArray, val end: IntArray, val score: Float, private val charFrames: List<IntArray>) {
    /** Frame where character [c] of word [w] is sung, or the next one that can be aligned; -1 if none. */
    fun at(w: Int, c: Int) = charFrames[w].drop(c).firstOrNull { it >= 0 } ?: -1
}

/** Best path (CTC Viterbi) of [words] through frames [from] until [to] of [logProbs], a flat frames x 32 array. */
fun alignWords(logProbs: FloatArray, from: Int, to: Int, words: List<String>): Alignment? {
    val symbols = ArrayList<Int>(); val owner = ArrayList<Int>()
    // For every character of every word, the symbol it became (-1: punctuation, digits...).
    val charSymbols = words.mapIndexed { w, text ->
        var first = true
        IntArray(text.length) { i ->
            val c = Normalizer.normalize(text[i].toString().uppercase().replace('’', '\''), Normalizer.Form.NFD)[0]
            val letter = ALPHABET.indexOf(c)
            if (letter < 0) return@IntArray -1
            if (first && symbols.isNotEmpty()) { symbols += 4; owner += -1 }
            first = false
            symbols += letter + 5; owner += w
            symbols.lastIndex
        }
    }
    val frames = to - from
    if (symbols.isEmpty() || frames < symbols.size) return null
    // States alternate blank, symbol, blank, symbol, ..., blank.
    val states = symbols.size * 2 + 1
    if (states.toLong() * frames / 4 > 96_000_000) return null
    fun sym(s: Int) = if (s % 2 == 0) 0 else symbols[s / 2]
    val emit = IntArray(states) { sym(it) }
    val canSkip = BooleanArray(states) { it >= 3 && it % 2 == 1 && emit[it] != emit[it - 2] }
    val back = ByteArray(((states.toLong() * frames + 3) / 4).toInt()) // 2 bits per step
    var cur = FloatArray(states) { -1e9f }; var next = FloatArray(states)
    cur[0] = logProbs[from * SYMBOLS]; cur[1] = logProbs[from * SYMBOLS + emit[1]]
    for (t in 1 until frames) {
        val row = (from + t) * SYMBOLS; val base = t.toLong() * states
        for (s in 0 until states) {
            var best = cur[s]; var step = 0
            if (s >= 1 && cur[s - 1] > best) { best = cur[s - 1]; step = 1 }
            if (canSkip[s] && cur[s - 2] > best) { best = cur[s - 2]; step = 2 }
            next[s] = best + logProbs[row + emit[s]]
            if (step != 0) { val p = base + s; val k = (p shr 2).toInt(); back[k] = (back[k].toInt() or (step shl ((p and 3).toInt() * 2))).toByte() }
        }
        val x = cur; cur = next; next = x
    }
    var s = if (cur[states - 1] >= cur[states - 2]) states - 1 else states - 2
    val symbolStart = IntArray(symbols.size) { -1 }
    val start = IntArray(words.size) { -1 }; val end = IntArray(words.size) { -1 }
    var sum = 0f; var count = 0
    for (t in frames - 1 downTo 0) {
        if (s % 2 == 1) {
            sum += logProbs[(from + t) * SYMBOLS + emit[s]]; count++
            symbolStart[s / 2] = from + t
            val w = owner[s / 2]
            if (w >= 0) { start[w] = from + t; if (end[w] < 0) end[w] = from + t + 1 }
        }
        val p = t.toLong() * states + s
        s -= (back[(p shr 2).toInt()].toInt() shr ((p and 3).toInt() * 2)) and 3
    }
    return Alignment(start, end, sum / max(1, count), charSymbols.map { c -> IntArray(c.size) { if (c[it] < 0) -1 else symbolStart[c[it]] } })
}

/** Frame -> ms. The model marks a word about 40 ms after a listener hears it start (measured on JamendoLyrics). */
private fun heard(frame: Int) = max(0L, frame * FRAME_MS - 40)

/**
 * [tokens] cut into syllables with their aligned times, and the time the last one ends.
 * Words that can't be aligned start when the word before them ends.
 */
private fun timed(tokens: List<String>, a: Alignment, first: Int, startMs: Long): Pair<List<Word>, Long> {
    var end = startMs
    val out = mutableListOf<Word>()
    tokens.forEachIndexed { k, w ->
        val i = first + k
        val t = if (a.start[i] >= 0) heard(a.start[i]) else end
        end = if (a.end[i] >= 0) a.end[i] * FRAME_MS else t
        val text = if (k < tokens.lastIndex) "$w " else w
        // Cut where a syllable starts, unless it follows the last cut too closely to see.
        val cuts = mutableListOf(0 to t)
        if (a.start[i] >= 0) for (c in syllables(w).drop(1)) {
            val f = a.at(i, c)
            if (f >= 0 && heard(f) - cuts.last().second >= 60) cuts += c to heard(f)
        }
        cuts.forEachIndexed { n, (c, at) -> out += Word(at, text.substring(c, cuts.getOrNull(n + 1)?.first ?: text.length)) }
    }
    return out to end
}

private val SPACE = Regex("\\s+")
private val HEADER = Regex("^[\\[(].*[])]$")

/**
 * Adds word timing to every line of [lyrics] that lacks it and that the model followed with confidence.
 * Lyrics without any times are placed across the whole song, accepted only when the overall match is strong.
 * Returns null when nothing could be improved.
 */
fun addWordTiming(lyrics: String, logProbs: FloatArray): String? {
    val frames = logProbs.size / SYMBOLS
    val synced = parseLrc(lyrics)
    if (synced == null) {
        val lines = lyrics.lines().map { it.trim() }.filter { it.isNotEmpty() && !HEADER.matches(it) }.map { it.split(SPACE) }
        val a = alignWords(logProbs, 0, frames, lines.flatten()) ?: return null
        if (a.score < MIN_SONG_SCORE) return null
        var i = 0; var at = 0L
        return toLrc(lines.map { l ->
            val (words, end) = timed(l, a, i, at)
            i += l.size; at = end
            LyricLine(words.first().timeMs, l.joinToString(" "), words, end)
        })
    }
    val shift = findShift(synced, logProbs)
    val lines = if (shift == 0L) synced else synced.map { l -> l.copy(timeMs = max(0, l.timeMs + shift), words = null, endMs = null) }
    var heard = 0; var sung = 0
    val out = lines.mapIndexed { i, l ->
        val tokens = tokens(l)
        if (l.words != null || tokens.size < 2) return@mapIndexed l
        sung++
        val a = alignLine(lines, i, 0, logProbs)
        if (a == null || a.score < MIN_LINE_SCORE) return@mapIndexed l
        heard++
        val (words, end) = timed(tokens, a, 0, l.timeMs)
        l.copy(timeMs = words.first().timeMs, words = words, endMs = end)
    }
    // A few lucky lines among many misses means the lyrics sit in the wrong place: better no word timing than wrong.
    return if (heard > 0 && heard >= sung * 0.3) toLrc(out) else null
}

private fun tokens(l: LyricLine) = l.text.split(SPACE).filter { it.isNotEmpty() }

/** Listens from just before line [i] to the next one, but not through a long instrumental break. */
private fun alignLine(lines: List<LyricLine>, i: Int, shift: Long, logProbs: FloatArray): Alignment? {
    val words = tokens(lines[i]); val start = lines[i].timeMs + shift
    val next = lines.getOrNull(i + 1)?.timeMs?.plus(shift + 300) ?: Long.MAX_VALUE
    val from = max(0, (start - 300) / FRAME_MS).toInt()
    val to = min((logProbs.size / SYMBOLS).toLong(), min(next, start + 3000 + 500L * words.size) / FRAME_MS).toInt()
    return if (to > from) alignWords(logProbs, from, to, words) else null
}

/**
 * How much later (ms) the voice is in this file than the line times say. Lyrics are often timed on another release
 * with a longer or shorter intro. Tries shifts of up to 15 s on two dozen lines; 0 unless one fits clearly better.
 * The margin was set on 20 songs: it never moved lyrics that were already right.
 */
internal fun findShift(lines: List<LyricLine>, logProbs: FloatArray): Long {
    val long = lines.indices.filter { tokens(lines[it]).size >= 4 }
    if (long.size < 4) return 0
    val sample = if (long.size <= 24) long else List(24) { long[it * long.size / 24] }
    fun fit(shift: Long) = sample.map { max(-7f, alignLine(lines, it, shift, logProbs)?.score ?: -7f) }.average()
    val now = fit(0)
    val (best, score) = (-60L..60L).filter { it != 0L }.map { it * 250 to fit(it * 250) }.maxBy { it.second }
    if (score < now + 0.35) return 0
    // Fine-tune: where the lines really start, as heard.
    val rest = sample.mapNotNull { i ->
        val a = alignLine(lines, i, best, logProbs) ?: return@mapNotNull null
        if (a.score < MIN_LINE_SCORE || a.start[0] < 0) null else heard(a.start[0]) - lines[i].timeMs - best
    }.sorted()
    return best + (rest.getOrNull(rest.size / 2) ?: 0)
}

/** Streaming mono resampler (windowed sinc, so cymbals don't fold down into the voice range). */
class Resampler(inRate: Int, outRate: Int = 16_000) {
    private val g = gcd(inRate, outRate)
    private val up = outRate / g
    private val down = inRate / g
    private val cutoff = min(1.0, up.toDouble() / down) * 0.94
    private val half = ceil(10 / cutoff).toInt()
    private val table = Array(up) { p ->
        FloatArray(2 * half) { k ->
            val x = k - half + 1 - p.toDouble() / up
            val w = 0.5 + 0.5 * cos(PI * x / half)
            (if (abs(x) < 1e-9) cutoff else if (abs(x) >= half) 0.0 else sin(PI * cutoff * x) / (PI * x) * w).toFloat()
        }
    }
    private var buf = FloatArray(65_536)
    private var size = half - 1       // starts with silence so the first sample can sit mid-filter
    private var pos = half - 1        // buffer index of the current input sample
    private var phase = 0
    var out = FloatArray(65_536); private set
    var count = 0; private set

    /** Forgets what is in [out], for callers that use it up as they go. */
    fun clear() { count = 0 }

    fun push(x: FloatArray, n: Int) {
        if (size + n > buf.size) buf = buf.copyOf(max(buf.size * 2, size + n))
        System.arraycopy(x, 0, buf, size, n); size += n
        while (pos + half < size) {
            val t = table[phase]; val o = pos - half + 1
            var v = 0f
            for (k in t.indices) v += t[k] * buf[o + k]
            if (count == out.size) out = out.copyOf(out.size * 3 / 2)
            out[count++] = v
            phase += down; pos += phase / up; phase %= up
        }
        val drop = min(pos - half + 1, size)
        System.arraycopy(buf, drop, buf, 0, size - drop); size -= drop; pos -= drop
    }

    fun finish(): FloatArray { push(FloatArray(half), half); return out.copyOf(count) }

    private fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
}

/**
 * Runs the model over the whole song in 16 s pieces (with 1 s of context each side) and returns
 * log-probabilities, frames x 32. [infer] maps one normalised piece to raw model output.
 */
suspend fun songLogProbs(pcm: FloatArray, infer: suspend (FloatArray) -> FloatArray): FloatArray {
    val piece = 16 * 16_000; val context = 16_000; val hop = 320
    val out = FloatArray(pcm.size / hop * SYMBOLS)
    var at = 0
    while (at < pcm.size) {
        val a = max(0, at - context); val b = min(pcm.size, at + piece + context)
        val x = FloatArray(max(4000, b - a))
        System.arraycopy(pcm, a, x, 0, b - a)
        val mean = x.average().toFloat()
        var power = 0.0; for (v in x) power += (v - mean) * (v - mean)
        val scale = (1 / kotlin.math.sqrt(power / x.size + 1e-7)).toFloat()
        for (i in x.indices) x[i] = (x[i] - mean) * scale
        val raw = infer(x); val got = raw.size / SYMBOLS
        val skip = (at - a) / hop
        for (f in 0 until min(piece, pcm.size - at) / hop) {
            val r = min(skip + f, got - 1) * SYMBOLS; val o = (at / hop + f) * SYMBOLS
            if (o + SYMBOLS > out.size) break
            var top = Float.NEGATIVE_INFINITY; for (k in 0 until SYMBOLS) top = max(top, raw[r + k])
            var sum = 0.0; for (k in 0 until SYMBOLS) sum += kotlin.math.exp((raw[r + k] - top).toDouble())
            val norm = top + kotlin.math.ln(sum).toFloat()
            for (k in 0 until SYMBOLS) out[o + k] = raw[r + k] - norm
        }
        at += piece
    }
    return out
}
