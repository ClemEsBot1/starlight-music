package dev.starlight.music

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private var controller by mutableStateOf<MediaController?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val repo = (application as App).repo
        if (savedInstanceState == null) receive(intent)
        // Needed for the media notification (and the status-bar island that mirrors it).
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Lavender, secondary = Pink, surface = Night2, background = Night1)) {
                controller?.let { App(repo, it) } ?: Starfield()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent)
    }

    /** A plan shared or opened from another app (e.g. Claude): as a file, or as pasted text. */
    private fun receive(i: Intent?) {
        val repo = (application as App).repo
        when (i?.action) {
            Intent.ACTION_VIEW -> i.data?.let(repo::apply)
            Intent.ACTION_SEND -> androidx.core.content.IntentCompat.getParcelableExtra(i, Intent.EXTRA_STREAM, Uri::class.java)?.let(repo::apply)
                ?: i.getStringExtra(Intent.EXTRA_TEXT)?.let(repo::applyText)
        }
    }

    override fun onStart() {
        super.onStart()
        val f = MediaController.Builder(this, SessionToken(this, ComponentName(this, PlaybackService::class.java))).buildAsync()
        f.addListener({ controller = f.get() }, ContextCompat.getMainExecutor(this))
    }

    override fun onStop() {
        controller?.release()
        controller = null
        super.onStop()
    }
}

private sealed interface Screen {
    data object Home : Screen
    data class Album(val key: String) : Screen
    data object Player : Screen
    data object Lyrics : Screen
    data object Queue : Screen
    data object Changelog : Screen
}

@Composable
private fun position(c: Player, fast: Boolean): Long {
    var pos by remember { mutableLongStateOf(c.currentPosition) }
    LaunchedEffect(c, fast) { while (true) { pos = c.currentPosition; delay(if (fast) 50 else 500) } }
    return pos
}

@Composable
private fun App(repo: Repo, controller: MediaController) {
    val player = remember(controller) { PlayerUi(controller) }
    var stack by remember { mutableStateOf(listOf<Screen>(Screen.Home)) }
    var tab by rememberSaveable { mutableStateOf(if (repo.lib.tracks.isEmpty()) Tab.Organise else Tab.Library) }
    var filter by rememberSaveable { mutableStateOf(LyricFilter.ALL) }
    val sky = remember { Sky() }
    fun go(s: Screen) { stack = stack + s }
    fun back() { stack = stack.dropLast(1) }
    BackHandler(stack.size > 1) { back() }

    val tracks = repo.lib.tracks
    val now = tracks.firstOrNull { it.id == player.id }
    LaunchedEffect(Unit) { repo.checkUpdate(); repo.restoreWork(); repo.upgradeLyrics() }
    LaunchedEffect(now?.id, now?.lyricState, repo.aiReady) { repo.aiOnPlay(now) }

    // One shared night sky behind the menus, and the mini player docked under every menu.
    val menu = stack.last().let { it is Screen.Home || it is Screen.Album || it is Screen.Queue || it is Screen.Changelog }
    Box(Modifier.fillMaxSize().nestedScroll(sky)) {
        Starfield(sky = sky)
        Column(Modifier.fillMaxSize()) {
            AnimatedContent(
                stack.last(), Modifier.weight(1f),
                transitionSpec = { (fadeIn(tween(220)) + scaleIn(tween(220), initialScale = 0.98f)) togetherWith fadeOut(tween(150)) },
                label = "nav",
            ) { screen ->
                when (screen) {
                    Screen.Home -> Home(repo, tab, { tab = it }, filter, { filter = it }, { go(Screen.Changelog) }) { go(Screen.Album(it)) }
                    Screen.Changelog -> ChangelogScreen(repo, ::back)
                    is Screen.Album -> AlbumScreen(repo, screen.key, player, now, ::back)
                    Screen.Player -> now?.let { PlayerScreen(player, it, ::back, { go(Screen.Queue) }) { go(Screen.Lyrics) } } ?: LaunchedEffect(Unit) { back() }
                    Screen.Queue -> now?.let { QueueScreen(player, tracks, it, ::back) } ?: LaunchedEffect(Unit) { back() }
                    Screen.Lyrics -> now?.let { LyricsScreen(repo, it, position(player.c, true), { p -> player.c.seekTo(p) }, ::back) } ?: LaunchedEffect(Unit) { back() }
                }
            }
            if (menu) {
                if (now != null) MiniPlayer(player, now, { if (stack.last() != Screen.Queue) go(Screen.Queue) }) {
                    // From the queue, go back to the player it was opened from instead of stacking another one.
                    if (stack.getOrNull(stack.size - 2) == Screen.Player) back() else go(Screen.Player)
                } else Spacer(Modifier.navigationBarsPadding())
            }
        }
    }
}

