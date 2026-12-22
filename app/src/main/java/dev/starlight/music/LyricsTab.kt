package dev.starlight.music

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val Good = Color(0xFF8FE3B0)
private val Warm = Color(0xFFFFD08A)

private fun colour(s: LyricState) = when (s) {
    LyricState.WORDLESS -> Sub
    LyricState.NONE -> Pink
    LyricState.TEXT -> Warm
    LyricState.LINES -> Good
}

/** What a song has right now, or what is being done about it. */
@Composable
internal fun LyricStatus(t: Track, work: List<Work>, modifier: Modifier = Modifier) {
    val w = work.filter { it.active }.minByOrNull { it.state } // running before waiting
    val (text, colour) = when {
        w == null -> t.lyricLabel to colour(t.lyricState)
        w.state == WorkState.QUEUED -> "Search queued" to Sub
        else -> "Searching for lyrics…" to Lavender
    }
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(colour))
        Spacer(Modifier.width(6.dp))
        Text(text, color = colour, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun SmallButton(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    OutlinedButton(
        onClick, enabled = enabled, contentPadding = PaddingValues(horizontal = 14.dp),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = Lavender, disabledContentColor = Color.White.copy(alpha = 0.35f)),
    ) { Text(label, fontSize = 13.sp, maxLines = 1) }
}

/** Cancels whatever is waiting or running for one song. */
@Composable
internal fun CancelButton(repo: Repo, t: Track, work: List<Work>) = IconButton({ work.filter { it.active }.forEach { repo.work.cancel(it.id) } }) {
    Icon(Icons.Rounded.Close, "Cancel for ${t.title}", tint = Sub)
}

/** The button every song row in the Lyrics section has. */
@Composable
private fun SongActions(repo: Repo, t: Track, work: List<Work>) {
    if (work.any { it.active }) return CancelButton(repo, t, work)
    // Interludes are never searched. Other songs without lyrics can be: LRCLIB may have them by now.
    if (t.isInterlude) return
    IconButton({ repo.findLyrics(listOf(t)) }) { Icon(Icons.Rounded.Search, "Find lyrics for ${t.title}", tint = Lavender) }
}

/** Filters of the Lyrics section. RESULTS lists the queue and everything it has finished. */
enum class LyricFilter(val label: String) { ALL("All"), RESULTS("Queue & results"), WITH("Has lyrics"), NONE("Lyrics missing"), WORDLESS("Song has no lyrics") }

