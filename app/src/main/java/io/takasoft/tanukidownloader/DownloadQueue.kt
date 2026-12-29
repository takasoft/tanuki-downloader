package io.takasoft.tanukidownloader

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/**
 * Runs downloads with up to [slots] at once, starting them in submission order. Call from the main thread.
 *
 * A job does not hold a slot by itself. Its work takes one slot per video through [withSlot], so a
 * playlist job can run several of its videos side by side while still sharing the same limit with
 * other jobs. Slots are handed out first come, first served, so work that asked earlier always
 * starts earlier.
 *
 * Each job is isolated: cancelling a waiting or running job, or a job that throws, never stops
 * the jobs behind it.
 */
internal class DownloadQueue(private val scope: CoroutineScope, slots: Int = 1) {
    private val lock = Any()
    private val waiting = ArrayDeque<CompletableDeferred<Unit>>()
    private var running = 0
    private val jobs = mutableMapOf<String, Job>()

    /** Changing the limit never stops running work. A lower limit applies as slots free up. */
    var slots: Int = slots.coerceAtLeast(1)
        set(value) = synchronized(lock) {
            field = value.coerceAtLeast(1)
            promote()
        }

    fun enqueue(
        id: String,
        onCancelled: () -> Unit,
        onFailed: (Exception) -> Unit = {},
        download: suspend () -> Unit,
    ) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                download()
            } catch (e: CancellationException) {
                onCancelled()
                throw e
            } catch (e: Exception) {
                onFailed(e)
            } finally {
                // The same item can already run again, after it went back to waiting.
                if (jobs[id] === coroutineContext.job) jobs.remove(id)
            }
        }
        jobs[id] = job
        job.start()
    }

    fun cancel(id: String) {
        jobs[id]?.cancel()
    }

    /** Waits for a free slot in arrival order, runs [block], then frees the slot. */
    suspend fun <T> withSlot(block: suspend () -> T): T {
        acquire()
        try {
            return block()
        } finally {
            release()
        }
    }

    private suspend fun acquire() {
        val turn = synchronized(lock) {
            if (running < slots && waiting.isEmpty()) {
                running++
                return
            }
            CompletableDeferred<Unit>().also { waiting.addLast(it) }
        }
        try {
            turn.await()
        } catch (e: CancellationException) {
            synchronized(lock) {
                // A slot handed over just as the waiter was cancelled must go to the next in line.
                if (!waiting.remove(turn)) {
                    running--
                    promote()
                }
            }
            throw e
        }
    }

    private fun release() = synchronized(lock) {
        running--
        promote()
    }

    private fun promote() {
        while (running < slots && waiting.isNotEmpty()) {
            running++
            waiting.removeFirst().complete(Unit)
        }
    }
}
