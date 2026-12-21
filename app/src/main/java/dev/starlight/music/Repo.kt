package dev.starlight.music

import android.app.Application
import android.content.Context
import android.net.Uri
import android.provider.MediaStore.Audio.Media
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

class App : Application() {
    val repo by lazy { Repo(this) }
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

    private fun load() = runCatching { json.decodeFromString<Library>(file.readText()) }.getOrDefault(Library())

    @Synchronized
    private fun save(l: Library) {
        lib = l
        val tmp = File(file.path + ".tmp")
        tmp.writeText(json.encodeToString(Library.serializer(), l))
        tmp.renameTo(file)
    }

    private fun job(label: String, block: suspend () -> String) {
        if (busy != null) return
        busy = label
        scope.launch {
            val msg = runCatching { block() }.getOrElse { "Failed: ${it.message}" }
            message = msg
            busy = null
            android.os.Handler(android.os.Looper.getMainLooper()).post { android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_LONG).show() }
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
        save(lib.copy(tracks = found.values.toList()))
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

    private suspend fun applyNow(text: String): String {
        val (merged, summary) = merge(lib, parsePlan(text))
        save(merged)
        return "$summary ${findLyrics()}"
    }

    private fun needsLyrics(t: Track) = t.lyrics == null || t.lyricsVersion < 2
    val missingLyrics get() = lib.tracks.visible().count(::needsLyrics)

    /** One-time upgrade: lyrics fetched before word timing existed are fetched again. */
    fun upgradeLyrics() { if (lib.tracks.any { it.lyrics != null && it.lyricsVersion < 2 }) findMissingLyrics() }

    fun findMissingLyrics() = job("Finding lyrics…") { findLyrics() }

    /** Fetches lyrics for every visible track without them, 4 at a time, saving after each batch. */
    private suspend fun findLyrics(): String {
        val todo = lib.tracks.visible().filter(::needsLyrics)
        var found = 0
        todo.chunked(4).forEachIndexed { b, batch ->
            busy = "Finding lyrics ${minOf((b + 1) * 4, todo.size)}/${todo.size}"
            val got = kotlinx.coroutines.coroutineScope {
                batch.map { t -> async(Dispatchers.IO) { t.id to fetchLyrics(t) } }.awaitAll()
            }.filter { it.second != null }.toMap()
            if (got.isNotEmpty()) {
                found += got.size
                val cur = lib
                // Duplicates share lyrics with the copy that was looked up.
                val byDup = cur.tracks.filter { it.id in got }.associate { it.dupKey to got[it.id] }
                save(cur.copy(tracks = cur.tracks.map { t -> (got[t.id] ?: byDup[t.dupKey])?.let { t.copy(lyrics = it, lyricsVersion = 2) } ?: t }))
            }
        }
        return "Lyrics found for $found of ${todo.size}."
    }

    // ---------- Blacklist ----------
    fun blacklist(t: Track) = save(
        Library(lib.tracks.filter { it.id != t.id }, lib.blacklist + Blocked(t.id, "${t.title} · ${t.artist}")),
    )

    fun unblock(b: Blocked) = save(lib.copy(blacklist = lib.blacklist.filter { it.id != b.id }))

    // ---------- helpers ----------
    private fun open(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        setRequestProperty("User-Agent", "Starlight Music Android")
        connectTimeout = 15000; readTimeout = 20000
    }

    /** GET with one retry on network errors, 429 and 5xx. 404 means "not found": no retry. */
    private fun get(url: String): String? {
        repeat(2) { attempt ->
            val code = runCatching {
                val c = open(url)
                if (c.responseCode == 200) return c.inputStream.bufferedReader().readText()
                c.responseCode
            }.getOrDefault(-1)
            if (code in 400..499 && code != 429) return null
            if (attempt == 0) Thread.sleep(1500)
        }
        return null
    }

    // ---------- In-app update (from GitHub Releases) ----------
    data class Update(val version: String, val code: Long, val url: String)
    var update by mutableStateOf<Update?>(null)
        private set

    private val installedCode get() = ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode

    /** Release tags are v0.1.<run_number> and versionCode = run_number, so the tag's last number is comparable. */
    fun checkUpdate() = scope.launch {
        val o = get(RELEASES)?.let(::JSONObject) ?: return@launch
        val tag = o.optString("tag_name")
        val code = tag.substringAfterLast('.').toLongOrNull() ?: return@launch
        val assets = o.getJSONArray("assets")
        val apk = (0 until assets.length()).map { assets.getJSONObject(it) }.firstOrNull { it.getString("name").endsWith(".apk") } ?: return@launch
        update = if (code > installedCode) Update(tag.removePrefix("v"), code, apk.getString("browser_download_url")) else null
    }

    fun installUpdate(u: Update) = job("Downloading update…") {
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
                    if (total > 0) busy = "Downloading update… ${done * 100 / total}%"
                }
            }
        }
        val uri = androidx.core.content.FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
        ctx.startActivity(
            android.content.Intent(android.content.Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        "Installing Starlight ${u.version}…"
    }

    private fun fetchLyrics(t: Track): String? {
        fun JSONObject.str(k: String) = if (isNull(k)) null else optString(k).ifBlank { null }
        fun JSONObject.wordSynced() = str("lyricsfile")?.let(::lyricsfileToLrc)?.takeIf { it.contains('<') }
        fun JSONObject.lyr() = wordSynced() ?: str("syncedLyrics") ?: str("plainLyrics")
        fun JSONObject.dur() = kotlin.math.abs(optDouble("duration", 0.0) - t.durationMs / 1000.0)
        fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        val artist = t.albumArtist?.takeUnless { it == "Various Artists" } ?: t.artist.split(",", "&", " feat").first().trim()
        val title = cleanTitle(t.title)
        val sec = t.durationMs / 1000

        // 1. Exact match. If it has word timing, done.
        val exact = get("$LRCLIB/get?artist_name=${enc(artist)}&track_name=${enc(title)}&duration=$sec")?.let(::JSONObject)
        exact?.wordSynced()?.let { return it }
        // 2. Searches, loosest last: closest length within 15 s, preferring word timing, then line timing.
        for (q in listOf("track_name=${enc(title)}&artist_name=${enc(artist)}", "q=${enc("$artist $title")}", "track_name=${enc(title)}")) {
            val arr = get("$LRCLIB/search?$q")?.let(::JSONArray) ?: continue
            val hits = (0 until arr.length()).map { arr.getJSONObject(it) }.filter { it.lyr() != null && it.dur() <= 15 }
            hits.filter { it.dur() <= 3 }.firstNotNullOfOrNull { it.wordSynced() }?.let { return it }
            exact?.lyr()?.let { return it }
            hits.minWithOrNull(compareBy({ it.wordSynced() == null }, { it.isNull("syncedLyrics") }, { it.dur() }))?.lyr()?.let { return it }
        }
        return exact?.lyr()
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
                byId[t.id] = t.copy(
                    title = p.title ?: t.title, artist = p.artist ?: t.artist, album = p.album ?: t.album,
                    albumArtist = p.albumArtist ?: t.albumArtist, trackNumber = p.trackNumber ?: t.trackNumber,
                    disc = p.disc ?: t.disc, year = p.year ?: t.year,
                    genre = p.genre ?: t.genre, lyrics = p.lyrics ?: t.lyrics, categorised = true,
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
            return Library(byId.values.toList(), blacklist, lib.albums.filter { it.key !in keys } + plan.albums) to msg
        }

        private fun String?.clean() = this?.takeIf { it.isNotBlank() && it != "<unknown>" }
    }
}
