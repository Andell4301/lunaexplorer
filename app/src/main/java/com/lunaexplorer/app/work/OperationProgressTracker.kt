package com.lunaexplorer.app.work

import com.lunaexplorer.app.model.OperationProgress
import com.lunaexplorer.core.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class OperationProgressTracker(
    request: OperationRequest,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val vault = request.involvesVault
    private val state = MutableStateFlow(OperationProgress("Preparing", steps = request.steps.size))
    val updates = state.asStateFlow()
    private var source: NodeRef? = null
    private val copied = mutableMapOf<NodeRef?, Long>()
    private var sampleTime = 0L
    private var sampleBytes = 0L
    private var samplePhase: ProgressPhase? = null
    private var sampleName = ""

    fun step(number: Int) {
        state.value = OperationProgress("Preparing", transferred = state.value.transferred,
            step = number, steps = state.value.steps)
        samplePhase = null
    }

    fun record(event: OperationEvent) {
        val current = state.value
        when (event) {
            is OperationEvent.Started -> {
                copied.clear()
                source = null
                samplePhase = null
                state.value = OperationProgress("Preparing", transferred = current.transferred,
                    totalItems = event.totalItems, step = current.step, steps = current.steps)
            }
            is OperationEvent.Progress -> update(event, current)
            is OperationEvent.Journal -> {
                val phase = when (event.phase) {
                    JournalPhase.COMMITTING -> {
                        if (samplePhase == ProgressPhase.RENAMING || samplePhase == ProgressPhase.CREATING) return
                        "Publishing"
                    }
                    JournalPhase.PUBLISHED -> "Finishing"
                    JournalPhase.DELETING_SOURCE -> "Deleting"
                    JournalPhase.CLEANUP -> "Cleaning up"
                    else -> return
                }
                samplePhase = null
                state.value = current.copy(phase = phase, bytes = null, totalBytes = null, bytesPerSecond = null)
            }
            else -> Unit
        }
    }

    private fun update(event: OperationEvent.Progress, current: OperationProgress) {
        val archive = event.phase == ProgressPhase.COMPRESSING || event.phase == ProgressPhase.EXTRACTING
        val changedSource = source != event.source
        source = event.source
        // Verification can revisit earlier sources after a deferred write.
        val previousBytes = copied[event.source] ?: 0L
        val added = (event.bytesCopied - previousBytes).coerceAtLeast(0)
        if (added > 0) copied[event.source] = event.bytesCopied
        val time = now()
        val bytes = event.phaseBytes
        var rate = current.bytesPerSecond
        if (changedSource || samplePhase != event.phase || bytes < sampleBytes || !archive && sampleName != event.currentName) {
            samplePhase = event.phase
            sampleName = event.currentName
            sampleTime = time
            sampleBytes = bytes
            rate = null
        } else if (time - sampleTime >= 600) {
            val measured = (bytes - sampleBytes) * 1000.0 / (time - sampleTime)
            rate = (rate?.let { it * .6 + measured * .4 } ?: measured).toLong().takeIf { it > 0 && measured > 0 }
            sampleTime = time
            sampleBytes = bytes
        }
        val label = when (event.phase) {
            ProgressPhase.COPYING -> "Copying"
            ProgressPhase.VERIFYING -> "Verifying"
            ProgressPhase.DELETING -> "Deleting"
            ProgressPhase.OVERWRITING -> "Overwriting"
            ProgressPhase.MOVING -> "Moving"
            ProgressPhase.RENAMING -> "Renaming"
            ProgressPhase.CREATING -> "Creating folder"
            ProgressPhase.COMPRESSING -> "Compressing"
            ProgressPhase.EXTRACTING -> "Extracting"
            ProgressPhase.UPDATING_ARCHIVE -> "Updating archive"
        }
        state.value = OperationProgress(
            phase = label, name = if (vault) "Vault operation" else event.currentName,
            bytes = bytes, totalBytes = event.phaseTotal, bytesPerSecond = rate,
            transferred = current.transferred + added.coerceAtMost(Long.MAX_VALUE - current.transferred),
            completedItems = event.completedItems, totalItems = event.totalItems, archive = archive,
            step = current.step, steps = current.steps,
        )
    }
}
