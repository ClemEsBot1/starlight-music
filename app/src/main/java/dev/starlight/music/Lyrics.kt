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

data class LyricLine(val timeMs: Long, val text: String)

private val TAG = Regex("""\[(\d{1,3}):(\d{1,2}(?:[.:]\d{1,3})?)]""")

/** Parses LRC. Returns synced lines, or null when the text has no timestamps (plain lyrics). */
fun parseLrc(text: String): List<LyricLine>? {
    val out = mutableListOf<LyricLine>()
    text.lineSequence().forEach { raw ->
        val tags = TAG.findAll(raw).toList()
        if (tags.isEmpty()) return@forEach
        val words = raw.substring(tags.last().range.last + 1).replace(Regex("<[^>]*>"), "").trim()
        tags.forEach { m ->
            val sec = m.groupValues[2].replace(':', '.').toDouble()
            out += LyricLine(m.groupValues[1].toLong() * 60_000 + (sec * 1000).toLong(), words)
        }
    }
    return out.sortedBy { it.timeMs }.takeIf { it.isNotEmpty() }
}

/** Index of the line being sung at [pos], or -1 before the first line. */
fun activeLine(lines: List<LyricLine>, pos: Long): Int = lines.indexOfLast { it.timeMs <= pos }

/**
 * Full-screen lyrics in the style of Beautiful Lyrics: a slowly turning, heavily blurred cover
 * behind big bold lines. The current line fills left-to-right as it's sung; distant lines blur out.
 */
@Composable
fun LyricsScreen(track: Track, position: Long, onSeek: (Long) -> Unit, onClose: () -> Unit) {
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
                    Text(track.artist, color = Sub, fontSize = 13.sp, maxLines = 1)
                }
                IconButton(onClose) { Icon(Icons.Rounded.KeyboardArrowDown, "Close lyrics", tint = Color.White) }
            }
            if (lines.isEmpty()) {
                Box(Modifier.fillMaxSize(), Alignment.Center) {
                    Text("No lyrics yet.\nApply a plan from Claude to fetch them.", color = Sub, style = TextStyle(fontSize = 18.sp, fontWeight = FontWeight.SemiBold))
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
                        val progress = if (i == active) lineProgress(line, synced?.getOrNull(i + 1)?.timeMs, position) else 0f
                        LyricRow(line.text, i, active, synced != null, progress) { if (line.timeMs >= 0) onSeek(line.timeMs) }
                    }
                }
            }
        }
    }
}

@Composable
private fun LyricRow(text: String, i: Int, active: Int, synced: Boolean, progress: Float, onTap: () -> Unit) {
    val distance = if (synced && active >= 0) abs(i - active) else 0
    val isActive = synced && i == active
    val scale by animateFloatAsState(if (isActive || !synced) 1f else 0.94f, spring(dampingRatio = 0.8f, stiffness = 300f), label = "scale")
    val alpha by animateFloatAsState(
        when { !synced -> 0.9f; isActive -> 1f; i < active -> 0.45f; else -> 0.32f }, tween(300, easing = EaseOut), label = "alpha",
    )
    val blurDp = if (Build.VERSION.SDK_INT >= 31) (distance.coerceAtMost(4) * 1.2f).dp else 0.dp
    val style = TextStyle(fontSize = 30.sp, lineHeight = 38.sp, fontWeight = FontWeight.ExtraBold, color = Color.White)
    val shown = text.ifBlank { "♪" }
    Text(
        if (isActive) sungText(shown, progress) else AnnotatedString(shown),
        style = style,
        modifier = Modifier
            .fillMaxWidth()
            .tap(onTap)
            .padding(horizontal = 28.dp, vertical = 10.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale; this.alpha = alpha; transformOrigin = TransformOrigin(0f, 0.5f) }
            .blur(blurDp),
    )
}

/**
 * How far through [line] the singer is, 0..1. Lines run until the next timestamp, but when that gap is
 * much longer than the words need (an instrumental break), the fill finishes at a natural pace instead.
 */
fun lineProgress(line: LyricLine, nextMs: Long?, pos: Long): Float {
    val gap = (nextMs ?: (line.timeMs + 5000)) - line.timeMs
    val natural = line.text.length * 80L + 500
    val dur = if (gap > natural * 2) natural * 3 / 2 else gap
    return ((pos - line.timeMs).toFloat() / dur.coerceAtLeast(1)).coerceIn(0f, 1f)
}

private val Dim = Color.White.copy(alpha = 0.42f)

/** Text filled in reading order: sung characters white, the next one fading in, the rest dim. */
fun sungText(text: String, progress: Float): AnnotatedString = buildAnnotatedString {
    val pos = progress * text.length
    val full = pos.toInt().coerceAtMost(text.length)
    withStyle(SpanStyle(color = Color.White)) { append(text, 0, full) }
    if (full < text.length) {
        withStyle(SpanStyle(color = lerp(Dim, Color.White, pos - full))) { append(text[full]) }
        withStyle(SpanStyle(color = Dim)) { append(text, full + 1, text.length) }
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
