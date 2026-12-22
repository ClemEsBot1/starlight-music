package dev.starlight.music

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

enum class Kind { LYRICS, TIMING }
enum class WorkState { RUNNING, QUEUED, GOOD, NOTHING, FAILED }

/** One lyric search or word-timing job for one song. [auto]: started by playing the song, not by a button. */
data class Work(val id: String, val kind: Kind, val state: WorkState = WorkState.QUEUED, val note: String = "", val auto: Boolean = false) {
    val active get() = state == WorkState.QUEUED || state == WorkState.RUNNING
}

/**
 * Runs lyric searches and timing jobs, a few of each kind at a time ([slots]). Finished items stay in
 * [items] as results until cleared. A song's timing job waits for its lyric search.
 */
class WorkQueue(
    private val scope: CoroutineScope,
    private val slots: Map<Kind, Int>,
    /** Called whenever what is waiting changes, so it can be saved. */
    private val onChange: () -> Unit = {},
    private val run: suspend (Work) -> Pair<WorkState, String>,
) {
    var items by mutableStateOf<List<Work>>(emptyList())
        private set
    var paused by mutableStateOf(false)
        private set
    private val jobs = HashMap<Pair<String, Kind>, Job>()

    /** Queues [ids], skipping ones already waiting or running. An old result for the same job is replaced. */
    @Synchronized
    fun add(ids: List<String>, kind: Kind, front: Boolean = false, auto: Boolean = false) {
        val waiting = items.filter { it.active && it.kind == kind }.map { it.id }.toSet()
        val new = ids.distinct().filter { it !in waiting }.map { Work(it, kind, auto = auto) }
        if (new.isEmpty()) return
        val fresh = new.map { it.id }.toSet()
        val kept = items.filterNot { it.kind == kind && it.id in fresh }
        items = if (front) new + kept else kept + new
        pump()
    }

    /** Drops one job, running or not. */
    @Synchronized
    fun cancel(id: String, kind: Kind) {
        items = items.filterNot { it.id == id && it.kind == kind && it.active }
        jobs.remove(id to kind)?.cancel()
        pump()
    }

    /** Cancels everything waiting or running; results stay. */
    @Synchronized
    fun stop() {
        items = items.filterNot { it.active }
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        paused = false
        onChange()
    }

    /** Stops working but keeps the queue. Songs in progress go back to waiting and start over on [resume]. */
    @Synchronized
    fun pause() {
        paused = true
        items = items.map { if (it.state == WorkState.RUNNING) it.copy(state = WorkState.QUEUED, note = "") else it }
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        onChange()
    }

    @Synchronized
    fun resume() { paused = false; pump() }

    @Synchronized
    fun clearResults() { items = items.filter { it.active } }

    /** Forgets songs queued by playback that have not started yet. */
    @Synchronized
    fun dropAuto() { items = items.filterNot { it.auto && it.state == WorkState.QUEUED } }

    /** Fails everything of [kind] still waiting, e.g. when the model cannot be downloaded. */
    @Synchronized
    fun failWaiting(kind: Kind, note: String) {
        items = items.map { if (it.kind == kind && it.state == WorkState.QUEUED) it.copy(state = WorkState.FAILED, note = note) else it }
    }

    @Synchronized
    fun note(id: String, kind: Kind, text: String) = set(id, kind) { if (it.state == WorkState.RUNNING) it.copy(note = text) else it }

    private fun set(id: String, kind: Kind, change: (Work) -> Work) {
        items = items.map { if (it.id == id && it.kind == kind) change(it) else it }
    }

    @Synchronized
    private fun pump() {
        onChange()
        if (paused) return
        for (kind in Kind.entries) while (items.count { it.kind == kind && it.state == WorkState.RUNNING } < (slots[kind] ?: 1)) {
            val searching = if (kind == Kind.TIMING) items.filter { it.kind == Kind.LYRICS && it.active }.map { it.id }.toSet() else emptySet()
            val w = items.firstOrNull { it.kind == kind && it.state == WorkState.QUEUED && it.id !in searching } ?: break
            set(w.id, kind) { it.copy(state = WorkState.RUNNING) }
            val key = w.id to kind
            lateinit var job: Job
            job = scope.launch(start = CoroutineStart.LAZY) {
                val (state, note) = try {
                    run(w)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    WorkState.FAILED to (e.message ?: "Something went wrong")
                }
                finish(key, job, state, note)
            }
            jobs[key] = job
            job.start()
        }
    }

    @Synchronized
    private fun finish(key: Pair<String, Kind>, job: Job, state: WorkState, note: String) {
        if (jobs[key] !== job) return // stopped, and maybe queued again since
        jobs.remove(key)
        set(key.first, key.second) { it.copy(state = state, note = note) }
        pump()
    }
}
