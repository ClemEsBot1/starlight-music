package dev.starlight.music

import android.app.Application
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore.Audio.Media
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
            message = runCatching { block() }.getOrElse { "Failed: ${it.message}" }
            busy = null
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
    fun apply(uri: Uri) = job("Reading plan…") {
        val text = ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() }
        // Claude may wrap the JSON in a ```json fence; take the outermost object.
        val plan = json.decodeFromString(Plan.serializer(), text.substring(text.indexOf('{'), text.lastIndexOf('}') + 1))
        val root = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
        val byId = lib.tracks.associateBy { it.id }.toMutableMap()
        val blacklist = lib.blacklist.toMutableList()
        var moved = 0; var lyrics = 0; var ignored = 0; var unknown = 0; var failed = 0
        val scanPaths = mutableListOf<String>()

        plan.tracks.forEachIndexed { i, p ->
            busy = "Organising ${i + 1}/${plan.tracks.size}"
            val t = byId[p.id] ?: run { unknown++; return@forEachIndexed }
            if (p.notMusic) {
                byId.remove(t.id)
                blacklist += Blocked(t.id, File(t.path).name, "Not music (Claude)")
                ignored++
                return@forEachIndexed
            }
            runCatching {
                var u = t.copy(
                    title = p.title ?: t.title, artist = p.artist ?: t.artist, album = p.album ?: t.album,
                    albumArtist = p.albumArtist ?: t.albumArtist, trackNumber = p.trackNumber ?: t.trackNumber,
                    disc = p.disc ?: t.disc, year = p.year ?: t.year, genre = p.genre ?: t.genre, categorised = true,
                )
                val src = File(t.path)
                val num = if (u.trackNumber > 0) "%02d - ".format(u.trackNumber) else ""
                val dst = File(root, "${safe(u.albumArtist ?: u.artist)}/${safe(u.album)}/$num${safe(u.title)}.${src.extension}")
                val newFile = move(src, dst)
                if (newFile.path != src.path) { moved++; scanPaths += src.path; scanPaths += newFile.path }
                u = u.copy(path = newFile.path)

                val lrc = p.lyrics ?: u.lyrics ?: fetchLyrics(u)
                if (lrc != null) {
                    lyrics++
                    u = u.copy(lyrics = lrc)
                    File(newFile.parent, newFile.nameWithoutExtension + ".lrc").writeText(lrc)
                }
                byId[t.id] = u
            }.onFailure { failed++ }
            if (i % 10 == 9) save(Library(byId.values.toList(), blacklist))
        }
        save(Library(byId.values.toList(), blacklist))
        if (scanPaths.isNotEmpty()) MediaScannerConnection.scanFile(ctx, scanPaths.toTypedArray(), null, null)
        buildString {
            append("Sorted ${plan.tracks.size - unknown - ignored - failed} songs, moved $moved, lyrics for $lyrics.")
            if (ignored > 0) append(" Ignored $ignored non-music.")
            if (unknown > 0) append(" $unknown ids not found.")
            if (failed > 0) append(" $failed failed.")
        }
    }

    // ---------- Blacklist ----------
    fun blacklist(t: Track) = save(
        Library(lib.tracks.filter { it.id != t.id }, lib.blacklist + Blocked(t.id, "${t.title} · ${t.artist}")),
    )

    fun unblock(b: Blocked) = save(lib.copy(blacklist = lib.blacklist.filter { it.id != b.id }))

    // ---------- helpers ----------
    private fun move(src: File, dst: File): File {
        if (src.canonicalPath == dst.canonicalPath) return src
        dst.parentFile!!.mkdirs()
        var target = dst
        var n = 2
        while (target.exists()) target = File(dst.parent, "${dst.nameWithoutExtension} (${n++}).${dst.extension}")
        if (!src.renameTo(target)) { // different volume (SD card): copy then delete
            src.copyTo(target)
            src.delete()
        }
        return target
    }

    private fun open(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        setRequestProperty("User-Agent", "Starlight Music Android")
        connectTimeout = 8000; readTimeout = 15000
    }

    private fun get(url: String): String? = runCatching {
        val c = open(url)
        if (c.responseCode != 200) null else c.inputStream.bufferedReader().readText()
    }.getOrNull()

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
        fun JSONObject.lyr() = listOf("syncedLyrics", "plainLyrics")
            .firstNotNullOfOrNull { k -> if (isNull(k)) null else optString(k).ifBlank { null } }
        fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

        val artist = t.albumArtist ?: t.artist
        get("$LRCLIB/get?artist_name=${enc(t.artist)}&track_name=${enc(t.title)}&album_name=${enc(t.album)}&duration=${t.durationMs / 1000}")
            ?.let { JSONObject(it).lyr() }?.let { return it }
        val hits = get("$LRCLIB/search?artist_name=${enc(artist)}&track_name=${enc(t.title)}")?.let { JSONArray(it) } ?: return null
        // Prefer a hit within 3 s of our duration, synced over plain.
        val objs = (0 until hits.length()).map { hits.getJSONObject(it) }
            .filter { kotlin.math.abs(it.optDouble("duration", 0.0) - t.durationMs / 1000.0) < 3 || t.durationMs == 0L }
        return (objs.firstOrNull { !it.isNull("syncedLyrics") } ?: objs.firstOrNull())?.lyr()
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

        fun safe(s: String) = s.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1F]"), "_").trim().trimEnd('.').take(80).ifBlank { "_" }

        private fun String?.clean() = this?.takeIf { it.isNotBlank() && it != "<unknown>" }
    }
}
