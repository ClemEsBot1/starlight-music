package dev.starlight.music

import android.graphics.BitmapFactory
import android.os.Build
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
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.exp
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

/**
 * Lets lists move the night sky: stars drift with the scroll, near (big) ones further than far ones, and a
 * fast fling smears them slightly. Attach with Modifier.nestedScroll(sky) above the lists.
 */
class Sky : NestedScrollConnection {
    private var target = 0f
    var offset by mutableFloatStateOf(0f)
        private set
    /** Scroll speed in screen heights per second, smoothed. */
    var speed by mutableFloatStateOf(0f)
        private set

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        target += consumed.y
        return Offset.Zero
    }

    /** Eases towards the scroll position; called once per frame with the frame time in seconds. */
    fun step(dt: Float, height: Float) {
        if (dt <= 0f || height <= 0f) return
        val move = (target - offset) * (1f - exp(-14f * dt))
        if (abs(target - offset) < 0.5f) offset = target else offset += move
        val now = abs(move) / dt / height
        speed += (now - speed) * (1f - exp(-10f * dt))
        if (speed < 0.02f) speed = 0f
    }
}

/** Animated night sky: twinkling stars, two nebula glows and an occasional shooting star. */
@Composable
fun Starfield(modifier: Modifier = Modifier, stars: Int = 150, sky: Sky? = null) {
    val field = remember { List(stars) { Star(Random.nextFloat(), Random.nextFloat(), Random.nextFloat() * 1.4f + 0.4f, Random.nextFloat() * 6.28f, Random.nextFloat() * 1.2f + 0.4f) } }
    val still = reducedMotion()
    val height = LocalWindowInfo.current.containerSize.height.toFloat()
    val time by produceState(0f, height) {
        var last = 0L
        if (!still) while (true) withFrameMillis {
            value = it / 1000f
            if (last > 0) sky?.step(((it - last) / 1000f).coerceAtMost(0.05f), height)
            last = it
        }
    }
    // Light motion blur along the scroll direction, only above a brisk scroll (Android 12+).
    val smear = if (sky == null || still || Build.VERSION.SDK_INT < 31) Modifier else Modifier.graphicsLayer {
        val b = ((sky.speed - 0.8f) * 3f).coerceIn(0f, 7f)
        renderEffect = if (b > 0.3f) BlurEffect(0.4f + b * 0.15f, b.dp.toPx() / 2, TileMode.Clamp) else null
    }
    Canvas(modifier.fillMaxSize().then(smear)) {
        drawRect(Brush.verticalGradient(listOf(Night1, Night2, Night3)))
        drawRect(Brush.radialGradient(listOf(Lavender.copy(alpha = 0.16f), Color.Transparent), Offset(size.width * 0.85f, size.height * 0.12f), size.width * 0.8f))
        drawRect(Brush.radialGradient(listOf(Pink.copy(alpha = 0.10f), Color.Transparent), Offset(size.width * 0.1f, size.height * 0.85f), size.width * 0.9f))
        val shift = if (still) 0f else sky?.offset ?: 0f
        val t = time // read in draw phase only: no recomposition per frame
        field.forEach { s ->
            val a = 0.25f + 0.75f * ((sin(t * s.speed + s.phase) + 1f) / 2f)
            val y = (s.y * size.height + shift * (0.06f + 0.1f * s.r)).mod(size.height) // bigger = nearer = moves more
            drawCircle(Color.White.copy(alpha = a), s.r.dp.toPx(), Offset(s.x * size.width, y))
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

fun Modifier.tap(onClick: () -> Unit) = tap(null, onClick)

/** Clickable with a subtle press-scale (0.97) so taps feel acknowledged; optionally also press-and-hold. */
fun Modifier.tap(onLong: (() -> Unit)?, onClick: () -> Unit) = composed {
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val s by animateFloatAsState(if (pressed) 0.97f else 1f, tween(140, easing = EaseOut), label = "press")
    graphicsLayer { scaleX = s; scaleY = s }.combinedClickable(src, null, onLongClick = onLong, onClick = onClick)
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
