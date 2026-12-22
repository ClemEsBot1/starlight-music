@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package dev.starlight.music

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** What the menus can ask the player to do. */
internal class Playback(val play: (List<Track>, Int) -> Unit, val enqueue: (songs: List<Track>, next: Boolean) -> Unit)

/** Songs picked by pressing and holding. */
@Stable
internal class Selection {
    var ids by mutableStateOf<Set<String>>(emptySet())
        private set
    /** The songs on screen, in order: what "Select all" picks, and the order the picked songs play in. */
    var pool by mutableStateOf<List<Track>>(emptyList())
    val active get() = ids.isNotEmpty()
    operator fun contains(t: Track) = t.id in ids

    fun toggle(songs: List<Track>) {
        val s = songs.map { it.id }.toSet()
        ids = if (ids.containsAll(s)) ids - s else ids + s
    }
    fun selectAll() { ids = ids + pool.map { it.id } }
    fun clear() { ids = emptySet() }

    fun songs(all: List<Track>): List<Track> {
        val shown = pool.map { it.id }.toSet()
        return pool.filter { it.id in ids } + all.filter { it.id in ids && it.id !in shown }
    }
}

/** Tap for the usual action, or to pick while picking. Press and hold starts picking. */
internal fun Modifier.selectable(sel: Selection, songs: List<Track>, onTap: () -> Unit) = this
    .semantics { selected = songs.all { it in sel } }
    .tap(onLong = { sel.toggle(songs) }) { if (sel.active) sel.toggle(songs) else onTap() }

