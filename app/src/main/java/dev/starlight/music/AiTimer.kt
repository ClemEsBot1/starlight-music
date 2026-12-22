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

/** Runs both models on the phone: one isolates the voice, the other finds the words in it. The audio never leaves the device. */
class AiTimer(ctx: Context) {
    // Pinned revisions, checked by hash.
    private class Model(val file: File, val url: String, val sha256: String, val mb: Int)

    /** Vocals half of Deezer's Spleeter (MIT), 8-bit ONNX build from the sherpa-onnx project. */
    private val voice = Model(
        File(ctx.filesDir, "spleeter-vocals-int8.onnx"),
        "https://huggingface.co/csukuangfj/sherpa-onnx-spleeter-2stems-int8/resolve/f315b4e699f7eab644977c7e69988733d877f6ee/vocals.int8.onnx",
        "6e9721864c0c1a6d86eaae92de71637b2daeb3df769c9c536053b46be8dd10aa", 26,
    )
    /** facebook/wav2vec2-base-960h (Apache-2.0), 8-bit ONNX build. */
    private val speech = Model(
        File(ctx.filesDir, "wav2vec2-int8.onnx"),
        "https://huggingface.co/Xenova/wav2vec2-base-960h/resolve/a19f851b3d42865797e410752b4c570c871e4825/onnx/model_int8.onnx",
        "a4249bb7b7bcbe391be19980922b0523c0907e976a9e5d5aabfadb40fcea5058", 95,
    )
    private val missing get() = listOf(voice, speech).filter { !it.file.exists() }
    val ready get() = missing.isEmpty()
    /** The user agreed to AI timing before (its first model is here). */
    val chosen get() = speech.file.exists()
    val downloadMb get() = missing.sumOf { it.mb }

    suspend fun download(open: (String) -> HttpURLConnection, progress: (Long) -> Unit) {
        val total = downloadMb; var before = 0
        for (m in missing) { fetch(m, open) { progress((before + it * m.mb) / total) }; before += m.mb * 100 }
    }

    private suspend fun fetch(m: Model, open: (String) -> HttpURLConnection, progress: (Long) -> Unit) {
        val part = File(m.file.path + ".part")
        val md = MessageDigest.getInstance("SHA-256")
        val c = open(m.url)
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
        if (got != m.sha256) { part.delete(); throw IOException("the file was damaged, try again") }
        if (!part.renameTo(m.file)) throw IOException("could not save the file")
    }

    /** [lyrics] with syllable timing added, or null when the model could not follow the song. */
    suspend fun time(path: String, lyrics: String, step: (String) -> Unit): String? {
        step("Isolating the voice…")
        val singing = Resampler(44_100)
        run(voice) { infer ->
            val isolator = VoiceIsolator({ infer("x", it, longArrayOf(2, 1, VoiceIsolator.FRAMES.toLong(), VoiceIsolator.BINS.toLong())) }, singing::push)
            decode(path, isolator)
            isolator.finish()
        }
        step("Listening…")
        val probs = run(speech) { infer -> songLogProbs(singing.finish()) { infer("input_values", it, longArrayOf(1, it.size.toLong())) } }
        return addWordTiming(lyrics, probs)
    }

    /** Opens [m] for the length of [use]; the models are big, so only one is in memory at a time. */
    private suspend fun <T> run(m: Model, use: suspend (suspend (String, FloatArray, LongArray) -> FloatArray) -> T): T {
        val env = OrtEnvironment.getEnvironment()
        return OrtSession.SessionOptions().use { o ->
            // Leave cores free: this usually runs while the song is playing.
            o.setIntraOpNumThreads((Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4))
            env.createSession(m.file.path, o).use { s ->
                use { name, x, shape ->
                    currentCoroutineContext().ensureActive()
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(x), shape).use { t ->
                        s.run(mapOf(name to t)).use { r ->
                            val b = (r[0] as OnnxTensor).floatBuffer
                            FloatArray(b.remaining()).also { b.get(it) }
                        }
                    }
                }
            }
        }
    }

    /** Any format Android can play -> 44.1 kHz stereo, fed to [to]. */
    private suspend fun decode(path: String, to: VoiceIsolator) {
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
            var left = FloatArray(0); var right = FloatArray(0)
            var toL: Resampler? = null; var toR: Resampler? = null // only for files that aren't 44.1 kHz
            var heard = false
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
                    if (left.size < n) { left = FloatArray(n); right = FloatArray(n) }
                    // First two channels; a mono file plays the same on both sides.
                    val second = if (ch > 1) 1 else 0
                    if (float) { val f = b.asFloatBuffer(); for (k in 0 until n) { left[k] = f.get(k * ch); right[k] = f.get(k * ch + second) } }
                    else { val s = b.asShortBuffer(); for (k in 0 until n) { left[k] = s.get(k * ch) / 32768f; right[k] = s.get(k * ch + second) / 32768f } }
                    heard = true
                    val rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    if (rate == 44_100) to.push(left, right, n)
                    else {
                        val l = toL ?: Resampler(rate, 44_100).also { toL = it }; val r = toR ?: Resampler(rate, 44_100).also { toR = it }
                        l.push(left, n); r.push(right, n)
                        to.push(l.out, r.out, l.count); l.clear(); r.clear()
                    }
                }
                codec.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
            check(heard) { "No audio in file" }
        } finally {
            runCatching { codec?.stop() }; codec?.release(); ex.release()
        }
    }
}
