package com.eyediatech.eyedeeaphotos.util

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** What happened to one photo. */
sealed class UploadOutcome<out R> {
    data class Uploaded<R>(val value: R) : UploadOutcome<R>()

    /** Nothing was sent, for example because the file is gone. */
    object Skipped : UploadOutcome<Nothing>()

    /** The server refused this photo. Other photos may still be fine. */
    data class PhotoRejected(val message: String) : UploadOutcome<Nothing>()

    /** The server refused for a reason that may affect every photo. */
    data class ServerFailed(val message: String) : UploadOutcome<Nothing>()

    /** The connection dropped or timed out. */
    data class NetworkFailed(val error: Exception) : UploadOutcome<Nothing>()

    /** No more photos may be sent now, for example because the allowance is used up. */
    data class StopAll(val error: Exception) : UploadOutcome<Nothing>()
}

/**
 * @property stopError set when the run ended before every photo was tried
 */
data class UploadRun<R>(
    val uploaded: List<R>,
    val failedCount: Int,
    val stopError: Exception?
)

/**
 * Sends photos a few at a time, one photo per call to [upload].
 *
 * - The first photo goes alone. It creates the server folder and renews the sign-in if needed.
 * - After a dropped connection, the rest go one at a time. A second drop ends the run.
 * - A run that ends early starts nothing new, but photos already being sent may finish.
 *
 * [upload] must report failures as an [UploadOutcome]. An exception cancels the whole run.
 */
suspend fun <T, R> uploadInParallel(
    items: List<T>,
    maxParallel: Int = MAX_PARALLEL_UPLOADS,
    upload: suspend (T) -> UploadOutcome<R>
): UploadRun<R> = coroutineScope {
    class Finished(val index: Int, val startedAfterDrop: Boolean, val outcome: UploadOutcome<R>)

    val finished = Channel<Finished>(Channel.UNLIMITED)
    val uploaded = sortedMapOf<Int, R>()
    var next = 0
    var active = 0
    var limit = 1
    var connectionDropped = false
    var failedCount = 0
    var serverFailuresInARow = 0
    var stopError: Exception? = null

    while (true) {
        while (stopError == null && active < limit && next < items.size) {
            val index = next++
            val startedAfterDrop = connectionDropped
            active++
            launch { finished.send(Finished(index, startedAfterDrop, upload(items[index]))) }
        }
        if (active == 0) break

        val result = finished.receive()
        active--
        when (val outcome = result.outcome) {
            is UploadOutcome.Uploaded -> {
                uploaded[result.index] = outcome.value
                serverFailuresInARow = 0
                if (!connectionDropped) limit = maxOf(1, maxParallel)
            }
            is UploadOutcome.Skipped -> Unit
            is UploadOutcome.PhotoRejected -> failedCount++
            is UploadOutcome.ServerFailed -> {
                failedCount++
                serverFailuresInARow++
                if (serverFailuresInARow >= MAX_SERVER_FAILURES_IN_A_ROW && stopError == null) {
                    stopError = Exception(outcome.message)
                }
            }
            is UploadOutcome.NetworkFailed -> {
                failedCount++
                // One drop can fail every photo that was being sent, so only a later photo counts as a second drop.
                if (result.startedAfterDrop && stopError == null) stopError = outcome.error
                connectionDropped = true
                limit = 1
            }
            is UploadOutcome.StopAll -> {
                failedCount++
                // The allowance and limit errors decide what the worker does next, so they win.
                stopError = outcome.error
            }
        }
    }
    UploadRun(uploaded.values.toList(), failedCount, stopError)
}

const val MAX_PARALLEL_UPLOADS = 3
private const val MAX_SERVER_FAILURES_IN_A_ROW = 3
