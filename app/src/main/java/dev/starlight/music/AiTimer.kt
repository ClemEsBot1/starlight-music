package dev.starlight.music

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.security.MessageDigest

/** Runs the speech model on the phone. The audio never leaves the device. */
class AiTimer(ctx: Context) {
    // facebook/wav2vec2-base-960h (Apache-2.0), 8-bit ONNX build. Pinned revision, checked by hash.
    private val url = "https://huggingface.co/Xenova/wav2vec2-base-960h/resolve/a19f851b3d42865797e410752b4c570c871e4825/onnx/model_int8.onnx"
    private val sha256 = "a4249bb7b7bcbe391be19980922b0523c0907e976a9e5d5aabfadb40fcea5058"
    private val model = File(ctx.filesDir, "wav2vec2-int8.onnx")
    val ready get() = model.exists()

    suspend fun download(open: (String) -> HttpURLConnection, progress: (Long) -> Unit) {
        val part = File(model.path + ".part")
        val md = MessageDigest.getInstance("SHA-256")
        val c = open(url)
        if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
        val total = c.contentLengthLong.coerceAtLeast(1)
        c.inputStream.use { inp ->
            part.outputStream().use { out ->
                val buf = ByteArray(65_536); var done = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = inp.read(buf); if (n < 0) break
                    out.write(buf, 0, n); md.update(buf, 0, n); done += n
                    progress(done * 100 / total)
                }
            }
        }
        val got = md.digest().joinToString("") { "%02x".format(it) }
        if (got != sha256) { part.delete(); throw IOException("the file was damaged, try again") }
        if (!part.renameTo(model)) throw IOException("could not save the file")
    }

    /** [lyrics] with word timing added, or null when the model could not follow the song. */
    suspend fun time(path: String, lyrics: String): String? {
        val pcm = decode(path)
        val env = OrtEnvironment.getEnvironment()
        val probs = OrtSession.SessionOptions().use { o ->
            // Leave cores free: this usually runs while the song is playing.
            o.setIntraOpNumThreads((Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4))
            env.createSession(model.path, o).use { s ->
                songLogProbs(pcm) { x ->
                    currentCoroutineContext().ensureActive()
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(x), longArrayOf(1, x.size.toLong())).use { t ->
                        s.run(mapOf("input_values" to t)).use { r ->
                            val b = (r[0] as OnnxTensor).floatBuffer
                            FloatArray(b.remaining()).also { b.get(it) }
                        }
                    }
                }
            }
        }
        return addWordTiming(lyrics, probs)
    }

    /** Any format Android can play -> 16 kHz mono. */
    private suspend fun decode(path: String): ShortArray {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            ex.setDataSource(path)
            val track = (0 until ex.trackCount).first { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/") }
            ex.selectTrack(track)
            var fmt = ex.getTrackFormat(track)
            codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(fmt, null, null, 0)
            codec.start()
            var resampler: Resampler? = null
            var mono = FloatArray(0)
            var fed = false
            val info = MediaCodec.BufferInfo()
            while (true) {
                currentCoroutineContext().ensureActive()
                if (!fed) {
                    val i = codec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val n = ex.readSampleData(codec.getInputBuffer(i)!!, 0)
                        if (n < 0) { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); fed = true }
                        else { codec.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 10_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) fmt = codec.outputFormat
                if (o < 0) continue
                if (info.size > 0) {
                    val ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    val float = fmt.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT) == AudioFormat.ENCODING_PCM_FLOAT
                    val b = codec.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder())
                    b.position(info.offset); b.limit(info.offset + info.size)
                    val n = info.size / (if (float) 4 else 2) / ch
                    if (mono.size < n) mono = FloatArray(n)
                    if (float) { val f = b.asFloatBuffer(); for (k in 0 until n) { var v = 0f; repeat(ch) { v += f.get() }; mono[k] = v / ch } }
                    else { val s = b.asShortBuffer(); for (k in 0 until n) { var v = 0f; repeat(ch) { v += s.get() }; mono[k] = v / ch / 32768f } }
                    val r = resampler ?: Resampler(fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)).also { resampler = it }
                    r.push(mono, n)
                }
                codec.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
            return checkNotNull(resampler) { "No audio in file" }.finish()
        } finally {
            runCatching { codec?.stop() }; codec?.release(); ex.release()
        }
    }
}
