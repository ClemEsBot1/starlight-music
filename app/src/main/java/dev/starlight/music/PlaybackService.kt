package dev.starlight.music

import android.app.PendingIntent
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import org.json.JSONArray
import org.json.JSONObject

/**
 * Background playback + media notification (which is also what the status-bar "island" / Now Bar shows).
 * The queue and position are saved, so closing the app resumes where you left off.
 */
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private val prefs by lazy { getSharedPreferences("playback", MODE_PRIVATE) }
    private val main = Handler(Looper.getMainLooper())
    private val autosave = object : Runnable {
        override fun run() { save(); main.postDelayed(this, 5000) }
    }

    override fun onCreate() {
        super.onCreate()
        val player = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setDeviceVolumeControlEnabled(true) // lets the player screen show and change the phone's media volume
            .build()
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) = save()
            override fun onMediaItemTransition(item: MediaItem?, reason: Int) { save(); addArtwork(player) }
        })
        // Tapping the notification / island opens Starlight.
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        session = MediaSession.Builder(this, player).setSessionActivity(open).setCallback(object : MediaSession.Callback {
            // Controllers send items without their URI; restore it from requestMetadata.
            override fun onAddMediaItems(
                s: MediaSession, c: MediaSession.ControllerInfo, items: MutableList<MediaItem>,
            ): ListenableFuture<MutableList<MediaItem>> = Futures.immediateFuture(
                items.map { it.buildUpon().setUri(it.requestMetadata.mediaUri).build() }.toMutableList(),
            )
        }).build()
        restore(player)
        main.postDelayed(autosave, 5000)
    }

    override fun onGetSession(info: MediaSession.ControllerInfo) = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        save()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        save()
        main.removeCallbacksAndMessages(null)
        session?.run { player.release(); release() }
        session = null
        super.onDestroy()
    }

    private fun save() {
        val p = session?.player ?: return
        if (p.mediaItemCount == 0) return
        val queue = JSONArray()
        for (i in 0 until p.mediaItemCount) {
            val m = p.getMediaItemAt(i)
            queue.put(
                JSONObject().put("id", m.mediaId)
                    .put("uri", (m.localConfiguration?.uri ?: m.requestMetadata.mediaUri).toString())
                    .put("title", m.mediaMetadata.title?.toString()).put("artist", m.mediaMetadata.artist?.toString())
                    .put("album", m.mediaMetadata.albumTitle?.toString())
                    .put(QUEUED, m.isQueued),
            )
        }
        prefs.edit().putString("queue", queue.toString()).putInt("index", p.currentMediaItemIndex)
            .putLong("position", p.currentPosition).apply()
    }

    private fun restore(p: ExoPlayer) = runCatching {
        val queue = JSONArray(prefs.getString("queue", null) ?: return@runCatching)
        val items = (0 until queue.length()).map { queue.getJSONObject(it) }.map { o ->
            val uri = Uri.parse(o.getString("uri"))
            MediaItem.Builder().setMediaId(o.getString("id")).setUri(uri)
                .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(uri).build())
                .setMediaMetadata(
                    MediaMetadata.Builder().setTitle(o.optString("title")).setArtist(o.optString("artist"))
                        .setAlbumTitle(o.optString("album"))
                        .setExtras(if (o.optBoolean(QUEUED)) queuedExtras() else null).build(),
                ).build()
        }
        if (items.isEmpty()) return@runCatching
        p.setMediaItems(items, prefs.getInt("index", 0).coerceIn(0, items.lastIndex), prefs.getLong("position", 0))
        p.prepare() // ready, paused: press play to continue
    }

    /** Adds the embedded cover to the current item so the notification and island show it. */
    private fun addArtwork(p: ExoPlayer) {
        val i = p.currentMediaItemIndex
        val item = p.currentMediaItem ?: return
        if (item.mediaMetadata.artworkData != null) return
        val path = item.localConfiguration?.uri?.path ?: return
        Thread {
            val art = runCatching {
                MediaMetadataRetriever().run { try { setDataSource(path); embeddedPicture } finally { release() } }
            }.getOrNull() ?: return@Thread
            main.post {
                if (i < p.mediaItemCount && p.getMediaItemAt(i).mediaId == item.mediaId) {
                    p.replaceMediaItem(i, item.buildUpon().setMediaMetadata(
                        item.mediaMetadata.buildUpon().setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER).build(),
                    ).build())
                }
            }
        }.start()
    }
}
