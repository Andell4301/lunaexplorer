package com.lunaexplorer.app.ui

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PdfSelectionRequestsTest {
    @Test fun `a drag shows completed bounds and skips queued positions it has already passed`() = runTest {
        val requests = PdfSelectionRequests()
        val started = mutableListOf<Int>()
        val displayed = mutableListOf<Pair<String?, Boolean>>()
        backgroundScope.launch {
            requests.collect(
                select = { _, range ->
                    started += range.end.index
                    delay(50)
                    PdfTextSelection(range.end.index.toString(), emptyList(), range.start, range.end)
                },
                publish = { selected, settled -> displayed += selected.getOrThrow()?.text to settled },
            )
        }

        requests.request(0, PdfTextBoundary(0), PdfTextBoundary(1), restart = true)
        runCurrent()
        requests.request(0, PdfTextBoundary(0), PdfTextBoundary(2))
        requests.request(0, PdfTextBoundary(0), PdfTextBoundary(3))
        advanceTimeBy(51)

        assertEquals(listOf(1, 3), started)
        assertEquals(listOf("1" to false), displayed)

        advanceTimeBy(50)
        assertEquals(listOf("1" to false, "3" to true), displayed)
    }

    @Test fun `starting another selection never shows bounds from the previous gesture`() = runTest {
        val requests = PdfSelectionRequests()
        val displayed = mutableListOf<String?>()
        backgroundScope.launch {
            requests.collect(
                select = { _, range ->
                    delay(50)
                    PdfTextSelection(range.end.index.toString(), emptyList(), range.start, range.end)
                },
                publish = { selected, _ -> displayed += selected.getOrThrow()?.text },
            )
        }

        requests.request(0, PdfTextBoundary(0), PdfTextBoundary(1), restart = true)
        runCurrent()
        requests.request(0, PdfTextBoundary(3), PdfTextBoundary(4), restart = true)
        advanceTimeBy(101)

        assertEquals(listOf("4"), displayed)
    }
}
