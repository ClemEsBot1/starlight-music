package dev.starlight.music

import android.net.Uri
import android.os.Bundle
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DragHandle
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import kotlinx.coroutines.launch
import java.io.File

/** Marks songs the user queued, as opposed to the rest of the album that is playing. */
internal const val QUEUED = "queued"
internal val MediaItem.isQueued get() = mediaMetadata.extras?.getBoolean(QUEUED) == true
internal fun queuedExtras() = Bundle().apply { putBoolean(QUEUED, true) }

/** One song in the player. [key] stays the same while the song is only moved, even if it is in the list twice. */
internal data class Entry(val index: Int, val id: String, val key: String)

/** The player's state for the UI, and everything that changes what plays. */
@Stable
internal class PlayerUi(val c: Player) {
    var id by mutableStateOf(c.currentMediaItem?.mediaId)
        private set
    var playing by mutableStateOf(c.isPlaying)
        private set
    /** Songs the user queued that are still to come. The rest of the album follows them but isn't listed. */
    var upcoming by mutableStateOf(readUpcoming())
        private set
    var volume by mutableIntStateOf(c.deviceVolume)
        private set
    var maxVolume by mutableIntStateOf(c.deviceInfo.maxVolume)
        private set

    init {
        c.addListener(object : Player.Listener {
            override fun onEvents(p: Player, e: Player.Events) {
                id = p.currentMediaItem?.mediaId
                playing = p.isPlaying
                volume = p.deviceVolume
                maxVolume = p.deviceInfo.maxVolume
                if (e.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_POSITION_DISCONTINUITY)) upcoming = readUpcoming()
            }
        })
    }

    private fun readUpcoming(): List<Entry> {
        val seen = HashMap<String, Int>()
        return (c.currentMediaItemIndex + 1 until c.mediaItemCount).filter { c.getMediaItemAt(it).isQueued }.map { i ->
            val id = c.getMediaItemAt(i).mediaId
            Entry(i, id, "$id#${seen.merge(id, 1, Int::plus)}")
        }
    }

    private fun item(t: Track, queued: Boolean) = MediaItem.Builder().setMediaId(t.id)
        .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(Uri.fromFile(File(t.path))).build())
        .setMediaMetadata(
            MediaMetadata.Builder().setTitle(t.title).setArtist(t.artist).setAlbumTitle(t.album)
                .setExtras(if (queued) queuedExtras() else null).build(),
        ).build()

    /** Index just after the songs already queued behind the current one. */
    private fun endOfQueued(): Int {
        var i = c.currentMediaItemIndex + 1
        while (i < c.mediaItemCount && c.getMediaItemAt(i).isQueued) i++
        return i
    }

    /** Plays [songs] from [start]. Songs still waiting in the queue are kept and come right after it. */
    fun play(songs: List<Track>, start: Int) {
        val waiting = if (c.mediaItemCount == 0) emptyList() else (c.currentMediaItemIndex + 1 until endOfQueued()).map { c.getMediaItemAt(it) }
        val new = songs.map { item(it, false) }
        c.setMediaItems(new.take(start + 1) + waiting + new.drop(start + 1), start, 0)
        c.prepare()
        c.play()
    }

    /** [next]: straight after the current song. Otherwise behind what is already queued, before the album carries on. */
    fun enqueue(songs: List<Track>, next: Boolean) {
        if (songs.isEmpty()) return
        if (c.mediaItemCount == 0) return play(songs, 0)
        c.addMediaItems(if (next) c.currentMediaItemIndex + 1 else endOfQueued(), songs.map { item(it, true) })
    }

    fun move(from: Int, to: Int) { if (from != to) c.moveMediaItem(from, to) }
    fun remove(index: Int) = c.removeMediaItem(index)
    /** Empties the queue; the album that was playing still carries on. */
    fun clearQueue() { for (e in readUpcoming().reversed()) c.removeMediaItem(e.index) }
    fun changeVolume(to: Int) {
        if (!c.isCommandAvailable(Player.COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS)) return
        volume = to
        c.setDeviceVolume(to, 0)
    }
    fun jumpTo(index: Int) { c.seekToDefaultPosition(index); c.prepare(); c.play() }
}

/** A drag in progress. The list is reordered here while dragging; the player is told once, on drop. */
private class Reorder(val base: List<Entry>) {
    var rows by mutableStateOf(base)
    var dragged by mutableStateOf<String?>(null)
    var offset by mutableFloatStateOf(0f)