/** Actions for all picked songs. Sits above the mini player. */
@Composable
internal fun SelectionBar(repo: Repo, sel: Selection, playback: Playback) {
    val all = repo.lib.tracks.visible()
    val songs = sel.songs(all)
    // Picked songs can leave the library (blacklisted, rescanned).
    LaunchedEffect(songs.isEmpty()) { if (songs.isEmpty()) sel.clear() }
    val timing = rememberTiming(repo)
    var confirm by remember { mutableStateOf(false) }
    fun then(action: () -> Unit) { action(); sel.clear() }
    Column(Modifier.padding(10.dp, 6.dp, 10.dp, 0.dp).fillMaxWidth().glass(16.dp).background(Lavender.copy(alpha = 0.12f)).padding(start = 14.dp, end = 4.dp, top = 2.dp, bottom = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (songs.size == 1) "1 song selected" else "${songs.size} songs selected", color = Color.White, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            TextButton({ sel.selectAll() }) { Text("Select all", color = Lavender) }
            IconButton({ sel.clear() }) { Icon(Icons.Rounded.Close, "Clear selection", tint = Color.White) }
        }
        Row(Modifier.fillMaxWidth().padding(end = 10.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            BarAction(Icons.Rounded.PlayArrow, "Play") { then { playback.play(songs, 0) } }
            BarAction(Icons.Rounded.SkipNext, "Next") { then { playback.enqueue(songs, true) } }
            BarAction(Icons.AutoMirrored.Rounded.PlaylistAdd, "Queue") { then { playback.enqueue(songs, false) } }
            // Unlikes only when all of them are liked already.
            val allLiked = songs.all { it.id in repo.liked }
            BarAction(if (allLiked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder, if (allLiked) "Unlike" else "Like") { then { repo.like(songs, !allLiked) } }
            BarAction(Icons.Rounded.Search, "Lyrics") { then { repo.findLyrics(songs.filterNot { it.isInterlude }) } }
            BarAction(Icons.Rounded.GraphicEq, "Timing") { timing(songs.filter { it.lyricState != LyricState.WORDS }); if (repo.aiReady) sel.clear() }
            BarAction(Icons.Rounded.Block, "Remove") { confirm = true }
        }
    }
    if (confirm) ConfirmRemove(songs, { confirm = false }) { repo.blacklist(songs); sel.clear() }
}

@Composable
private fun BarAction(icon: ImageVector, label: String, onClick: () -> Unit) {
    Column(Modifier.tap(onClick = onClick).padding(6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(icon, null, tint = Lavender)
        Text(label, color = Color.White, fontSize = 11.sp)
    }
}

@Composable
internal fun ConfirmRemove(songs: List<Track>, onClose: () -> Unit, onConfirm: () -> Unit) = AlertDialog(
    onDismissRequest = onClose,
    title = { Text(if (songs.size == 1) "Remove “${songs[0].title}”?" else "Remove ${songs.size} songs?") },
    text = { Text("Removed songs disappear from Starlight and stay out on every future scan or re-categorisation. The files themselves are not deleted. You can undo this under Organise → Blacklist.") },
    confirmButton = { TextButton({ onConfirm(); onClose() }) { Text("Remove & blacklist", color = Pink) } },
    dismissButton = { TextButton(onClose) { Text("Cancel") } },
)

@Composable
internal fun LikeButton(repo: Repo, t: Track, modifier: Modifier = Modifier) {
    val on = t.id in repo.liked
    IconButton({ repo.like(listOf(t), !on) }, modifier) {
        Icon(if (on) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder, if (on) "Unlike ${t.title}" else "Like ${t.title}", tint = if (on) Pink else Color.White)
    }
}

/** Cover of the Liked Songs album. */
@Composable
internal fun LikedCover(modifier: Modifier, radius: androidx.compose.ui.unit.Dp = 14.dp) = Box(
    modifier.clip(androidx.compose.foundation.shape.RoundedCornerShape(radius)).background(Brush.linearGradient(listOf(Night3, Lavender, Pink))), Alignment.Center,
) { Icon(Icons.Rounded.Favorite, null, tint = Color.White, modifier = Modifier.fillMaxSize(0.36f)) }

/** The ⋮ menu of a song, the same wherever songs are listed. */
@Composable
internal fun SongMenu(repo: Repo, t: Track, playback: Playback, timing: (List<Track>) -> Unit, sel: Selection) {
    var open by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    @Composable
    fun Item(label: String, icon: ImageVector, enabled: Boolean = true, action: () -> Unit) =
        DropdownMenuItem({ Text(label) }, { open = false; action() }, enabled = enabled, leadingIcon = { Icon(icon, null) })
    Box {
        IconButton({ open = true }) { Icon(Icons.Rounded.MoreVert, "More for ${t.title}", tint = Sub) }
        DropdownMenu(open, { open = false }) {
            val liked = t.id in repo.liked
            Item(if (liked) "Unlike" else "Like", if (liked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder) { repo.like(listOf(t), !liked) }
            Item("Play next", Icons.Rounded.SkipNext) { playback.enqueue(listOf(t), true) }
            Item("Add to queue", Icons.AutoMirrored.Rounded.PlaylistAdd) { playback.enqueue(listOf(t), false) }
            Item(if (t.lyrics == null) "Find lyrics" else "Search lyrics again", Icons.Rounded.Search, !t.isInterlude) { repo.findLyrics(listOf(t)) }
            Item("Get word timing", Icons.Rounded.GraphicEq, t.lyricState != LyricState.WORDS && t.lyricState != LyricState.WORDLESS) { timing(listOf(t)) }
            Item("Select", Icons.Rounded.CheckCircle) { sel.toggle(listOf(t)) }
            Item("Remove & blacklist", Icons.Rounded.Block) { confirm = true }
        }
    }
    if (confirm) ConfirmRemove(listOf(t), { confirm = false }) { repo.blacklist(listOf(t)) }
}

@Composable
internal fun Chip(label: String, on: Boolean, onClick: () -> Unit) = Text(
    label, color = if (on) Color.White else Sub, fontSize = 13.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
    modifier = Modifier.semantics { selected = on }.clip(CircleShape).background(if (on) Lavender.copy(alpha = 0.35f) else Color.White.copy(alpha = 0.06f))
        .tap(onClick = onClick).padding(horizontal = 14.dp, vertical = 8.dp),
)

@Composable
internal fun LibraryTab(repo: Repo, q: LibraryQuery, onQuery: (LibraryQuery) -> Unit, sel: Selection, playback: Playback, now: Track?, onAlbum: (String) -> Unit) {
    val all = remember(repo.lib.tracks) { repo.lib.tracks.visible() }
    if (all.isEmpty()) return Box(Modifier.fillMaxSize(), Alignment.Center) { Text("No music yet. Open Organise and scan.", color = Sub) }
    val shown = remember(all, q) { q.apply(all) }
    LaunchedEffect(shown) { sel.pool = shown }
    var sheet by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(horizontal = 16.dp).fillMaxWidth().glass(50.dp).padding(start = 14.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Search, null, tint = Sub, modifier = Modifier.size(20.dp))
            Box(Modifier.weight(1f).padding(horizontal = 10.dp, vertical = 12.dp)) {
                if (q.text.isEmpty()) Text("Search songs, artists, albums", color = Sub, fontSize = 15.sp, maxLines = 1)
                BasicTextField(
                    q.text, { onQuery(q.copy(text = it)) }, Modifier.fillMaxWidth().semantics { contentDescription = "Search library" }, singleLine = true,
                    textStyle = TextStyle(color = Color.White, fontSize = 15.sp), cursorBrush = SolidColor(Lavender),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions { focus.clearFocus() },
                )
            }
            if (q.text.isNotEmpty()) IconButton({ onQuery(q.copy(text = "", searchIn = SearchIn.ALL)); focus.clearFocus() }, Modifier.size(40.dp)) { Icon(Icons.Rounded.Close, "Clear search", tint = Sub) }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(16.dp, 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Chip("Albums", !q.songs) { onQuery(q.copy(songs = false)) }
            Chip("Songs", q.songs) { onQuery(q.copy(songs = true)) }
            Chip(if (q.filters > 0) "Filter & sort · ${q.filters}" else "Filter & sort", q.filters > 0) { focus.clearFocus(); sheet = true }
            // While searching: where to look.
            if (q.text.isNotEmpty()) SearchIn.entries.forEach { s -> Chip("In: ${s.label}", q.searchIn == s) { onQuery(q.copy(searchIn = s)) } }
        }
        if (q.text.isNotEmpty() || q.filters > 0) Row(Modifier.padding(start = 20.dp, end = 16.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (shown.size == 1) "1 song matches" else "${shown.size} songs match", color = Sub, fontSize = 13.sp)
            if (q.filters > 0) Text("Clear filters", color = Lavender, fontSize = 13.sp, modifier = Modifier.padding(start = 12.dp).tap { onQuery(q.copy(years = null, artists = emptySet(), genres = emptySet(), lyrics = LyricChoice.ANY)) })
        }
        if (shown.isEmpty()) return@Column Box(Modifier.fillMaxSize(), Alignment.Center) { Text("Nothing matches.", color = Sub) }
        if (q.songs) SongList(repo, shown, sel, playback, now) else AlbumGrid(shown, remember(repo.lib, shown) { shown.map { it.id }.toSet().let { ids -> repo.lib.likedTracks().filter { it.id in ids } } }, q, sel, onAlbum)
    }
    if (sheet) FilterSheet(all, q, onQuery) { sheet = false }
}

@Composable
private fun SongList(repo: Repo, songs: List<Track>, sel: Selection, playback: Playback, now: Track?) {
    val timing = rememberTiming(repo)
    val work = remember(repo.work.items) { repo.work.items.groupBy { it.id } }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        itemsIndexed(songs, key = { _, t -> t.id }) { i, t ->
            SongRow(
                t, Modifier.selectable(sel, listOf(t)) { playback.play(songs, i) }, if (t.id == now?.id) Lavender else Color.White, t in sel,
                status = { LyricStatus(t, work[t.id].orEmpty()) },
            ) {
                if (t.id in repo.liked) Icon(Icons.Rounded.Favorite, "Liked", tint = Pink, modifier = Modifier.padding(horizontal = 6.dp).size(16.dp))
                Text(fmt(t.durationMs), color = Sub, fontSize = 13.sp)
                SongMenu(repo, t, playback, timing, sel)
            }
        }
    }
}

@Composable
private fun AlbumGrid(shown: List<Track>, liked: List<Track>, q: LibraryQuery, sel: Selection, onAlbum: (String) -> Unit) {
    // Albums keep the order their first matching song has, so sorting works here too.
    val albums = remember(shown, liked) {
        listOfNotNull((LIKED to liked).takeIf { liked.isNotEmpty() }) + shown.groupBy { it.albumKey }.toList().sortedBy { it.first == UNSORTED }
    }
    LazyVerticalGrid(
        GridCells.Adaptive(160.dp), contentPadding = PaddingValues(16.dp, 4.dp, 16.dp, 24.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        items(albums, key = { it.first }) { (key, list) ->
            val first = list.first()
            val name = when (key) { LIKED -> "Liked Songs"; UNSORTED -> "Unsorted"; else -> first.album }
            Column(Modifier.selectable(sel, list) { onAlbum(key) }) {
                Box {
                    if (key == LIKED) LikedCover(Modifier.fillMaxWidth().aspectRatio(1f)) else Cover(first.path, Modifier.fillMaxWidth().aspectRatio(1f))
                    val picked = list.count { it in sel }
                    if (picked > 0) Row(Modifier.padding(8.dp).clip(CircleShape).background(Lavender).padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Check, null, tint = Night1, modifier = Modifier.size(16.dp))
                        Text("$picked", color = Night1, fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 4.dp))
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(name, color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val special = key == UNSORTED || key == LIKED
                val by = if (special) (if (list.size == 1) "1 song" else "${list.size} songs") else first.mainArtist
                Text(if (q.sort == SortBy.YEAR && !special && first.year != null) "${first.year} · $by" else by, color = Sub, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun FilterSheet(all: List<Track>, q: LibraryQuery, onQuery: (LibraryQuery) -> Unit, onClose: () -> Unit) =
    ModalBottomSheet(onClose, containerColor = Night2, contentColor = Color.White) { FilterContent(all, q, onQuery) }

@Composable
internal fun FilterContent(all: List<Track>, q: LibraryQuery, onQuery: (LibraryQuery) -> Unit) {
    @Composable
    fun Section(title: String) = Text(title, color = Color.White, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 16.dp, bottom = 8.dp))
    @Composable
    fun Chips(content: @Composable () -> Unit) = FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
    fun <T> Set<T>.flip(x: T) = if (x in this) this - x else this + x

    Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 32.dp)) {
        Section("Sort by")
        Chips {
            SortBy.entries.forEach { s -> Chip(s.label, q.sort == s) { onQuery(q.copy(sort = s)) } }
            Chip(if (q.reversed) "↑ Reversed" else "↓ Normal order", q.reversed) { onQuery(q.copy(reversed = !q.reversed)) }
        }
        val years = remember(all) { all.mapNotNull { it.year } }
        if (years.isNotEmpty() && years.min() < years.max()) {
            val span = years.min()..years.max()
            val now = q.years ?: span
            Section(if (now.first == now.last) "Year: ${now.first}" else "Years: ${now.first} to ${now.last}")
            RangeSlider(
                now.first.toFloat()..now.last.toFloat(),
                { r -> val y = Math.round(r.start)..Math.round(r.endInclusive); onQuery(q.copy(years = y.takeIf { it != span })) },
                valueRange = span.first.toFloat()..span.last.toFloat(), steps = (span.last - span.first - 1).coerceAtLeast(0),
                colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Lavender, inactiveTrackColor = Color.White.copy(alpha = 0.15f), activeTickColor = Color.Transparent, inactiveTickColor = Color.Transparent),
            )
        }
        Section("Lyrics")
        Chips { LyricChoice.entries.forEach { l -> Chip(l.label, q.lyrics == l) { onQuery(q.copy(lyrics = l)) } } }
        // Most songs first.
        val artists = remember(all) { all.groupingBy { it.mainArtist }.eachCount().entries.sortedByDescending { it.value } }
        if (artists.size > 1) { Section("Artist"); Chips { artists.forEach { (a, n) -> Chip("$a  $n", a in q.artists) { onQuery(q.copy(artists = q.artists.flip(a))) } } } }
        val genres = remember(all) { all.mapNotNull { it.genre }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value } }
        if (genres.size > 1) { Section("Genre"); Chips { genres.forEach { (g, n) -> Chip("$g  $n", g in q.genres) { onQuery(q.copy(genres = q.genres.flip(g))) } } } }
    }
}
