package com.helmet.guard

import com.helmet.guard.core.update.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.nio.file.Files

@OptIn(ExperimentalCoroutinesApi::class)
class UpdateWorkTest {
    @Test fun obsoleteResultCannotPublishProgressReadyOrInstaller() {
        val work = UpdateWork()
        val check = work.next()
        val old = work.next()
        val latest = work.next()
        val calls = mutableListOf<String>()
        assertFalse(work.publish(check) { calls += "old check" })
        for (state in listOf("progress", "ready", "install", "error")) {
            assertFalse(work.publish(old) { calls += state })
        }
        assertTrue(work.publish(latest) { calls += "new" })
        assertEquals(listOf("new"), calls)
    }

    @Test fun cancelledBlockingReadCannotWriteBytesOrPublishProgress() = runTest {
        val output = ByteArrayOutputStream()
        val task = launch {
            val owner = coroutineContext.job
            val source = object : ByteArrayInputStream(byteArrayOf(1, 2, 3)) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    owner.cancel()
                    return super.read(b, off, len)
                }
            }
            copyUpdate(source, output, 3) { fail("cancelled progress") }
        }
        task.join()
        assertTrue(task.isCancelled)
        assertEquals(0, output.size())
    }

    @Test fun sameVersionRetryWaitsForCleanupAndUsesADifferentFile() = runTest {
        val work = UpdateWork()
        val dir = Files.createTempDirectory("update-test").toFile()
        try {
            val old = work.next()
            val release = CompletableDeferred<Unit>()
            lateinit var original: File
            val transfer = launch {
                work.transfer(old) {
                    withUpdateFile(dir) {
                        original = it
                        try { awaitCancellation() }
                        finally { withContext(NonCancellable) { release.await() } }
                    }
                }
            }
            runCurrent()
            val next = work.next()
            transfer.cancel()
            var started = false
            val retry = launch {
                work.transfer(next) {
                    started = true
                    assertFalse(original.exists())
                    withUpdateFile(dir) { file ->
                        assertNotEquals(original, file)
                        file.writeText("new")
                        true
                    }
                }
            }
            runCurrent()
            assertFalse(started)
            release.complete(Unit)
            retry.join()
            assertEquals("new", dir.listFiles()!!.single().readText())
        } finally { dir.deleteRecursively() }
    }

    @Test fun truncatedOversizedAndEmptyDownloadsNeverFinish() = runTest {
        for (n in listOf(0, 2, 4)) {
            val result = runCatching { copyUpdate(ByteArray(n).inputStream(), ByteArrayOutputStream(), 3) {} }
            assertTrue(result.isFailure)
        }
        assertEquals(3L, copyUpdate(ByteArray(3).inputStream(), ByteArrayOutputStream(), null) {})
    }

    @Test fun supersededWaitingRequestCannotStartAndUnpublishedFileIsRemoved() = runTest {
        val work = UpdateWork()
        val obsolete = work.next()
        work.next()
        assertTrue(runCatching { work.transfer(obsolete) { fail() } }.exceptionOrNull() is CancellationException)
        val dir = Files.createTempDirectory("update-test").toFile()
        try {
            withUpdateFile(dir) { it.writeText("partial"); false }
            assertTrue(dir.listFiles()!!.isEmpty())
            runCatching { withUpdateFile(dir) { error("failed") } }
            assertTrue(dir.listFiles()!!.isEmpty())
        } finally { dir.deleteRecursively() }
    }
}
