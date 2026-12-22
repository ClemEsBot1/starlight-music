@file:Suppress("DEPRECATION") // MediaRouter: old, but the one API that names the current output on every version

package dev.starlight.music

import android.content.Context
import android.content.Intent
import android.media.MediaRouter
import android.media.MediaRouter2
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeDown
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** The phone's media volume: the same one the side buttons change, so the two always agree. */
@Composable
internal fun VolumeControl(player: PlayerUi) {
    val max = player.maxVolume
    if (max <= 0) return
    var before by remember { mutableIntStateOf((max / 3).coerceAtLeast(1)) } // what un-muting goes back to
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton({ if (player.volume > 0) { before = player.volume; player.changeVolume(0) } else player.changeVolume(before) }) {
            Icon(if (player.volume == 0) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeDown, if (player.volume == 0) "Unmute" else "Mute", tint = Sub)
        }
        Slider(
            player.volume.toFloat(), { player.changeVolume(Math.round(it)) }, Modifier.weight(1f).semantics { contentDescription = "Volume" },
            valueRange = 0f..max.toFloat(),
            colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White.copy(alpha = 0.7f), inactiveTrackColor = Color.White.copy(alpha = 0.2f)),
        )
        IconButton({ player.changeVolume((player.volume + 1).coerceAtMost(max)) }) { Icon(Icons.AutoMirrored.Rounded.VolumeUp, "Louder", tint = Sub) }
    }
}

/** Shows where the music is playing; tapping it opens Android's picker for speakers, headphones and other devices. */
@Composable
internal fun OutputButton() {
    val ctx = LocalContext.current
    val router = remember { ctx.getSystemService(MediaRouter::class.java) }
    fun current() = router?.getSelectedRoute(MediaRouter.ROUTE_TYPE_LIVE_AUDIO)?.getName(ctx)?.toString()?.ifBlank { null } ?: "Devices"
    var name by remember { mutableStateOf(current()) }
    DisposableEffect(router) {
        val cb = object : MediaRouter.SimpleCallback() {
            override fun onRouteSelected(r: MediaRouter, type: Int, info: MediaRouter.RouteInfo) { name = current() }
            override fun onRouteChanged(r: MediaRouter, info: MediaRouter.RouteInfo) { name = current() }
        }
        router?.addCallback(MediaRouter.ROUTE_TYPE_LIVE_AUDIO, cb)
        onDispose { router?.removeCallback(cb) }
    }
    Row(Modifier.glass(50.dp).tap { openOutputPicker(ctx) }.padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Rounded.Devices, "Play on another device. Now:", tint = Color.White, modifier = Modifier.size(18.dp))
        Text(name, color = Color.White, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 8.dp).widthIn(max = 180.dp))
    }
}

/** Android has its own output picker, opened differently on each version. Bluetooth settings if there is none. */
private fun openOutputPicker(ctx: Context) {
    val opened = runCatching {
        when {
            Build.VERSION.SDK_INT >= 34 -> MediaRouter2.getInstance(ctx).showSystemOutputSwitcher()
            Build.VERSION.SDK_INT >= 31 -> {
                val i = Intent("com.android.systemui.action.LAUNCH_MEDIA_OUTPUT_DIALOG").setPackage("com.android.systemui").putExtra("package_name", ctx.packageName)
                ctx.packageManager.queryBroadcastReceivers(i, 0).isNotEmpty().also { if (it) ctx.sendBroadcast(i) }
            }
            else -> {
                ctx.startActivity(Intent("com.android.settings.panel.action.MEDIA_OUTPUT").putExtra("com.android.settings.panel.extra.PACKAGE_NAME", ctx.packageName))
                true
            }
        }
    }.getOrDefault(false)
    if (!opened) runCatching { ctx.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
}