// ---------- Home ----------
internal enum class Tab { Library, Lyrics, Organise }

@Composable
internal fun Home(repo: Repo, tab: Tab, onTab: (Tab) -> Unit, filter: LyricFilter, onFilter: (LyricFilter) -> Unit, onChangelog: () -> Unit, onAlbum: (String) -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            Row(Modifier.padding(20.dp, 16.dp, 16.dp, 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Starlight", fontSize = 34.sp, fontWeight = FontWeight.Black, modifier = Modifier.weight(1f),
                    style = LocalTextStyle.current.copy(brush = Brush.linearGradient(listOf(Color.White, Lavender, Pink))),
                )
                Row(Modifier.glass(50.dp).tap(onChangelog).padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.History, "Changelog", tint = Lavender, modifier = Modifier.size(16.dp))
                    Text(repo.installedVersion, color = Sub, fontSize = 13.sp, modifier = Modifier.padding(start = 6.dp))
                }
            }
            Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Tab.entries.forEach { i ->
                    val sel = tab == i
                    Text(
                        i.name, color = if (sel) Night1 else Color.White, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clip(CircleShape)
                            .background(if (sel) Lavender else Color.White.copy(alpha = 0.08f))
                            .tap { onTab(i) }.padding(horizontal = 18.dp, vertical = 8.dp),
                    )
                }
            }
            repo.update?.let { u ->
                Row(Modifier.padding(16.dp, 12.dp, 16.dp, 0.dp).fillMaxWidth().glass(16.dp).padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.SystemUpdate, null, tint = Lavender)
                    Text(repo.updating ?: "Starlight ${u.version} is available", color = Color.White, modifier = Modifier.weight(1f).tap(onChangelog).padding(horizontal = 12.dp))
                    TextButton({
                        // Android asks once per app before it may install updates.
                        if (ctx.packageManager.canRequestPackageInstalls()) repo.installUpdate(u)
                        else ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}")))
                    }, enabled = repo.updating == null) { Text("Update", color = Lavender, fontWeight = FontWeight.Bold) }
                }
            }
            Spacer(Modifier.height(12.dp))
            // What's going on. Tapping the lyrics line opens all its results.
            if (tab != Tab.Lyrics) repo.workSummary?.let {
                Row(
                    Modifier.padding(16.dp, 0.dp, 16.dp, 12.dp).fillMaxWidth().glass(16.dp)
                        .tap { onFilter(LyricFilter.RESULTS); onTab(Tab.Lyrics) }.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val active = repo.work.items.any { w -> w.active }
                    if (active && !repo.work.paused) CircularProgressIndicator(Modifier.size(16.dp), color = Lavender, strokeWidth = 2.dp)
                    else Icon(Icons.Rounded.Lyrics, null, tint = Lavender, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(10.dp))
                    Text(it, color = Color.White, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    if (active) IconButton({ if (repo.work.paused) repo.work.resume() else repo.work.pause() }, Modifier.size(32.dp)) {
                        Icon(if (repo.work.paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause, if (repo.work.paused) "Resume lyrics" else "Pause lyrics", tint = Lavender)
                    }
                    Icon(Icons.Rounded.ChevronRight, "Show results", tint = Sub, modifier = Modifier.size(18.dp))
                }
            }
            if (tab == Tab.Library) repo.busy?.let {
                Row(Modifier.padding(16.dp, 0.dp, 16.dp, 12.dp).fillMaxWidth().glass(16.dp).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(16.dp), color = Lavender, strokeWidth = 2.dp); Spacer(Modifier.width(10.dp)); Text(it, color = Color.White, fontSize = 13.sp)
                }
            }
            Box(Modifier.weight(1f)) {
                when (tab) {
                    Tab.Library -> LibraryGrid(repo, onAlbum)
                    Tab.Lyrics -> LyricsTab(repo, filter, onFilter)
                    Tab.Organise -> Organise(repo)
                }
            }
        }
    }
}

