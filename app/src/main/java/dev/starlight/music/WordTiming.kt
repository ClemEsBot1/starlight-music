package dev.starlight.music

import java.text.Normalizer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

// Word timing for songs whose lyrics only carry line times (or none). Pure logic, no Android: see LogicTest.
//  1. borrowTiming: copy word timing from another release of the same recording.
//  2. addWordTiming: force-align the known words against a speech model's output (AiTimer runs the model).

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

private fun norm(s: String) = Regex("[\\p{L}\\p{N}]+").findAll(s.lowercase().replace("'", "").replace("’", "")).map { it.value }.toList()

/**
 * Word timing from [other], a word-timed version with a different length, moved onto [mine].
 * Returns null unless nearly all shared lines sit at one constant offset, i.e. it is the same recording:
 * tested on 41 songs, that check removes almost all the badly timed ones.
 */
fun borrowTiming(mine: List<LyricLine>, other: List<LyricLine>): List<LyricLine>? {
    val a = mine.map { norm(it.text) }; val b = other.map { norm(it.text) }
    // Longest common subsequence of lines, so repeated choruses pair up in order.
    val n = Array(a.size + 1) { IntArray(b.size + 1) }
    fun same(i: Int, j: Int) = a[i].isNotEmpty() && a[i] == b[j] && other[j].words != null
    for (i in a.indices.reversed()) for (j in b.indices.reversed())
        n[i][j] = if (same(i, j)) n[i + 1][j + 1] + 1 else max(n[i + 1][j], n[i][j + 1])
    val pairs = mutableListOf<Pair<Int, Int>>()
    var i = 0; var j = 0
    while (i < a.size && j < b.size) when {
        same(i, j) -> { pairs += i to j; i++; j++ }
        n[i + 1][j] >= n[i][j + 1] -> i++
        else -> j++
    }
    if (pairs.size < 4) return null
    val offsets = pairs.map { (x, y) -> mine[x].timeMs - other[y].timeMs }
    val mid = offsets.sorted()[offsets.size / 2]
    val steady = pairs.filterIndexed { k, _ -> abs(offsets[k] - mid) < 400 }
    if (steady.size < pairs.size * 0.9) return null
    val out = mine.toMutableList()
    for ((x, y) in steady) {
        val src = other[y]; val words = src.words!!; val start = mine[x].timeMs
        val sung = max((src.endMs ?: 0) - src.timeMs, words.last().timeMs - src.timeMs + 200)
        val gap = (mine.getOrNull(x + 1)?.timeMs ?: Long.MAX_VALUE) - start
        val k = min(1.0, gap.toDouble() / sung)
        fun move(t: Long) = max(0, start + ((t - src.timeMs) * k).toLong())
        out[x] = mine[x].copy(words = words.map { Word(move(it.timeMs), it.text) }, endMs = move(src.timeMs + sung))
    }
    return out
}

// ---------- Forced alignment ----------
/** wav2vec2-base-960h: one frame per 20 ms, 32 symbols; 0 = blank, 4 = word gap. */
const val FRAME_MS = 20L
const val SYMBOLS = 32
private const val ALPHABET = "ETAONIHSRDLUMWCFGYPBVK'XJQZ" // symbol 5, 6, 7...
private const val MIN_LINE_SCORE = -3f
private const val MIN_SONG_SCORE = -2.5f

/** [start]/[end] frame per word (-1 when the word has nothing to align, like "808"); [score] = mean log-probability. */
class Alignment(val start: IntArray, val end: IntArray, val score: Float)

