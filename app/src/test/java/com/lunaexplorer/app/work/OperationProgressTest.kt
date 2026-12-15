package com.lunaexplorer.app.work

import com.lunaexplorer.core.*
import org.junit.Assert.*
import org.junit.Test

class OperationProgressTest {
    private val first = NodeRef("local", "file1")
    private val second = NodeRef("local", "file2")
    private val request = OperationRequest(type = OperationType.COPY, sources = listOf(first, second))

    @Test fun `a new file and its verification have separate rates without counting verification as a second copy`() {
        var millis = 0L
        val tracker = OperationProgressTracker(request) { millis }
        tracker.record(OperationEvent.Started(request.id, 2))
        val chunk = OperationEvent.Progress(request.id, first, "one", 512, 4096, 0, 2)
        tracker.record(chunk)
        millis += 1000
        tracker.record(chunk.copy(bytesCopied = 2048, phaseBytes = 2048))
        with(tracker.updates.value) {
            assertEquals(50, percent)
            assertEquals(1536L, bytesPerSecond)
            assertEquals(2L, secondsLeft)
        }
        tracker.record(chunk.copy(bytesCopied = 4096, phase = ProgressPhase.VERIFYING, phaseBytes = 1024))
        with(tracker.updates.value) {
            assertEquals(25, percent)
            assertEquals(4096L, transferred)
            assertNull(bytesPerSecond)
        }
        tracker.record(OperationEvent.Progress(request.id, second, "two", 20, null, 1, 2))
        with(tracker.updates.value) {
            assertEquals(4116L, transferred)
            assertEquals(50, percent)
            assertNull(secondsLeft)
            assertNull(bytesPerSecond)
        }
    }

    @Test fun `members already extracted are not counted again and unknown totals stay indeterminate`() {
        val tracker = OperationProgressTracker(request.copy(type = OperationType.EXTRACT_ARCHIVE))
        tracker.record(OperationEvent.Progress(request.id, first, "file", 4096, null, 3, 0, ProgressPhase.EXTRACTING))
        with(tracker.updates.value) {
            assertNull(fraction)
            assertTrue(position.contains("3"))
            assertEquals(4096L, bytes)
        }
    }

    @Test fun `publishing clears the copy percentage and elapsed estimates`() {
        val tracker = OperationProgressTracker(request)
        tracker.record(OperationEvent.Progress(request.id, first, "file", 100, 100, 0, 1))
        tracker.record(OperationEvent.Journal(request.id, JournalPhase.COMMITTING, first))
        with(tracker.updates.value) {
            assertNull(fraction)
            assertNull(bytesPerSecond)
            assertEquals(100L, transferred)
        }
    }

    @Test fun `deferred removal revisits earlier sources but a new procedure step copies them again`() {
        val tracker = OperationProgressTracker(request)
        val copied = OperationEvent.Progress(request.id, first, "one", 40, 40, 0, 2)
        tracker.record(copied)
        tracker.record(OperationEvent.Progress(request.id, second, "two", 70, 70, 1, 2))
        tracker.record(copied.copy(phase = ProgressPhase.DELETING, phaseBytes = 0, phaseTotal = null))
        assertEquals(110L, tracker.updates.value.transferred)
        tracker.step(2)
        tracker.record(OperationEvent.Started(request.id, 1))
        tracker.record(copied.copy(totalItems = 1))
        assertEquals(2, tracker.updates.value.step)
        assertEquals(150L, tracker.updates.value.transferred)
    }
}
