package dev.starlight.music

import android.app.Application
import android.content.Context
import android.net.Uri
import android.provider.MediaStore.Audio.Media
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

class App : Application() {
    val repo by lazy { Repo(this) }
    internal val ui by lazy { UiState(repo.lib.tracks.isEmpty()) }
}

class Repo(private val ctx: Context) {
    private val file = File(ctx.filesDir, "library.json")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    var lib by mutableStateOf(load())
        private set
    /** Non-null while a long job runs; shown as progress text. */
    var busy by mutableStateOf<String?>(null)
        private set
    /** Result of the last job. */
    var message by mutableStateOf<String?>(null)

    private fun load() = runCatching { json.decodeFromString<Library>(file.readText()).dropOldTiming() }.getOrDefault(Library())

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private var serviceAsked = false // main thread only; at most one start request a second
    private var writePending = false
    private val fileLock = Any()

    /** Updates the app at once; the file follows within a second, so a long queue doesn't rewrite it for every song. */
    @Synchronized
    private fun save(l: Library) {
        lib = l
        writeSoon()
    }

    @Synchronized
    private fun writeSoon() {
        if (writePending) return
        writePending = true
        scope.launch { delay(1000); write() }
    }

    private fun write() = synchronized(fileLock) {
        synchronized(this) { writePending = false }
        val waiting = unrestored + work.items.filter { it.active && !it.auto }.map { Pending(it.id, it.kind) }
        val tmp = File(file.path + ".tmp")
        tmp.writeText(json.encodeToString(Library.serializer(), lib.copy(pending = waiting, paused = work.paused)))
        tmp.renameTo(file)
    }

    /** Read-modify-write under one lock: several jobs may finish songs at the same time. */
    @Synchronized
    private fun update(change: (Library) -> Library) = save(change(lib))

    private fun job(label: String, block: suspend () -> String) {
        if (busy != null) return
        busy = label
        scope.launch {
            val msg = runCatching { block() }.getOrElse { "Failed: ${it.message}" }
            message = msg
            busy = null
            toast(msg)
        }
    }

    // ---------- Scan ----------
    fun scan() = job("Scanning…") {
        val blocked = lib.blacklist.map { it.id }.toSet()
        val known = lib.tracks.associateBy { it.id }
        val found = LinkedHashMap<String, Track>()
        val proj = arrayOf(Media.DATA, Media.TITLE, Media.ARTIST, Media.ALBUM, Media.DURATION, Media.TRACK)
        // IS_MUSIC excludes ringtones, alarms, notifications, podcasts and recordings flagged by Android.
        ctx.contentResolver.query(
            Media.EXTERNAL_CONTENT_URI, proj,
            "${Media.IS_MUSIC} != 0 AND ${Media.DURATION} >= ?", arrayOf("30000"), null,
        )?.use { c ->
            var n = 0
            while (c.moveToNext()) {
                val path = c.getString(0) ?: continue
                if (NON_MUSIC_DIRS.any { path.contains(it, ignoreCase = true) }) continue
                val f = File(path)
                if (!f.isFile) continue
                val id = fingerprint(f)
                if (id in blocked || id in found) continue
                busy = "Scanning… ${++n}"
                found[id] = known[id]?.copy(path = path) ?: Track(
                    id = id, path = path,
                    title = c.getString(1)?.takeIf { it.isNotBlank() } ?: f.nameWithoutExtension,
                    artist = c.getString(2).clean() ?: "Unknown Artist",
                    album = c.getString(3).clean() ?: "Unknown Album",
                    durationMs = c.getLong(4),
                    trackNumber = c.getInt(5) % 1000,
                )
            }
        }
        update { cur ->
            // Keep whatever other jobs changed while we were scanning.
            val now = cur.tracks.associateBy { it.id }
            cur.copy(tracks = found.values.map { now[it.id]?.copy(path = it.path) ?: it })
        }
        "Found ${found.size} songs."
    }

