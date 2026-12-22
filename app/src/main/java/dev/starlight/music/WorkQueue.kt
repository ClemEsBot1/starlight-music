package dev.starlight.music

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

enum class WorkState { RUNNING, QUEUED, GOOD, NOTHING, FAILED }

/** One song's lyric search. */
data class Work(val id: String, val state: WorkState = WorkState.QUEUED, val note: String = "") {
    val active get() = state == WorkState.QUEUED || state == WorkState.RUNNING
}

/** Runs lyric searches, a few at a time ([slots]). Finished items stay in [items] as results until cleared. */
class WorkQueue(
    private val scope: CoroutineScope,
    private val slots: Int,
    /** Called whenever what is waiting changes, so it can be saved. */
    private val onChange: () -> Unit = {},
    private val run: suspend (Work) -> Pair<WorkState, String>,
) {
    var items by mutableStateOf<List<Work>>(emptyList())
        private set
    var paused by mutableStateOf(false)
        private set
    private val jobs = HashMap<String, Job>()

    /** Queues [ids], skipping ones already waiting or running. An old result for the same song is replaced. */
    @Synchronized
    fun add(ids: List<String>) {
        val waiting = items.filter { it.active }.map { it.id }.toSet()
        val new = ids.distinct().filter { it !in waiting }
        if (new.isEmpty()) return
        items = items.filterNot { it.id in new.toSet() } + new.map { Work(it) }
        pump()
    }

    /** Drops one search, running or not. */
    @Synchronized
    fun cancel(id: String) {
        items = items.filterNot { it.id == id && it.active }
        jobs.remove(id)?.cancel()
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

    private fun set(id: String, change: (Work) -> Work) { items = items.map { if (it.id == id) change(it) else it } }

    @Synchronized
    private fun pump() {
        onChange()
        if (paused) return
        while (items.count { it.state == WorkState.RUNNING } < slots) {
            val w = items.firstOrNull { it.state == WorkState.QUEUED } ?: break
            set(w.id) { it.copy(state = WorkState.RUNNING) }
            lateinit var job: Job
            job = scope.launch(start = CoroutineStart.LAZY) {
                val (state, note) = try {
                    run(w)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    WorkState.FAILED to (e.message ?: "Something went wrong")
                }
                finish(w.id, job, state, note)
            }
            jobs[w.id] = job
            job.start()
        }
    }

    @Synchronized
    private fun finish(id: String, job: Job, state: WorkState, note: String) {
        if (jobs[id] !== job) return // stopped, and maybe queued again since
        jobs.remove(id)
        set(id) { it.copy(state = state, note = note) }
        pump()
    }
}
