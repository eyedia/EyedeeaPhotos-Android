package com.eyediatech.eyedeeaphotos.util

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.IOException

class ParallelUploaderTest {

    /** Holds every upload open until the test finishes it, so overlap is exact and not timing based. */
    private class FakeServer {
        val started = mutableListOf<Int>()
        private val replies = mutableMapOf<Int, CompletableDeferred<UploadOutcome<Int>>>()

        suspend fun upload(photo: Int): UploadOutcome<Int> {
            started.add(photo)
            return CompletableDeferred<UploadOutcome<Int>>().also { replies[photo] = it }.await()
        }

        fun reply(photo: Int, outcome: UploadOutcome<Int> = UploadOutcome.Uploaded(photo)) {
            replies.getValue(photo).complete(outcome)
        }
    }

    private fun scenario(
        photoCount: Int,
        steps: suspend (server: FakeServer, settle: suspend () -> List<Int>) -> Unit
    ): UploadRun<Int> = runBlocking {
        withTimeout(10_000) {
            val server = FakeServer()
            val run = async { uploadInParallel((1..photoCount).toList()) { server.upload(it) } }
            steps(server) {
                repeat(20) { yield() }
                server.started.toList()
            }
            run.await()
        }
    }

    private val dropped = UploadOutcome.NetworkFailed(IOException("dropped"))

    @Test
    fun sendsFirstPhotoAloneThenThreeAtOnce() {
        val run = scenario(6) { server, settle ->
            assertEquals(listOf(1), settle())
            server.reply(1)
            assertEquals(listOf(1, 2, 3, 4), settle())
            server.reply(3)
            assertEquals(listOf(1, 2, 3, 4, 5), settle())
            listOf(5, 4, 2).forEach { server.reply(it) }
            assertEquals(6, settle().size)
            server.reply(6)
        }
        assertEquals(listOf(1, 2, 3, 4, 5, 6), run.uploaded)
        assertEquals(0, run.failedCount)
        assertNull(run.stopError)
    }

    @Test
    fun refusedPhotosDoNotStopTheOthers() {
        val run = runBlocking {
            uploadInParallel((1..8).toList()) {
                if (it <= 4) UploadOutcome.PhotoRejected("too large") else UploadOutcome.Uploaded(it)
            }
        }
        assertEquals(listOf(5, 6, 7, 8), run.uploaded)
        assertEquals(4, run.failedCount)
        assertNull(run.stopError)
    }

    @Test
    fun usedUpAllowanceStartsNothingNewButLetsSendingPhotosFinish() {
        val exhausted = Exception("allowance")
        val run = scenario(10) { server, settle ->
            settle()
            server.reply(1)
            settle()
            server.reply(2, UploadOutcome.StopAll(exhausted))
            assertEquals(listOf(1, 2, 3, 4), settle())
            server.reply(3)
            server.reply(4)
        }
        assertEquals(listOf(1, 3, 4), run.uploaded)
        assertSame(exhausted, run.stopError)
    }

    @Test
    fun oneDropFailingThreePhotosContinuesOneAtATime() {
        val run = scenario(7) { server, settle ->
            settle()
            server.reply(1)
            settle()
            listOf(2, 3, 4).forEach { server.reply(it, dropped) }
            assertEquals(listOf(1, 2, 3, 4, 5), settle())
            server.reply(5)
            assertEquals(listOf(1, 2, 3, 4, 5, 6), settle())
            server.reply(6)
            settle()
            server.reply(7)
        }
        assertEquals(listOf(1, 5, 6, 7), run.uploaded)
        assertEquals(3, run.failedCount)
        assertNull(run.stopError)
    }

    @Test
    fun secondDropEndsTheRun() {
        var attempts = 0
        val run = runBlocking {
            uploadInParallel((1..50).toList()) {
                attempts++
                dropped as UploadOutcome<Int>
            }
        }
        assertEquals(2, attempts)
        assertSame(dropped.error, run.stopError)
    }

    @Test
    fun repeatedServerFailuresEndTheRun() {
        var attempts = 0
        val run = runBlocking {
            uploadInParallel((1..50).toList()) {
                attempts++
                UploadOutcome.ServerFailed("500") as UploadOutcome<Int>
            }
        }
        assertEquals(3, attempts)
        assertEquals("500", run.stopError?.message)
    }

    @Test
    fun missingFilesAreNotFailures() {
        val run = runBlocking {
            uploadInParallel((1..3).toList()) {
                if (it == 2) UploadOutcome.Uploaded(it) else UploadOutcome.Skipped
            }
        }
        assertEquals(listOf(2), run.uploaded)
        assertEquals(0, run.failedCount)
    }
}
