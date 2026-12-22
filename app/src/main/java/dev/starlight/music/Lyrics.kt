package dev.starlight.music

import android.os.Build
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs

data class Word(val timeMs: Long, val text: String)

/** A lyric line. [words] (with [endMs]) is present only when the lyrics carry real per-word timing. */
data class LyricLine(val timeMs: Long, val text: String, val words: List<Word>? = null, val endMs: Long? = null)

private val TAG = Regex("""\[(\d{1,3}):(\d{1,2}(?:[.:]\d{1,3})?)]""")
private val WORD_TAG = Regex("""<(\d{1,3}):(\d{1,2}(?:[.:]\d{1,3})?)>""")
private fun ms(min: String, sec: String) = min.toLong() * 60_000 + Math.round(sec.replace(':', '.').toDouble() * 1000)

/**
 * Parses LRC, including word-timed ("enhanced") LRC: `[00:11.690]<00:11.690>Good <00:12.528>morning<00:13.173>`.
 * Returns synced lines, or null when the text has no timestamps (plain lyrics).
 */
fun parseLrc(text: String): List<LyricLine>? {
    val out = mutableListOf<LyricLine>()
    text.lineSequence().forEach { raw ->
        val tags = TAG.findAll(raw).toList()
        if (tags.isEmpty()) return@forEach
        val body = raw.substring(tags.last().range.last + 1)
        val marks = WORD_TAG.findAll(body).toList()
        var words: List<Word>? = null
        var end: Long? = null
        if (marks.isNotEmpty()) {
            words = marks.mapIndexed { i, m ->
                Word(ms(m.groupValues[1], m.groupValues[2]), body.substring(m.range.last + 1, marks.getOrNull(i + 1)?.range?.first ?: body.length))
            }
            // A trailing tag with no text marks when the line ends.
            if (words.last().text.isEmpty()) { end = words.last().timeMs; words = words.dropLast(1) }
            if (words.isEmpty()) words = null
        }
        val plain = WORD_TAG.replace(body, "").trim()
        tags.forEach { m -> out += LyricLine(ms(m.groupValues[1], m.groupValues[2]), plain, words, end) }
    }
    return out.sortedBy { it.timeMs }.takeIf { it.isNotEmpty() }
}

/**
 * Converts LRCLIB's `lyricsfile` (YAML with start_ms per word) to word-timed LRC.
 * Only the `lines:` section is read; values may be plain, 'single' or "double" quoted.
 */