@Composable
internal fun LyricsTab(repo: Repo, filter: LyricFilter, onFilter: (LyricFilter) -> Unit, sel: Selection) {
    val songs = remember(repo.lib.tracks) { repo.lib.tracks.visible().sortedWith(compareBy({ it.albumKey == UNSORTED }, { it.albumKey.lowercase() }, { it.disc }, { it.trackNumber })) }
    val items = repo.work.items
    val byId = remember(items) { items.groupBy { it.id } }
    val none = remember(songs) { songs.filter { it.lyricState == LyricState.NONE } }
    val with = remember(songs) { songs.filter { it.lyricState >= LyricState.TEXT } }
    val wordless = remember(songs) { songs.filter { it.lyricState == LyricState.WORDLESS } }
    val active = items.count { it.active }
    // Opening the results counts as having seen them, so the banner on Library can go.
    if (filter == LyricFilter.RESULTS) LaunchedEffect(active) { repo.markResultsSeen() }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LyricFilter.entries.forEach { f ->
                val n = when (f) { LyricFilter.ALL -> songs.size; LyricFilter.RESULTS -> items.size; LyricFilter.NONE -> none.size; LyricFilter.WITH -> with.size; LyricFilter.WORDLESS -> wordless.size }
                val sel = f == filter
                Text(
                    "${f.label}  $n", color = if (sel) Color.White else Sub, fontSize = 13.sp, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                    modifier = Modifier.semantics { selected = sel }.clip(CircleShape).background(Color.White.copy(alpha = if (sel) 0.2f else 0.06f))
                        .tap { onFilter(f) }.padding(horizontal = 14.dp, vertical = 8.dp),
                )
            }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (active > 0) SmallButton(if (repo.work.paused) "Resume" else "Pause") { if (repo.work.paused) repo.work.resume() else repo.work.pause() }
            if (active > 0) SmallButton("Cancel all ($active)") { repo.work.stop() }
            if (filter == LyricFilter.RESULTS && items.size > active) SmallButton("Clear results") { repo.work.clearResults() }
            val failed = items.filter { it.state == WorkState.FAILED }
            if (filter == LyricFilter.RESULTS && failed.isNotEmpty()) SmallButton("Retry failed (${failed.size})") { repo.retryFailed() }
            if (filter == LyricFilter.ALL || filter == LyricFilter.NONE)
                SmallButton("Find missing lyrics (${none.size})", none.isNotEmpty()) { repo.findLyrics(none) }
        }
        if (filter == LyricFilter.RESULTS) {
            val tracks = remember(repo.lib.tracks) { repo.lib.tracks.associateBy { it.id } }
            val rows = remember(items, tracks) { items.filter { it.id in tracks }.sortedBy { it.state } } // running, waiting, then results
            if (rows.isEmpty()) return@Column Empty("Nothing queued. Start a lyric search from any song, album or list.")
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
                items(rows, key = { it.id }) { w -> ResultRow(repo, w, tracks.getValue(w.id)) }
            }
            return@Column
        }
        val shown = when (filter) { LyricFilter.NONE -> none; LyricFilter.WITH -> with; LyricFilter.WORDLESS -> wordless; else -> songs }
        if (shown.isEmpty()) return@Column Empty(if (songs.isEmpty()) "No music yet. Open Organise and scan." else "No songs here.")
        LaunchedEffect(shown) { sel.pool = shown }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
            items(shown, key = { it.id }) { t ->
                val work = byId[t.id].orEmpty()
                SongRow(t, Modifier.selectable(sel, listOf(t)) {}, picked = t in sel, status = { LyricStatus(t, work) }) { SongActions(repo, t, work) }
            }
        }
    }
}

@Composable
private fun Empty(text: String) = Box(Modifier.fillMaxSize().padding(32.dp), Alignment.Center) { Text(text, color = Sub) }

@Composable
internal fun SongRow(t: Track, modifier: Modifier = Modifier, titleColour: Color = Color.White, picked: Boolean = false, status: (@Composable () -> Unit)? = null, trailing: @Composable () -> Unit) {
    Row(modifier.fillMaxWidth().background(if (picked) Lavender.copy(alpha = 0.18f) else Color.Transparent).padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(contentAlignment = Alignment.Center) {
            Cover(t.path, Modifier.size(44.dp), 8.dp)
            if (picked) Icon(Icons.Rounded.CheckCircle, null, tint = Lavender, modifier = Modifier.clip(CircleShape).background(Night1).size(26.dp))
        }
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(t.title, color = titleColour, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(if (t.categorised) "${t.artist} · ${t.album}" else t.artist, color = Sub, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            status?.invoke()
        }
        trailing()
    }
}

@Composable
private fun ResultRow(repo: Repo, w: Work, t: Track) {
    val colour = when (w.state) { WorkState.RUNNING -> Lavender; WorkState.QUEUED -> Sub; WorkState.GOOD -> Good; WorkState.NOTHING -> Warm; WorkState.FAILED -> Pink }
    val text = w.note.ifEmpty { when (w.state) { WorkState.QUEUED -> "Waiting"; WorkState.RUNNING -> "Working…"; else -> "" } }
    SongRow(t, status = { Text(text, color = colour, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis) }) {
        if (w.state == WorkState.RUNNING) CircularProgressIndicator(Modifier.padding(end = 10.dp).size(16.dp), color = Lavender, strokeWidth = 2.dp)
        if (w.active) CancelButton(repo, t, listOf(w))
    }
}
