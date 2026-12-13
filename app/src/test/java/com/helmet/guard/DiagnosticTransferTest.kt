package com.helmet.guard

import com.helmet.guard.core.diagnostics.saveDiagnosticZip
import com.helmet.guard.core.diagnostics.writeEventPages
import com.helmet.guard.data.db.SystemLogEntity
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DiagnosticTransferTest {
    @get:Rule val files = TemporaryFolder()
    private fun row(id: Long) = SystemLogEntity(id, 100_000 - id, "INFO", "test", "event")

    @Test fun sparseIdsReverseTimestampsAndConcurrentAppendSurviveEightPages() = runTest {
        val ids = (1L..3_509L).map { it * 3 }
        val through = ids[3_505]
        val seen = mutableListOf<Long>()
        val starts = mutableListOf<Long>()
        writeEventPages(9, through, 3_503, { after, end ->
            assertEquals(through, end)
            starts += after
            ids.filter { it > after && it <= end }.take(500).map(::row)
        }) { seen += it.id }
        assertEquals(ids.subList(3, 3_506), seen)
        assertEquals(8, starts.size)
        assertEquals(through, seen.last())
        val next = mutableListOf<Long>()
        writeEventPages(through, ids.last(), 3, { after, end ->
            ids.filter { it > after && it <= end }.map(::row)
        }) { next += it.id }
        assertEquals(ids.takeLast(3), next)
    }

    @Test fun emptySnapshotDoesNotQueryAndInvalidPagesFailClosed() = runTest {
        writeEventPages(8, 8, 0, { _, _ -> error("unexpected page") }) { fail() }
        for (bad in listOf(emptyList(), listOf(2L, 2L), listOf(4L, 3L), listOf(5L), listOf(4L))) {
            val failure = runCatching {
                writeEventPages(1, 4, 2, { _, _ -> bad.map(::row) }) {}
            }.exceptionOrNull()
            assertTrue("page $bad", failure is IllegalStateException)
        }
    }

    private fun archive() = files.newFile().apply {
        ZipOutputStream(outputStream()).use {
            it.putNextEntry(ZipEntry("events.ndjson"))
            it.write("example".toByteArray())
            it.closeEntry()
        }
    }

    @Test fun successMarksExactlyOnceAfterDestinationClosesAndZipIsReadable() = runTest {
        val file = archive()
        var closed = false
        val dest = object : ByteArrayOutputStream() {
            override fun close() { super.close(); closed = true }
        }
        var commits = 0
        saveDiagnosticZip(file, dest) {
            assertTrue(closed)
            assertEquals(file, it)
            ZipInputStream(dest.toByteArray().inputStream()).use { zip ->
                assertEquals("events.ndjson", zip.nextEntry.name)
                assertEquals("example", zip.readBytes().decodeToString())
            }
            commits++
        }
        assertEquals(1, commits)
    }

    @Test fun writeOrCloseFailureNeverCommitsCursor() = runTest {
        for (failOnClose in listOf(false, true)) {
            val dest = object : ByteArrayOutputStream() {
                override fun write(bytes: ByteArray, off: Int, len: Int) {
                    if (!failOnClose) throw IOException("write")
                    super.write(bytes, off, len)
                }
                override fun close() { if (failOnClose) throw IOException("close") }
            }
            val failure = runCatching { saveDiagnosticZip(archive(), dest) { fail("advanced") } }.exceptionOrNull()
            assertEquals(if (failOnClose) "close" else "write", failure?.message)
        }
    }

    @Test fun cancellationDuringCloseDoesNotConsumeSnapshot() = runTest {
        val file = archive()
        var committed = false
        val job = launch {
            val owner = coroutineContext.job
            val dest = object : ByteArrayOutputStream() {
                override fun close() { owner.cancel() }
            }
            saveDiagnosticZip(file, dest) { committed = true }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertFalse(committed)
    }
}