fun lyricsfileToLrc(yaml: String): String? {
    fun unquote(v: String): String {
        val t = v.trim()
        return when {
            t.length >= 2 && t.startsWith("'") && t.endsWith("'") -> t.substring(1, t.length - 1).replace("''", "'")
            t.length >= 2 && t.startsWith("\"") && t.endsWith("\"") -> t.substring(1, t.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
            else -> t
        }
    }
    fun ts(ms: Long) = "%02d:%02d.%03d".format(ms / 60_000, ms / 1000 % 60, ms % 1000)
    val out = StringBuilder()
    var inLines = false
    var lineIndent = -1          // indent of "- " line items; keys sit 2 deeper; anything deeper is a sub-list
    var sub: String? = null      // which sub-list we're in ("words", "vocalist", ...)
    var text = ""; var start = -1L; var end = -1L
    val words = mutableListOf<Word>()
    var wText: String? = null; var wStart = -1L
    var last: String? = null     // "line" or "word": where a wrapped (multi-row) value continues
    fun commitWord() { if (wText != null && wStart >= 0) words += Word(wStart, wText!!); wText = null; wStart = -1 }
    fun flush() {
        commitWord()
        if (start >= 0) {
            out.append('[').append(ts(start)).append(']')
            if (words.isEmpty()) out.append(text)
            else { words.forEach { out.append('<').append(ts(it.timeMs)).append('>').append(it.text) }; if (end > 0) out.append('<').append(ts(end)).append('>') }
            out.append('\n')
        }
        text = ""; start = -1; end = -1; words.clear(); sub = null
    }
    for (raw in yaml.lines()) {
        if (raw.isBlank()) continue
        if (raw[0] != ' ' && raw[0] != '-') { // top-level key
            if (inLines) flush()
            inLines = raw.startsWith("lines:")
            continue
        }
        if (!inLines) continue
        val indent = raw.length - raw.trimStart().length
        var c = raw.trimStart()
        val item = c.startsWith("-")
        if (item) c = c.removePrefix("-").trimStart()
        if (lineIndent < 0 && item) lineIndent = indent
        if (!item && !Regex("^[A-Za-z_]+:").containsMatchIn(c)) { // continuation of a long wrapped value
            when (last) { "line" -> text = "$text ${unquote(c)}"; "word" -> wText = "$wText ${unquote(c)}" }
            continue
        }
        last = null
        val key = c.substringBefore(':', "").trim()
        val value = unquote(c.substringAfter(':', ""))
        fun lineKey() = when (key) {
            "text" -> { text = value; last = "line" }
            "start_ms" -> start = value.toLongOrNull() ?: -1
            "end_ms" -> end = value.toLongOrNull() ?: -1
            else -> sub = key
        }
        fun wordKey() { if (sub == "words") when (key) { "text" -> { wText = value; last = "word" }; "start_ms" -> wStart = value.toLongOrNull() ?: -1 } }
        when {
            item && indent == lineIndent -> { flush(); lineKey() }
            !item && indent == lineIndent + 2 -> lineKey()
            item && indent > lineIndent -> { if (sub == "words") commitWord(); wordKey() }
            !item && indent > lineIndent + 2 -> wordKey()
        }
    }
    flush()
    return out.toString().takeIf { it.isNotBlank() }
}

/** Index of the line being sung at [pos], or -1 before the first line. */
fun activeLine(lines: List<LyricLine>, pos: Long): Int = lines.indexOfLast { it.timeMs <= pos }

/**
 * Full-screen lyrics in the style of Beautiful Lyrics: a slowly turning, heavily blurred cover
 * behind big bold lines. The current line fills left-to-right as it's sung; distant lines blur out.
 */
@Composable
fun LyricsScreen(repo: Repo, track: Track, position: Long, onSeek: (Long) -> Unit, onClose: () -> Unit) {
    val timing = rememberTiming(repo)
    val work = repo.work.items.filter { it.id == track.id }
    val synced = remember(track.lyrics) { track.lyrics?.let(::parseLrc) }
    val lines = synced ?: track.lyrics?.lines()?.map { LyricLine(-1, it) }.orEmpty()
    val active = if (synced != null) activeLine(synced, position + 150) else -1

    Box(Modifier.fillMaxSize().background(Night1)) {
        DynamicBackground(track.path)
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            Row(Modifier.padding(16.dp, 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Cover(track.path, Modifier.size(48.dp), 8.dp)
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text(track.title, color = Color.White, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(track.artist, color = Sub, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (track.lyricState > LyricState.NONE) LyricStatus(track, work)
                }
                if (track.lyricState in LyricState.TEXT..LyricState.SOME_WORDS && work.none { it.active }) SmallButton("Get timing") { timing(listOf(track)) }
                if (work.any { it.active }) CancelButton(repo, track, work)
                IconButton(onClose) { Icon(Icons.Rounded.KeyboardArrowDown, "Close lyrics", tint = Color.White) }
            }
            if (track.lyricState == LyricState.WORDLESS) {
                Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) {
                    Icon(Icons.Rounded.MusicNote, null, tint = Color.White.copy(alpha = 0.85f), modifier = Modifier.size(96.dp))
                    Text("Song has no lyrics", color = Sub, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 16.dp))
                }
                return@Column
            }
            if (lines.isEmpty()) {
                Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) {
                    Text("No lyrics yet", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                    val last = work.lastOrNull { it.kind == Kind.LYRICS }
                    if (last != null) Text(last.note.ifEmpty { "Searching…" }, color = Sub, modifier = Modifier.padding(top = 6.dp))
                    Spacer(Modifier.size(16.dp))
                    SmallButton("Find lyrics", last?.active != true) { repo.findLyrics(listOf(track)) }
                }
                return@Column
            }
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val h = maxHeight
                val list = rememberLazyListState()
                LaunchedEffect(active) { if (active >= 0) list.animateScrollToItem(active) }
                LazyColumn(
                    state = list,
                    contentPadding = PaddingValues(top = if (synced != null) h * 0.3f else 24.dp, bottom = h * 0.6f),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    itemsIndexed(lines) { i, line ->
                        LyricRow(line, synced?.getOrNull(i + 1)?.timeMs, position, i, active, synced != null) { if (line.timeMs >= 0) onSeek(line.timeMs) }
                    }
                }
            }
        }
    }
}