/** Best path (CTC Viterbi) of [words] through frames [from] until [to] of [logProbs], a flat frames x 32 array. */
fun alignWords(logProbs: FloatArray, from: Int, to: Int, words: List<String>): Alignment? {
    val symbols = ArrayList<Int>(); val owner = ArrayList<Int>()
    words.forEachIndexed { w, text ->
        val letters = Normalizer.normalize(text.uppercase().replace('’', '\''), Normalizer.Form.NFD).mapNotNull { c -> ALPHABET.indexOf(c).takeIf { it >= 0 } }
        if (letters.isEmpty()) return@forEachIndexed
        if (symbols.isNotEmpty()) { symbols += 4; owner += -1 }
        letters.forEach { symbols += it + 5; owner += w }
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
    val start = IntArray(words.size) { -1 }; val end = IntArray(words.size) { -1 }
    var sum = 0f; var count = 0
    for (t in frames - 1 downTo 0) {
        if (s % 2 == 1) {
            sum += logProbs[(from + t) * SYMBOLS + emit[s]]; count++
            val w = owner[s / 2]
            if (w >= 0) { start[w] = from + t; if (end[w] < 0) end[w] = from + t + 1 }
        }
        val p = t.toLong() * states + s
        s -= (back[(p shr 2).toInt()].toInt() shr ((p and 3).toInt() * 2)) and 3
    }
    return Alignment(start, end, sum / max(1, count))
}

/** Frame -> ms. The model marks a word about 40 ms after a listener hears it start (measured on JamendoLyrics). */
private fun heard(frame: Int) = max(0L, frame * FRAME_MS - 40)

/** [tokens] with their aligned times; unalignable ones start when the word before them ends. */
private fun timed(tokens: List<String>, a: Alignment, first: Int, startMs: Long): Pair<List<Word>, Long> {
    var end = startMs
    val words = tokens.mapIndexed { k, w ->
        val i = first + k
        val t = if (a.start[i] >= 0) max(heard(a.start[i]), 0) else end
        end = if (a.end[i] >= 0) a.end[i] * FRAME_MS else t
        Word(t, if (k < tokens.lastIndex) "$w " else w)
    }
    return words to end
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
    var improved = false
    val out = synced.mapIndexed { i, l ->
        val tokens = l.text.split(SPACE).filter { it.isNotEmpty() }
        if (l.words != null || tokens.size < 2) return@mapIndexed l
        // Listen from just before the line to the next one, but not through a long instrumental break.
        val next = synced.getOrNull(i + 1)?.timeMs?.plus(300) ?: Long.MAX_VALUE
        val from = max(0, (l.timeMs - 300) / FRAME_MS).toInt()
        val to = min(frames.toLong(), min(next, l.timeMs + 3000 + 500L * tokens.size) / FRAME_MS).toInt()
        val a = alignWords(logProbs, from, to, tokens)
        if (a == null || a.score < MIN_LINE_SCORE) return@mapIndexed l
        improved = true
        val (words, end) = timed(tokens, a, 0, l.timeMs)
        l.copy(words = words, endMs = end)
    }
    return if (improved) toLrc(out) else null
}

/** Streaming mono resampler to 16 kHz (windowed sinc, so cymbals don't fold down into the voice range). */
class Resampler(inRate: Int) {
    private val g = gcd(inRate, 16_000)
    private val up = 16_000 / g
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
    var out = ShortArray(16_000 * 240); private set
    var count = 0; private set

    fun push(x: FloatArray, n: Int) {
        if (size + n > buf.size) buf = buf.copyOf(max(buf.size * 2, size + n))
        System.arraycopy(x, 0, buf, size, n); size += n
        while (pos + half < size) {
            val t = table[phase]; val o = pos - half + 1
            var v = 0f
            for (k in t.indices) v += t[k] * buf[o + k]
            if (count == out.size) out = out.copyOf(out.size * 3 / 2)
            out[count++] = (v * 32767).toInt().coerceIn(-32768, 32767).toShort()
            phase += down; pos += phase / up; phase %= up
        }
        val drop = min(pos - half + 1, size)
        System.arraycopy(buf, drop, buf, 0, size - drop); size -= drop; pos -= drop
    }

    fun finish(): ShortArray { push(FloatArray(half), half); return out.copyOf(count) }

    private fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
}

/**
 * Runs the model over the whole song in 16 s pieces (with 1 s of context each side) and returns
 * log-probabilities, frames x 32. [infer] maps one normalised piece to raw model output.
 */
suspend fun songLogProbs(pcm: ShortArray, infer: suspend (FloatArray) -> FloatArray): FloatArray {
    val piece = 16 * 16_000; val context = 16_000; val hop = 320
    val out = FloatArray(pcm.size / hop * SYMBOLS)
    var at = 0
    while (at < pcm.size) {
        val a = max(0, at - context); val b = min(pcm.size, at + piece + context)
        val x = FloatArray(max(4000, b - a))
        for (i in a until b) x[i - a] = pcm[i] / 32768f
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