@Composable
private fun LibraryGrid(repo: Repo, onAlbum: (String) -> Unit) {
    val albums = remember(repo.lib.tracks) {
        repo.lib.tracks.visible().groupBy { it.albumKey }.entries
            .sortedWith(compareBy({ it.key == UNSORTED }, { it.key.lowercase() }))
    }
    if (albums.isEmpty()) {
        Box(Modifier.fillMaxSize(), Alignment.Center) { Text("No music yet. Open Organise and scan.", color = Sub) }
        return
    }
    LazyVerticalGrid(
        GridCells.Adaptive(160.dp), contentPadding = PaddingValues(16.dp, 4.dp, 16.dp, 24.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        items(albums, key = { it.key }) { (key, list) ->
            val first = list.first()
            Column(Modifier.tap { onAlbum(key) }) {
                Cover(first.path, Modifier.fillMaxWidth().aspectRatio(1f))
                Spacer(Modifier.height(8.dp))
                Text(if (key == UNSORTED) "Unsorted" else first.album, color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (key == UNSORTED) "${list.size} songs" else first.albumArtist ?: first.artist, color = Sub, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun MiniPlayer(player: PlayerUi, t: Track, onQueue: () -> Unit, onOpen: () -> Unit) {
    val pos = position(player.c, false)
    val dur = player.c.duration.takeIf { it > 0 } ?: t.durationMs
    Column(Modifier.navigationBarsPadding().padding(10.dp, 6.dp, 10.dp, 10.dp).fillMaxWidth().glass(16.dp).tap(onOpen)) {
    Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Cover(t.path, Modifier.size(44.dp), 8.dp)
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(t.title, color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(t.artist, color = Sub, fontSize = 12.sp, maxLines = 1)
        }
        IconButton({ if (player.playing) player.c.pause() else player.c.play() }) {
            Icon(if (player.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (player.playing) "Pause" else "Play", tint = Color.White)
        }
        IconButton(onQueue) { Icon(Icons.AutoMirrored.Rounded.QueueMusic, "Queue", tint = Color.White) }
    }
    // Song progress along the bottom edge of the bar.
    Box(Modifier.fillMaxWidth().height(3.dp).background(Color.White.copy(alpha = 0.12f))) {
        Box(Modifier.fillMaxWidth(if (dur > 0) (pos.toFloat() / dur).coerceIn(0f, 1f) else 0f).fillMaxHeight().background(Lavender))
    }
    }
}

// ---------- Album ----------
@Composable
private fun AlbumScreen(repo: Repo, key: String, player: PlayerUi, now: Track?, onBack: () -> Unit) =
    AlbumScreen(repo, key, now, { list, i -> player.play(list, i) }, player::enqueue, onBack)

@Composable
internal fun AlbumScreen(repo: Repo, key: String, now: Track?, play: (List<Track>, Int) -> Unit, enqueue: (List<Track>, Boolean) -> Unit, onBack: () -> Unit) {
    val list = repo.lib.tracks.visible().filter { it.albumKey == key }.sortedWith(compareBy({ it.disc }, { it.trackNumber }, { it.title }))
    var confirm by remember { mutableStateOf<Track?>(null) }
    LaunchedEffect(list.isEmpty()) { if (list.isEmpty()) onBack() }
    if (list.isEmpty()) return
    val head = list.first()
    val timing = rememberTiming(repo)
    val ctx = androidx.compose.ui.platform.LocalContext.current
    fun queue(songs: List<Track>, next: Boolean) {
        enqueue(songs, next)
        val what = if (songs.size == 1) songs[0].title else "${songs.size} songs"
        android.widget.Toast.makeText(ctx, if (next) "Playing next: $what" else "Added to queue: $what", android.widget.Toast.LENGTH_SHORT).show()
    }
    val work = repo.work.items.groupBy { it.id }
    val rows = albumRows(list, repo.lib.albums.firstOrNull { it.key == key })
    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding(), bottom = 12.dp)) {
            item {
                IconButton(onBack, Modifier.padding(8.dp)) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back", tint = Color.White) }
                Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Cover(head.path, Modifier.fillMaxWidth(0.7f).aspectRatio(1f), 18.dp)
                    Spacer(Modifier.height(16.dp))
                    Text(if (key == UNSORTED) "Unsorted" else head.album, color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                    Text(if (key == UNSORTED) "Not categorised yet" else listOfNotNull(head.albumArtist ?: head.artist, head.year?.toString()).joinToString(" · "), color = Sub)
                    Spacer(Modifier.height(16.dp))
                    Button({ play(list, 0) }, colors = ButtonDefaults.buttonColors(containerColor = Lavender, contentColor = Night1)) {
                        Icon(Icons.Rounded.PlayArrow, null); Text("Play", fontWeight = FontWeight.Bold)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SmallButton("Play next") { queue(list, true) }
                        SmallButton("Add to queue") { queue(list, false) }
                    }
                    // Whole-album versions of the buttons each song has: only the songs that need it are queued.
                    fun waiting(t: Track, k: Kind) = work[t.id].orEmpty().any { it.active && it.kind == k }
                    val noLyrics = list.filter { it.lyricState == LyricState.NONE && !waiting(it, Kind.LYRICS) }
                    val noTiming = list.filter { it.lyricState != LyricState.WORDS && it.lyricState != LyricState.WORDLESS && !waiting(it, Kind.TIMING) }
                    val sung = list.filter { it.lyricState != LyricState.WORDLESS }
                    Text("Lyrics on ${sung.count { it.lyrics != null }} of ${sung.size} · word timing on ${sung.count { it.lyricState == LyricState.WORDS }}", color = Sub, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SmallButton("Find lyrics (${noLyrics.size})", noLyrics.isNotEmpty()) { repo.findLyrics(noLyrics) }
                        SmallButton("Get timing (${noTiming.size})", noTiming.isNotEmpty()) { timing(noTiming) }
                    }
                    Spacer(Modifier.height(8.dp))
                }
            }
            items(rows, key = { if (it is Have) it.track.id else "missing${(it as Missing).number}" }) { row ->
                if (row is Missing) {
                    Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 20.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("${row.number}", color = Color.White.copy(alpha = 0.25f), modifier = Modifier.width(28.dp))
                        Text(row.title, color = Color.White.copy(alpha = 0.3f), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Text("Missing", color = Color.White.copy(alpha = 0.3f), fontSize = 12.sp)
                    }
                    return@items
                }
                val t = (row as Have).track
                var menu by remember { mutableStateOf(false) }
                Row(
                    Modifier.fillMaxWidth().tap { play(list, list.indexOf(t)) }.padding(start = 24.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(if (t.trackNumber > 0) "${t.trackNumber}" else "•", color = Sub, modifier = Modifier.width(28.dp))
                    Column(Modifier.weight(1f)) {
                        Text(t.title, color = if (t.id == now?.id) Lavender else Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(t.artist, color = Sub, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        LyricStatus(t, work[t.id].orEmpty())
                    }
                    // The next useful step for this song, if any. Both actions are always in the menu.
                    if (work[t.id].orEmpty().any { it.active }) CancelButton(repo, t, work[t.id].orEmpty())
                    else when (t.lyricState) {
                        LyricState.NONE -> IconButton({ repo.findLyrics(listOf(t)) }) { Icon(Icons.Rounded.Search, "Find lyrics for ${t.title}", tint = Lavender) }
                        LyricState.WORDS, LyricState.WORDLESS -> {}
                        else -> IconButton({ timing(listOf(t)) }) { Icon(Icons.Rounded.GraphicEq, "Get word timing for ${t.title}", tint = Lavender) }
                    }
                    Text(fmt(t.durationMs), color = Sub, fontSize = 13.sp)
                    Box {
                        IconButton({ menu = true }) { Icon(Icons.Rounded.MoreVert, "More", tint = Sub) }
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem({ Text("Play next") }, { menu = false; queue(listOf(t), true) }, leadingIcon = { Icon(Icons.Rounded.SkipNext, null) })
                            DropdownMenuItem({ Text("Add to queue") }, { menu = false; queue(listOf(t), false) }, leadingIcon = { Icon(Icons.AutoMirrored.Rounded.PlaylistAdd, null) })
                            DropdownMenuItem({ Text(if (t.lyrics == null) "Find lyrics" else "Search lyrics again") }, { menu = false; repo.findLyrics(listOf(t)) }, enabled = !t.isInterlude, leadingIcon = { Icon(Icons.Rounded.Search, null) })
                            DropdownMenuItem({ Text("Get word timing") }, { menu = false; timing(listOf(t)) }, enabled = t.lyricState != LyricState.WORDS && t.lyricState != LyricState.WORDLESS, leadingIcon = { Icon(Icons.Rounded.GraphicEq, null) })
                            DropdownMenuItem({ Text("Remove & blacklist") }, { menu = false; confirm = t }, leadingIcon = { Icon(Icons.Rounded.Block, null) })
                        }
                    }
                }
            }
        }
    }
    confirm?.let { t ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("Remove “${t.title}”?") },
            text = { Text("It disappears from Starlight and stays out on every future scan or re-categorisation. The file itself is not deleted. You can undo this under Organise → Blacklist.") },
            confirmButton = { TextButton({ repo.blacklist(t); confirm = null }) { Text("Remove & blacklist", color = Pink) } },
            dismissButton = { TextButton({ confirm = null }) { Text("Cancel") } },
        )
    }
}

// ---------- Player ----------
@Composable
private fun PlayerScreen(player: PlayerUi, t: Track, onBack: () -> Unit, onQueue: () -> Unit, onLyrics: () -> Unit) {
    val c = player.c
    val pos = position(c, false)
    val dur = c.duration.takeIf { it > 0 } ?: t.durationMs
    Box(Modifier.fillMaxSize().background(Night1)) {
        DynamicBackground(t.path)
        Column(Modifier.fillMaxSize().systemBarsPadding().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth()) {
                IconButton(onBack) { Icon(Icons.Rounded.KeyboardArrowDown, "Close", tint = Color.White) }
            }
            Spacer(Modifier.weight(1f))
            Cover(t.path, Modifier.fillMaxWidth().aspectRatio(1f), 20.dp)
            Spacer(Modifier.height(28.dp))
            Text(t.title, color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth())
            Text("${t.artist} — ${t.album}", color = Sub, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth())
            Slider(
                value = if (dur > 0) pos.toFloat() / dur else 0f, onValueChange = { c.seekTo((it * dur).toLong()) },
                colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White, inactiveTrackColor = Color.White.copy(alpha = 0.2f)),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(fmt(pos), color = Sub, fontSize = 12.sp); Text(fmt(dur), color = Sub, fontSize = 12.sp)
            }
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                IconButton({ c.seekToPrevious() }) { Icon(Icons.Rounded.SkipPrevious, "Previous", tint = Color.White, modifier = Modifier.size(36.dp)) }
                Box(Modifier.size(72.dp).clip(CircleShape).background(Color.White).tap { if (player.playing) c.pause() else c.play() }, Alignment.Center) {
                    Icon(if (player.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (player.playing) "Pause" else "Play", tint = Night1, modifier = Modifier.size(40.dp))
                }
                IconButton({ c.seekToNext() }) { Icon(Icons.Rounded.SkipNext, "Next", tint = Color.White, modifier = Modifier.size(36.dp)) }
            }
            Spacer(Modifier.height(20.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                PlayerButton(Icons.Rounded.Lyrics, "Lyrics", onLyrics)
                PlayerButton(Icons.AutoMirrored.Rounded.QueueMusic, "Queue", onQueue)
            }
            Spacer(Modifier.weight(1f))
        }
    }
}

@Composable
private fun PlayerButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    Row(Modifier.glass(50.dp).tap(onClick).padding(horizontal = 20.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = Color.White); Spacer(Modifier.width(8.dp)); Text(label, color = Color.White, fontWeight = FontWeight.SemiBold)
    }
}

internal fun fmt(ms: Long) = "%d:%02d".format(ms / 60000, ms / 1000 % 60)

// ---------- Organise ----------
@Composable
private fun Organise(repo: Repo) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var granted by remember { mutableStateOf(Environment.isExternalStorageManager()) }
    // Re-check after returning from the system settings page.
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val o = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) granted = Environment.isExternalStorageManager() }
        owner.lifecycle.addObserver(o); onDispose { owner.lifecycle.removeObserver(o) }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { it?.let(repo::export) }
    val import = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(repo::apply) }
    var showBlocked by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val busy = repo.busy != null
    val sorted = repo.lib.tracks.count { it.categorised }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp, 0.dp, 16.dp, 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        repo.busy?.let {
            Row(Modifier.fillMaxWidth().glass().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(20.dp), color = Lavender, strokeWidth = 2.dp); Spacer(Modifier.width(12.dp)); Text(it, color = Color.White)
            }
        } ?: repo.message?.let {
            Text(it, color = Color.White, modifier = Modifier.fillMaxWidth().glass().tap { repo.message = null }.padding(16.dp))
        }
        if (!granted) Step("!", "Allow file access", "Starlight needs “All files access” to find your music and move it into album folders.", "Open settings", true) {
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${ctx.packageName}")))
        }
        Step("1", "Scan your music", "${repo.lib.tracks.size} songs in library, $sorted sorted. Ringtones, recordings, podcasts and clips under 30 s are ignored.", "Scan", granted && !busy) { repo.scan() }
        Step("2", "Send to Claude", "Share starlight-library.json straight to the Claude app (or save it). The file explains to Claude what to do.", "Share", repo.lib.tracks.isNotEmpty() && !busy) {
            scope.launch {
                val uri = repo.shareFile()
                val send = Intent(Intent.ACTION_SEND).setType("application/json").putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                send.clipData = android.content.ClipData.newRawUri("starlight-library.json", uri)
                ctx.startActivity(Intent.createChooser(send, "Send library to Claude"))
            }
        }
        if (repo.lib.tracks.isNotEmpty()) TextButton({ export.launch("starlight-library.json") }, enabled = !busy) { Text("Or save the file instead", color = Lavender) }
        Step("3", "Apply Claude's plan", "In the Claude app, share starlight-plan.json to Starlight, or open it here. Your files stay where they are; synced lyrics are downloaded.", "Open plan", repo.lib.tracks.isNotEmpty() && !busy) { import.launch(arrayOf("*/*")) }
        Step("4", "Review", "Open any album in Library. Use ⋮ → Remove & blacklist to drop a song for good: future scans and plans skip it.", null, false) {}

        Column(Modifier.fillMaxWidth().glass().padding(16.dp)) {
            Row(Modifier.fillMaxWidth().tap { showBlocked = !showBlocked }, verticalAlignment = Alignment.CenterVertically) {
                Text("Blacklist (${repo.lib.blacklist.size})", color = Color.White, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                Icon(if (showBlocked) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, tint = Sub)
            }
            if (showBlocked) repo.lib.blacklist.forEach { b ->
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(b.name, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(b.reason, color = Sub, fontSize = 12.sp)
                    }
                    TextButton({ repo.unblock(b) }) { Text("Restore", color = Lavender) }
                }
            }
        }
    }
}

@Composable
private fun Step(n: String, title: String, body: String, action: String?, enabled: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().glass().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(30.dp).clip(CircleShape).background(Lavender.copy(alpha = 0.2f)), Alignment.Center) {
            Text(n, color = Lavender, fontWeight = FontWeight.Bold)
        }
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(title, color = Color.White, fontWeight = FontWeight.SemiBold)
            Text(body, color = Sub, fontSize = 13.sp)
        }
        if (action != null) Button(onClick, enabled = enabled, colors = ButtonDefaults.buttonColors(containerColor = Lavender, contentColor = Night1)) { Text(action) }
    }
}