@Composable
private fun LyricRow(line: LyricLine, nextMs: Long?, position: Long, i: Int, active: Int, synced: Boolean, onTap: () -> Unit) {
    val distance = if (synced && active >= 0) abs(i - active) else 0
    val isActive = synced && i == active
    val scale by animateFloatAsState(if (isActive || !synced) 1f else 0.94f, spring(dampingRatio = 0.8f, stiffness = 300f), label = "scale")
    val alpha by animateFloatAsState(
        when { !synced -> 0.9f; isActive -> 1f; i < active -> 0.45f; else -> 0.32f }, tween(300, easing = EaseOut), label = "alpha",
    )
    val blurDp = if (Build.VERSION.SDK_INT >= 31) (distance.coerceAtMost(4) * 1.2f).dp else 0.dp
    val style = TextStyle(fontSize = 30.sp, lineHeight = 38.sp, fontWeight = FontWeight.ExtraBold, color = Color.White)
    Text(
        if (isActive) sungText(line, nextMs, position) else AnnotatedString(line.text.ifBlank { "♪" }),
        style = style,
        modifier = Modifier
            .fillMaxWidth()
            .tap(onTap)
            .padding(horizontal = 28.dp, vertical = 10.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale; this.alpha = alpha; transformOrigin = TransformOrigin(0f, 0.5f) }
            .blur(blurDp),
    )
}

private val Dim = Color.White.copy(alpha = 0.42f)

/**
 * The active line, coloured as it is sung. With word timing, each word fills across its own
 * duration (until the next word starts), so the fill follows the singer's real pace.
 * Without word timing the whole line lights up at once: guessing a pace looks wrong.
 */
fun sungText(line: LyricLine, nextMs: Long?, pos: Long): AnnotatedString = buildAnnotatedString {
    val words = line.words
    if (words == null) {
        withStyle(SpanStyle(color = Color.White)) { append(line.text.ifBlank { "♪" }) }
        return@buildAnnotatedString
    }
    words.forEachIndexed { i, w ->
        val end = words.getOrNull(i + 1)?.timeMs ?: line.endMs ?: nextMs ?: (w.timeMs + 600)
        // Cap a word's fill at 1.5 s so a held note before a pause doesn't crawl.
        val dur = (end - w.timeMs).coerceIn(1, 1500)
        val f = ((pos - w.timeMs).toFloat() / dur).coerceIn(0f, 1f)
        val chars = f * w.text.length
        val full = chars.toInt().coerceAtMost(w.text.length)
        withStyle(SpanStyle(color = Color.White)) { append(w.text, 0, full) }
        if (full < w.text.length) {
            withStyle(SpanStyle(color = lerp(Dim, Color.White, chars - full))) { append(w.text[full]) }
            withStyle(SpanStyle(color = Dim)) { append(w.text, full + 1, w.text.length) }
        }
    }
}

/** Cover art blown up, blurred and slowly rotating: the "dynamic background". */
@Composable
fun DynamicBackground(path: String) {
    val art = rememberArt(path)
    val still = reducedMotion()
    val spin = rememberInfiniteTransition(label = "bg")
    val angle by spin.animateFloat(0f, 360f, infiniteRepeatable(tween(90_000, easing = LinearEasing), RepeatMode.Restart), label = "angle")
    val canBlur = Build.VERSION.SDK_INT >= 31
    if (art != null && canBlur) {
        Image(
            art, null, contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize()
                .graphicsLayer { scaleX = 2.2f; scaleY = 2.2f; rotationZ = if (still) 0f else angle }
                .blur(70.dp),
        )
    } else {
        Starfield(stars = 90)
    }
    Spacer(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.35f), Color.Black.copy(alpha = 0.55f)))))
}
