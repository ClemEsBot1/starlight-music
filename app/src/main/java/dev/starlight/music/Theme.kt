package dev.starlight.music

import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.provider.Settings
import android.util.LruCache
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.sin
import kotlin.random.Random

// Starry Night palette: deep indigo night, lavender and pink nebula glow.
val Night1 = Color(0xFF070A24)
val Night2 = Color(0xFF151245)
val Night3 = Color(0xFF2E1D5C)
val Lavender = Color(0xFFB8A4FF)
val Pink = Color(0xFFFF8DC7)
val Sub = Color.White.copy(alpha = 0.62f)
val EaseOut = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)

private class Star(val x: Float, val y: Float, val r: Float, val phase: Float, val speed: Float)

@Composable
fun reducedMotion(): Boolean {
    val ctx = LocalContext.current
    return remember { Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }
}

/** Animated night sky: twinkling stars, two nebula glows and an occasional shooting star. */
@Composable
fun Starfield(modifier: Modifier = Modifier, stars: Int = 150) {
    val field = remember { List(stars) { Star(Random.nextFloat(), Random.nextFloat(), Random.nextFloat() * 1.4f + 0.4f, Random.nextFloat() * 6.28f, Random.nextFloat() * 1.2f + 0.4f) } }
    val still = reducedMotion()
    val time by produceState(0f) { if (!still) while (true) withFrameMillis { value = it / 1000f } }
    Canvas(modifier.fillMaxSize()) {
        drawRect(Brush.verticalGradient(listOf(Night1, Night2, Night3)))
        drawCircle(Brush.radialGradient(listOf(Lavender.copy(alpha = 0.16f), Color.Transparent), Offset(size.width * 0.85f, size.height * 0.12f), size.width * 0.8f))
        drawCircle(Brush.radialGradient(listOf(Pink.copy(alpha = 0.10f), Color.Transparent), Offset(size.width * 0.1f, size.height * 0.85f), size.width * 0.9f))
        val t = time // read in draw phase only: no recomposition per frame
        field.forEach { s ->
            val a = 0.25f + 0.75f * ((sin(t * s.speed + s.phase) + 1f) / 2f)
            drawCircle(Color.White.copy(alpha = a), s.r.dp.toPx(), Offset(s.x * size.width, s.y * size.height))
        }
        // Shooting star: one every 9 s, lasting 0.9 s.
        val cycle = t % 9f
        if (!still && cycle < 0.9f) {
            val rnd = Random((t / 9f).toInt())
            val p = EaseOut.transform(cycle / 0.9f)
            val start = Offset(size.width * (0.3f + rnd.nextFloat() * 0.7f), size.height * rnd.nextFloat() * 0.4f)
            val head = start + Offset(-size.width * 0.45f, size.width * 0.25f) * p
            val tail = head - Offset(-size.width * 0.12f, size.width * 0.066f)
            drawLine(
                Brush.linearGradient(listOf(Color.Transparent, Color.White.copy(alpha = 1f - p)), tail, head),
                tail, head, 2.dp.toPx(), StrokeCap.Round,
            )
        }
    }
}

fun Modifier.glass(radius: Dp = 20.dp) = clip(RoundedCornerShape(radius))
    .background(Color.White.copy(alpha = 0.06f))
    .border(1.dp, Color.White.copy(alpha = 0.09f), RoundedCornerShape(radius))

/** Clickable with a subtle press-scale (0.97) so taps feel acknowledged. */
fun Modifier.tap(onClick: () -> Unit) = composed {
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val s by animateFloatAsState(if (pressed) 0.97f else 1f, tween(140, easing = EaseOut), label = "press")
    graphicsLayer { scaleX = s; scaleY = s }.clickable(src, null, onClick = onClick)
}

// ---------- Album art ----------
private val artCache = object : LruCache<String, Any>(60) {}
private val NONE = Any()

suspend fun loadArt(path: String): ImageBitmap? = withContext(Dispatchers.IO) {
    artCache.get(path)?.let { return@withContext it as? ImageBitmap }
    val bmp = runCatching {
        MediaMetadataRetriever().run {
            try { setDataSource(path); embeddedPicture } finally { release() }
        }?.let { b ->
            val o = BitmapFactory.Options().apply { inSampleSize = 2 }
            BitmapFactory.decodeByteArray(b, 0, b.size, o)?.asImageBitmap()
        }
    }.getOrNull()
    artCache.put(path, bmp ?: NONE)
    bmp
}

@Composable
fun rememberArt(path: String?): ImageBitmap? =
    produceState<ImageBitmap?>(null, path) { value = path?.let { loadArt(it) } }.value

@Composable
fun Cover(path: String?, modifier: Modifier = Modifier, radius: Dp = 14.dp) {
    val art = rememberArt(path)
    Box(
        modifier.clip(RoundedCornerShape(radius)).background(Brush.linearGradient(listOf(Night3, Lavender.copy(alpha = 0.5f), Pink.copy(alpha = 0.4f)))),
        contentAlignment = Alignment.Center,
    ) {
        if (art != null) Image(art, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Icon(Icons.Rounded.MusicNote, null, tint = Color.White.copy(alpha = 0.7f))
    }
}