    // ---------- Export for Claude ----------
    private fun exportJson(): Pair<ByteArray, Int> {
        val out = ExportFile(tracks = lib.tracks.map {
            val f = File(it.path)
            ExportTrack(
                id = it.id, fileName = f.name, folder = f.parentFile?.name ?: "",
                title = it.title, artist = it.artist.takeUnless { a -> a == "Unknown Artist" },
                album = it.album.takeUnless { a -> a == "Unknown Album" },
                trackNumber = it.trackNumber.takeIf { n -> n > 0 },
                durationSec = it.durationMs / 1000, alreadySorted = it.categorised,
            )
        })
        return json.encodeToString(ExportFile.serializer(), out).toByteArray() to out.tracks.size
    }

    /** Writes the export into app cache and returns a shareable content:// URI (no file picker involved). */
    suspend fun shareFile(): Uri = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val f = File(ctx.cacheDir, "share/starlight-library.json")
        f.parentFile!!.mkdirs()
        f.writeBytes(exportJson().first)
        androidx.core.content.FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
    }

    fun export(uri: Uri) = job("Writing file…") {
        val (bytes, count) = exportJson()
        // Some providers reject "wt" (truncate); a freshly created document is empty anyway, so "w" is safe.
        val stream = runCatching { ctx.contentResolver.openOutputStream(uri, "wt") }.getOrNull()
            ?: ctx.contentResolver.openOutputStream(uri, "w")
            ?: error("Could not open the file for writing")
        stream.use { it.write(bytes); it.flush() }
        val written = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes().size } ?: -1
        check(written == bytes.size) { "File came out ${written.coerceAtLeast(0)} bytes, expected ${bytes.size}. Try saving to Downloads." }
        "Saved $count songs (${bytes.size / 1024 + 1} KB). Send this file to Claude."
    }

    // ---------- Apply Claude's plan ----------
    // Files are never moved or written: the plan only changes Starlight's own library data.
    fun apply(uri: Uri) = job("Reading plan…") {
        applyNow(ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() })
    }

    fun applyText(text: String) = job("Reading plan…") { applyNow(text) }

    private fun applyNow(text: String): String {
        val (merged, summary) = merge(lib, parsePlan(text))
        save(merged)
        upgradeLyrics(alsoMissing = true)
        return summary
    }

    // ---------- Lyrics and word timing ----------
    private val ai = AiTimer(ctx)
    private val aiLock = Mutex()
    val aiDownloadMb get() = ai.downloadMb
    var aiReady by mutableStateOf(ai.ready)
        private set

    /** Every lyric search and timing job goes through here: 4 searches at a time, one song listened to at a time. */
    val work = WorkQueue(scope, mapOf(Kind.LYRICS to 4, Kind.TIMING to 1), ::workChanged) { if (it.kind == Kind.LYRICS) search(it) else time(it) }

    private fun workChanged() {
        writeSoon()
        // Posted: this is called while the queue is being changed.
        main.post { if (!serviceAsked) { serviceAsked = true; main.postDelayed({ serviceAsked = false }, 1000); WorkService.startIfNeeded(ctx, this) } }
    }

    /** Waiting jobs from the last run, until [restoreWork] puts them back in the queue. */
    private var unrestored = lib.pending

    /** Carries on where the app left off when it was closed or updated. */
    fun restoreWork() {
        val old = unrestored.ifEmpty { return }
        if (lib.paused) work.pause()
        resultsSeen = false
        for (k in Kind.entries) work.add(old.filter { it.kind == k }.map { it.id }, k)
        unrestored = emptyList()
    }

    /** False from the moment work is queued until its results have been looked at; keeps the banner up. */
    var resultsSeen by mutableStateOf(true)
        private set
    fun markResultsSeen() { resultsSeen = true }

    /** One line about the queue for the banner, or null when there is nothing new to tell. */
    val workSummary: String? get() {
        val mine = work.items.filterNot { it.auto }
        val searches = mine.count { it.active && it.kind == Kind.LYRICS }
        val timings = mine.count { it.active && it.kind == Kind.TIMING }
        if (searches + timings > 0) return listOfNotNull(
            "Paused".takeIf { work.paused },
            "Finding lyrics: $searches left".takeIf { searches > 0 }, "Word timing: $timings left".takeIf { timings > 0 },
        ).joinToString("  ·  ")
        if (resultsSeen || mine.isEmpty()) return null
        return "Done: ${mine.count { it.state == WorkState.GOOD }} of ${mine.size} songs updated"
    }

    fun findLyrics(songs: List<Track>) { resultsSeen = false; work.add(songs.map { it.id }, Kind.LYRICS) }

    /** Once per [TIMING_VERSION]: people who already use AI timing get all their songs (re)done without asking again. */
    fun timeAllOnce() {
        if (!ai.chosen || lib.timingQueued >= TIMING_VERSION) return
        update { it.copy(timingQueued = TIMING_VERSION) }
        val todo = lib.tracks.visible().filter { it.timingVersion < TIMING_VERSION && it.lyricState in LyricState.TEXT..LyricState.SOME_WORDS }
        if (todo.isNotEmpty()) getTiming(todo)
    }

    /** Queues word timing. Songs without lyrics get a search first; the timing job waits for it. */
    fun getTiming(songs: List<Track>) {
        val sung = songs.filter { it.lyricState != LyricState.WORDLESS }
        if (sung.isEmpty()) return
        resultsSeen = false
        work.add(sung.filter { it.lyrics == null }.map { it.id }, Kind.LYRICS)
        work.add(sung.map { it.id }, Kind.TIMING)
    }

    fun retryFailed() {
        val failed = work.items.filter { it.state == WorkState.FAILED }
        resultsSeen = false
        for (k in Kind.entries) work.add(failed.filter { it.kind == k }.map { it.id }, k)
    }

    /** One-time upgrade: lyrics from an older lookup are fetched again. */
    fun upgradeLyrics(alsoMissing: Boolean = false) {
        val old = lib.tracks.visible().filter {
            if (it.lyricState == LyricState.WORDLESS) false
            else if (it.lyrics == null) alsoMissing else it.lyricsVersion < LYRICS_VERSION
        }
        if (old.isNotEmpty()) findLyrics(old)
    }

    /** Called when a song starts playing: if it needs the model, it goes to the front of the queue. */
    fun aiOnPlay(t: Track?) {
        work.dropAuto()
        if (t == null || !ai.chosen || t.timingVersion >= TIMING_VERSION || t.lyrics == null || t.lyricState == LyricState.WORDS || t.lyricState == LyricState.WORDLESS) return
        work.add(listOf(t.id), Kind.TIMING, front = true, auto = true)
    }

    private suspend fun search(w: Work): Pair<WorkState, String> {
        val t = lib.tracks.firstOrNull { it.id == w.id } ?: return WorkState.NOTHING to "Song is no longer in the library"
        val new = try { fetchLyrics(t) } catch (e: java.io.IOException) { return WorkState.FAILED to "Network problem: ${e.message}" }
        currentCoroutineContext().ensureActive() // cancelled or paused meanwhile: change nothing
        // Never trade word timing (possibly the model's) for lyrics without it.
        val keep = new != null && t.lyricsVersion == LYRICS_VERSION && t.lyricState >= LyricState.SOME_WORDS && lyricState(new) < LyricState.SOME_WORDS
        update { cur ->
            cur.copy(tracks = cur.tracks.map {
                when {
                    it.dupKey != t.dupKey -> it // duplicates share lyrics with the copy that was looked up
                    keep || new == it.lyrics && new != null -> it.copy(lyricsVersion = LYRICS_VERSION)
                    new != null -> it.copy(lyrics = new, lyricsVersion = LYRICS_VERSION, timingVersion = 0, aiTimed = false)
                    // Version 2 could store a different artist's song with the same title. Drop what no longer matches.
                    it.lyricsVersion == 2 -> it.copy(lyrics = null, lyricsVersion = LYRICS_VERSION)
                    else -> it.copy(lyricsVersion = LYRICS_VERSION)
                }
            })
        }
        return when {
            new == null -> WorkState.NOTHING to "Song has no lyrics (none on LRCLIB)"
            keep -> WorkState.NOTHING to "Nothing better than what you have"
            else -> WorkState.GOOD to "Found: " + when (lyricState(new)) {
                LyricState.WORDS -> "word timing"
                LyricState.SOME_WORDS -> "word timing on some lines"
                LyricState.LINES -> "line timing"
                else -> "text without timing"
            }
        }
    }

    private suspend fun time(w: Work): Pair<WorkState, String> = aiLock.withLock {
        val t = lib.tracks.firstOrNull { it.id == w.id } ?: return WorkState.NOTHING to "Song is no longer in the library"
        val before = t.lyrics ?: return WorkState.NOTHING to "No lyrics to time"
        if (t.lyricState == LyricState.WORDS) return WorkState.GOOD to "Already has word timing"
        if (!ai.ready) try {
            ai.download(::open) { work.note(w.id, w.kind, "Downloading models… $it%") }
        } catch (e: java.io.IOException) {
            val why = "Model download failed: ${e.message}"
            work.failWaiting(Kind.TIMING, why)
            return WorkState.FAILED to why
        }
        aiReady = true
        var problem: String? = null
        val better = try {
            ai.time(t.path, before) { work.note(w.id, w.kind, it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) { // unreadable file, out of memory...: this song fails, the queue goes on
            android.util.Log.w("Starlight", "AI timing failed for ${t.title}", e)
            problem = "Could not read the song: ${e.message ?: e.javaClass.simpleName}"; null
        }
        update { cur ->
            cur.copy(tracks = cur.tracks.map {
                if (it.dupKey != t.dupKey || it.lyrics != before) it
                else it.copy(lyrics = better ?: before, timingVersion = TIMING_VERSION, aiTimed = it.aiTimed || better != null)
            })
        }
        if (better == null) return if (problem != null) WorkState.FAILED to problem else WorkState.NOTHING to "The model could not follow the vocals"
        val sung = parseLrc(better).orEmpty().filter { it.text.contains(' ') }
        WorkState.GOOD to "Word timing on ${sung.count { it.words != null }} of ${sung.size} lines"
    }

    // ---------- Blacklist ----------
    // ---------- Likes ----------
    /** For quick "is it liked?" checks in lists. */
    val liked by derivedStateOf { lib.liked.toSet() }
    fun like(songs: List<Track>, on: Boolean) = update { it.like(songs, on) }

    /** Removes [songs], along with any hidden duplicate files of them (which would otherwise take their place). */
    fun blacklist(songs: List<Track>) = update { cur ->
        val keys = songs.map { it.dupKey }.toSet()
        val (gone, kept) = cur.tracks.partition { it.dupKey in keys }
        cur.copy(tracks = kept, blacklist = cur.blacklist + gone.map { Blocked(it.id, "${it.title} · ${it.artist}") })
    }

    fun unblock(b: Blocked) = save(lib.copy(blacklist = lib.blacklist.filter { it.id != b.id }))

    // ---------- helpers ----------
    private fun open(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        setRequestProperty("User-Agent", "Starlight Music Android")
        connectTimeout = 15000; readTimeout = 20000
    }

    /** GET with one retry. Null means "not found"; network errors, 429 and 5xx throw, so callers can tell them apart. */
    private fun get(url: String): String? {
        var last = "no connection"
        repeat(2) { attempt ->
            val code = runCatching {
                val c = open(url)
                if (c.responseCode == 200) return c.inputStream.bufferedReader().readText()
                c.responseCode
            }.getOrDefault(-1)
            if (code in 400..499 && code != 429) return null
            if (code > 0) last = "HTTP $code"
            if (attempt == 0) Thread.sleep(1500)
        }
        throw java.io.IOException(last)
    }

    // ---------- In-app update (from GitHub Releases) ----------
    data class Update(val version: String, val code: Long, val url: String, val notes: String = "")
    var update by mutableStateOf<Update?>(null)
        private set

    val installedVersion: String by lazy { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "" }
    private val installedCode get() = ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode

    /** Release tags are v1.<run_number> (v0.1.<run_number> before 1.15) and versionCode = run_number, so the tag's last number is comparable. */
    fun checkUpdate() = scope.launch {
        val o = runCatching { get(RELEASES) }.getOrNull()?.let(::JSONObject) ?: return@launch
        val tag = o.optString("tag_name")
        val code = tag.substringAfterLast('.').toLongOrNull() ?: return@launch
        val assets = o.getJSONArray("assets")
        val apk = (0 until assets.length()).map { assets.getJSONObject(it) }.firstOrNull { it.getString("name").endsWith(".apk") } ?: return@launch
        update = if (code > installedCode) Update(tag.removePrefix("v"), code, apk.getString("browser_download_url"), o.optString("body")) else null
    }

    /** Update progress. Separate from [busy]: an update never has to wait for anything else. */
    var updating by mutableStateOf<String?>(null)
        private set

    fun installUpdate(u: Update) {
        if (updating != null) return
        updating = "Downloading update…"
        scope.launch {
            try { download(u) } catch (e: Exception) { message = "Update failed: ${e.message}"; toast("Update failed: ${e.message}") }
            updating = null
        }
    }

    private fun toast(text: String) = main.post { android.widget.Toast.makeText(ctx, text, android.widget.Toast.LENGTH_LONG).show() }

    private fun download(u: Update) {
        val f = File(ctx.cacheDir, "share/update.apk").apply { parentFile!!.mkdirs() }
        val c = open(u.url)
        check(c.responseCode == 200) { "Download failed (HTTP ${c.responseCode})" }
        val total = c.contentLengthLong
        c.inputStream.use { inp ->
            f.outputStream().use { out ->
                val buf = ByteArray(65536); var done = 0L
                while (true) {
                    val n = inp.read(buf); if (n < 0) break
                    out.write(buf, 0, n); done += n
                    if (total > 0) updating = "Downloading update… ${done * 100 / total}%"
                }
            }
        }
        write() // Android closes the app to update it: save everything, waiting jobs included, first
        val uri = androidx.core.content.FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
        ctx.startActivity(
            android.content.Intent(android.content.Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    /**
     * Best lyrics LRCLIB has for [t], with line times if possible. Null when it has none; throws on network trouble.
     * LRCLIB also has word times, but too many are machine-made and wrong: words are timed on the phone instead.
     */
    private fun fetchLyrics(t: Track): String? {
        class Hit(o: JSONObject) {
            fun JSONObject.str(k: String) = if (isNull(k)) null else optString(k).ifBlank { null }
            val synced = o.str("syncedLyrics")?.let(::stripWords)
            val lyrics = synced ?: o.str("plainLyrics")
            val instrumental = o.optBoolean("instrumental")
            val by = o.optString("artistName")
            val off = kotlin.math.abs(o.optDouble("duration", 0.0) - t.durationMs / 1000.0)
        }
        fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        val artist = t.albumArtist?.takeUnless { it == "Various Artists" } ?: t.artist.split(",", "&", " feat").first().trim()
        val title = cleanTitle(t.title)

        val exact = get("$LRCLIB/get?artist_name=${enc(artist)}&track_name=${enc(title)}&duration=${t.durationMs / 1000}")?.let { Hit(JSONObject(it)) }
        exact?.synced?.let { return it }
        if (exact != null && exact.instrumental && exact.lyrics == null) return null
        // Searches, loosest last. Line times beat plain text, then the closest length wins.
        val hits = listOfNotNull(exact?.takeIf { it.lyrics != null }).toMutableList()
        for (q in listOf("track_name=${enc(title)}&artist_name=${enc(artist)}", "q=${enc("$artist $title")}", "track_name=${enc(title)}")) {
            val arr = JSONArray(get("$LRCLIB/search?$q") ?: continue)
            hits += (0 until arr.length()).map { Hit(arr.getJSONObject(it)) }.filter { it.lyrics != null && it.off <= 15 && sameArtist(t, artist, it.by) }
            if (hits.any { it.synced != null }) break
        }
        return hits.minWithOrNull(compareBy({ it.synced == null }, { it.off }))?.lyrics
    }

    companion object {
        const val LRCLIB = "https://lrclib.net/api"
        const val RELEASES = "https://api.github.com/repos/ClemEsBot1/starlight-music/releases/latest"
        val NON_MUSIC_DIRS = listOf(
            "/Recordings/", "/Call", "/Voice Recorder/", "/WhatsApp", "/Telegram/", "/Notifications/",
            "/Ringtones/", "/Alarms/", "/Podcasts/", "/Audiobooks/", "/Android/data/", "/Android/media/",
        )

        fun fingerprint(f: File): String {
            val md = MessageDigest.getInstance("SHA-1")
            md.update(f.length().toString().toByteArray())
            f.inputStream().use { s -> val b = ByteArray(65536); val n = s.read(b); if (n > 0) md.update(b, 0, n) }
            return md.digest().take(10).joinToString("") { "%02x".format(it) }
        }

        /**
         * Whether lyrics credited to [by] can belong to [t]. Titles repeat across artists, so some name must match:
         * the main artist, or a word from the track's artists, album or title credits ("DONDA", "feat. Ant Clemons").
         */
        fun sameArtist(t: Track, main: String, by: String): Boolean {
            if (by.contains(main, ignoreCase = true)) return true
            fun words(s: String) = Regex("[\\p{L}\\p{N}]{3,}").findAll(s.lowercase()).map { it.value }.toSet() - setOf("the", "and", "feat", "with")
            val credits = Regex("""[(\[](?:feat|ft|with)\.?\s([^)\]]*)""", RegexOption.IGNORE_CASE).find(t.title)?.groupValues?.get(1).orEmpty()
            return words(by).any { it in words("${t.artist} ${t.album} $credits") }
        }

        /** "Gone (feat. X)" -> "Gone"; also drops "(Album Version (Edited))" style suffixes. */
        fun cleanTitle(t: String) = t
            .replace(Regex("""\s*[(\[](feat|ft|with|prod)\.?\s[^)\]]*[)\]]""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*(-\s*album version.*|\(album version.*)$""", RegexOption.IGNORE_CASE), "")
            .trim()

        /** Claude may wrap the JSON in a ```json fence or add prose; take the outermost object. */
        fun parsePlan(text: String): Plan {
            val a = text.indexOf('{'); val b = text.lastIndexOf('}')
            require(a >= 0 && b > a) { "That file is not a Starlight plan." }
            return json.decodeFromString(Plan.serializer(), text.substring(a, b + 1))
        }

        /** Pure: applies plan metadata to the library. Returns the new library and a summary line. */
        fun merge(lib: Library, plan: Plan): Pair<Library, String> {
            val byId = lib.tracks.associateBy { it.id }.toMutableMap()
            val blacklist = lib.blacklist.toMutableList()
            var sorted = 0; var ignored = 0; var unknown = 0
            for (p in plan.tracks) {
                val t = byId[p.id] ?: run { unknown++; null } ?: continue
                if (p.notMusic) {
                    byId.remove(t.id); blacklist += Blocked(t.id, File(t.path).name, "Not music (Claude)"); ignored++
                    continue
                }
                // A corrected name deserves a new lyric search.
                val renamed = p.title != null && p.title != t.title || p.artist != null && p.artist != t.artist
                byId[t.id] = t.copy(
                    title = p.title ?: t.title, artist = p.artist ?: t.artist, album = p.album ?: t.album,
                    albumArtist = p.albumArtist ?: t.albumArtist, trackNumber = p.trackNumber ?: t.trackNumber,
                    disc = p.disc ?: t.disc, year = p.year ?: t.year,
                    genre = p.genre ?: t.genre, lyrics = p.lyrics ?: t.lyrics,
                    timingVersion = if (p.lyrics?.contains('<') == true) TIMING_VERSION else if (p.lyrics != null) 0 else t.timingVersion,
                    lyricsVersion = if (p.lyrics != null) LYRICS_VERSION else if (t.lyrics == null && renamed) 0 else t.lyricsVersion, categorised = true,
                )
                sorted++
            }
            check(sorted + ignored > 0) { "None of the plan's ${plan.tracks.size} songs match your library. Scan again and send Claude a fresh file." }
            val msg = buildString {
                append("Sorted $sorted songs.")
                if (ignored > 0) append(" Ignored $ignored non-music.")
                if (unknown > 0) append(" $unknown not in library.")
            }
            val keys = plan.albums.map { it.key }.toSet()
            return lib.copy(tracks = byId.values.toList(), blacklist = blacklist, albums = lib.albums.filter { it.key !in keys } + plan.albums) to msg
        }

        private fun String?.clean() = this?.takeIf { it.isNotBlank() && it != "<unknown>" }
    }
}
