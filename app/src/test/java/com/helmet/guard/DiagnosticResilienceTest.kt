package com.helmet.guard

import com.helmet.guard.core.diagnostics.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.OutputStream

class DiagnosticResilienceTest {
    @Test fun rejectedAndFailedWritesAreCountedSeparatelyAndFlushStillFinishes() = runTest {
        val queue = DiagnosticWrites(backgroundScope, 2)
        var succeeded = 0
        queue.enqueue { error("DB busy") }
        queue.enqueue { succeeded++ }
        repeat(100) { queue.enqueue { fail("overfull") } }
        queue.flush()
        queue.enqueue { succeeded++ }
        queue.flush()
        assertEquals(100L, queue.rejectedCount)
        assertEquals(1L, queue.failedCount)
        assertEquals(2, succeeded)
    }

    @Test fun diagnosticEscapingHandlesControlsAndTrailingBackslashAtCutoff() {
        assertEquals("\\u0009\\u000d\\u000a\\u0000\\\"\\\\", diagnosticJsonText("\t\r\n\u0000\"\\"))
        assertEquals("x".repeat(799) + "\\\\", diagnosticJsonText("x".repeat(799) + "\\more"))
    }

    @Test fun crashAttachmentReadsOnlyPrefix() {
        val input = "a".repeat(100000).reader()
        assertEquals(64000, input.readTextLimited(64000).length)
        assertEquals(36000, input.readText().length)
        assertEquals("短", "短".reader().readTextLimited(50))
    }

    @Test fun cancelledLargeTransferStopsAtNextBufferAndClosesWithoutAdvancing() = runTest {
        val file = File.createTempFile("diagnostics", ".zip")
        try {
            file.writeBytes(ByteArray(100000))
            var chunks = 0
            var closed = false
            val task = launch {
                val owner = coroutineContext.job
                saveDiagnosticZip(file, object : OutputStream() {
                    override fun write(b: Int) = error("unexpected")
                    override fun write(b: ByteArray, off: Int, len: Int) { chunks++; owner.cancel() }
                    override fun close() { closed = true }
                }) { fail("cancelled") }
            }
            task.join()
            assertTrue(task.isCancelled)
            assertTrue(closed)
            assertEquals(1, chunks)
        } finally { file.delete() }
    }

    @Test fun failedPreferenceCommitCannotAdvanceCurrentOrNextExport() {
        var cached = 3L
        var allow = false
        val cursor = SavedDiagnosticCursor(cached) { cached = it; allow }
        assertTrue(runCatching { cursor.advance(20) }.isFailure)
        assertEquals(3L, cursor.value)
        assertEquals(3L, cached)
        allow = true
        cursor.advance(20)
        cursor.advance(7)
        assertEquals(20L, cursor.value)
        assertEquals(20L, cached)
    }

    @Test fun failedZipCreationDoesNotLeaveShareablePartialFile() = runTest {
        val file = File.createTempFile("partial", ".zip")
        val result = runCatching {
            buildDiagnosticFile(file) {
                file.writeText("partial")
                error("storage")
            }
        }
        assertTrue(result.isFailure)
        assertFalse(file.exists())
    }

    @Test fun cancelledSingleWriteDoesNotHangNextFlush() = runTest {
        val queue = DiagnosticWrites(backgroundScope)
        queue.enqueue { throw CancellationException("cancelled DAO call") }
        queue.flush()
        assertEquals(1L, queue.failedCount)
    }
}