    fun drag(dy: Float, list: LazyListState) {
        offset += dy
        val visible = list.layoutInfo.visibleItemsInfo
        val me = visible.firstOrNull { it.key == dragged } ?: return
        val centre = me.offset + offset + me.size / 2
        val over = visible.firstOrNull { it.key != dragged && centre >= it.offset && centre <= it.offset + it.size } ?: return
        val from = rows.indexOfFirst { it.key == dragged }; val to = rows.indexOfFirst { it.key == over.key }
        if (from < 0 || to < 0) return // over the header
        // Keep the viewport still: the list would otherwise follow its first row when that one moves.
        list.requestScrollToItem(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
        rows = rows.toMutableList().apply { add(to, removeAt(from)) }
        offset += me.offset - over.offset
    }
}

@Composable
internal fun QueueScreen(player: PlayerUi, tracks: List<Track>, now: Track, onClose: () -> Unit) {
    val byId = remember(tracks) { tracks.associateBy { it.id } }
    val order = remember(player.upcoming) { Reorder(player.upcoming) }
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    fun drop() {
        val key = order.dragged ?: return
        order.dragged = null; order.offset = 0f
        val from = order.base.firstOrNull { it.key == key } ?: return
        player.move(from.index, order.base[order.rows.indexOfFirst { it.key == key }].index)
    }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Row(Modifier.padding(start = 20.dp, end = 8.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Queue", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            if (order.rows.isNotEmpty()) SmallButton("Clear") { player.clearQueue() }
            IconButton(onClose) { Icon(Icons.Rounded.KeyboardArrowDown, "Close queue", tint = Color.White) }
        }
        LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = 16.dp)) {
            item(key = "now") {
                Column {
                    Label("Now playing")
                    SongRow(now, titleColour = Lavender) { Text(fmt(now.durationMs), color = Sub, fontSize = 13.sp, modifier = Modifier.padding(end = 12.dp)) }
                    val left = order.rows.sumOf { byId[it.id]?.durationMs ?: 0 } / 60_000
                    Label(if (order.rows.isEmpty()) "Queue is empty" else "Up next · ${order.rows.size} ${if (order.rows.size == 1) "song" else "songs"}, $left min")
                    Text(
                        if (order.rows.isEmpty()) "The album or list you are playing carries on by itself. To play something else first, use ⋮ on a song, or the buttons on an album."
                        else "After these, the album or list you were playing carries on.", color = Sub, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 20.dp, vertical = 2.dp))
                }
            }
            itemsIndexed(order.rows, key = { _, e -> e.key }) { i, e ->
                val dragging = order.dragged == e.key
                val t = byId[e.id] ?: Track(e.id, "", "No longer in library")
                fun shift(by: Int): Boolean { player.move(e.index, order.base[i + by].index); return true }
                Row(
                    // Neighbours slide out of the way; the dragged row follows the finger.
                    (if (dragging) Modifier.zIndex(1f).graphicsLayer { translationY = order.offset; scaleX = 1.02f; scaleY = 1.02f } else Modifier.animateItem())
                        .then(if (dragging) Modifier.padding(horizontal = 6.dp).glass(12.dp) else Modifier),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SongRow(t, Modifier.weight(1f).tap { player.jumpTo(e.index) }) {
                        IconButton({ player.remove(e.index) }) { Icon(Icons.Rounded.Close, "Remove ${t.title} from queue", tint = Sub) }
                        Box(
                            Modifier.size(44.dp).semantics {
                                // No label: screen readers get "Move up/down" as actions on the row itself.
                                testTag = "drag ${t.title}"
                                customActions = listOfNotNull(
                                    CustomAccessibilityAction("Move up") { shift(-1) }.takeIf { i > 0 },
                                    CustomAccessibilityAction("Move down") { shift(1) }.takeIf { i < order.rows.lastIndex },
                                )
                            }.pointerInput(order, e.key) {
                                detectDragGestures(
                                    onDragStart = { order.dragged = e.key; order.offset = 0f },
                                    onDragEnd = ::drop,
                                    onDragCancel = { order.dragged = null; order.offset = 0f; order.rows = order.base },
                                ) { change, d ->
                                    change.consume()
                                    order.drag(d.y, list)
                                    // Near the top or bottom edge, scroll along.
                                    val me = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == e.key } ?: return@detectDragGestures
                                    val y = me.offset + order.offset
                                    val by = if (y < list.layoutInfo.viewportStartOffset && d.y < 0) d.y else if (y + me.size > list.layoutInfo.viewportEndOffset && d.y > 0) d.y else 0f
                                    if (by != 0f) scope.launch { order.offset += list.scrollBy(by * 2) }
                                }
                            },
                            Alignment.Center,
                        ) { Icon(Icons.Rounded.DragHandle, null, tint = Sub) }
                    }
                }
            }
        }
    }
}

@Composable
private fun Label(text: String) = Text(text, color = Sub, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 4.dp))
