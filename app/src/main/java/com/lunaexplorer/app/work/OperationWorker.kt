package com.lunaexplorer.app.work

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.MainActivity
import com.lunaexplorer.app.R
import com.lunaexplorer.app.debug.DebugLog
import com.lunaexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock

private fun StorageFailureDetail.reportText(): String = when (this) {
    is StorageFailureDetail.Http -> "${method.name} HTTP $status"
    StorageFailureDetail.MissingStrongETag -> "Strong ETag unavailable"
}

class OperationWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    private val graph get() = (applicationContext as LunaApplication).graph
    override suspend fun doWork(): Result = graph.queue.execution.withLock {
        graph.queue.recoverInterrupted()
        if (!graph.database.hasQueued()) return@withLock Result.success()
        graph.prepareForWork()
        // A helper still starting would send an operation on Android/data to Android itself, which refuses it.
        graph.shizuku.settled()
        try {
            setForeground(foreground("Preparing file operations"))
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            // Nothing has been mutated yet, so the requests stay queued for the retry.
            graph.database.deferQueued("Waiting for Android to allow background execution: ${error.message ?: error.javaClass.simpleName}")
            return@withLock Result.retry()
        }
        while (currentCoroutineContext().isActive) {
            val request = graph.database.claimNext() ?: break
            var completedMutation = false
            var annotationUpdateFailed = false
            var stepType: OperationType? = null
            var stepDestination: NodeRef? = null
            var procedureResult: ProcedureExecutionResult? = null
            val changed = mutableSetOf<NodeRef>()
            try {
                supervisorScope {
                    val job = async(start = CoroutineStart.LAZY) {
                        if (graph.database.isCancelled(request.id)) throw CancellationException("Cancelled by user")
                        val emit: suspend (OperationEvent) -> Unit = { event ->
                            record(event, request)
                            if (event is OperationEvent.SourceChanged) {
                                completedMutation = true
                                try {
                                    graph.annotations.sourceChanged(event)
                                } catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) {
                                    currentCoroutineContext().ensureActive()
                                    annotationUpdateFailed = true
                                }
                            }
                            if (event is OperationEvent.ItemFinished && (event.outcome.status == ItemStatus.SUCCESS || event.outcome.destination != null)) {
                                val type = stepType ?: request.type
                                val source = event.outcome.source.takeIf { type in setOf(OperationType.MOVE, OperationType.DELETE, OperationType.RENAME) || request.deleteAfterArchive }
                                for (ref in listOfNotNull(source, event.outcome.destination, stepDestination ?: request.destination)) {
                                    if (ref.provider !in graph.virtualSourceProviders) continue
                                    changed.add(ref)
                                    if (!graph.virtualIndex.requiresExplicitRefresh(ref)) {
                                        try { graph.providers.provider(ref).parentOf(ref)?.let(changed::add) }
                                        catch (cancelled: CancellationException) { throw cancelled }
                                        catch (_: Exception) { currentCoroutineContext().ensureActive() }
                                    }
                                }
                            }
                            if (event is OperationEvent.ItemFinished && event.outcome.status == ItemStatus.SUCCESS) completedMutation = true
                            if (event is OperationEvent.ItemFinished && stepType in setOf(OperationType.MOVE, OperationType.DELETE, OperationType.RENAME)) {
                                graph.database.reconcileTrash(request.id, listOf(event.outcome))
                            }
                            if (event is OperationEvent.ItemFinished && request.deleteAfterArchive &&
                                event.outcome.status == ItemStatus.SUCCESS && event.outcome.source != null &&
                                event.outcome.destination == null) {
                                graph.database.reconcileTrash(request.id, listOf(event.outcome))
                            }
                        }
                        if (request.type == OperationType.PROCEDURE) {
                            ProcedureExecution(ProcedurePlanner(graph.providers, graph.annotations, graph.procedures), graph.engine).run(request,
                                onStep = { number, step ->
                                    if (graph.database.isCancelled(request.id)) throw CancellationException("Cancelled by user")
                                    stepType = step.type.takeIf { step.control == null }
                                    stepDestination = null
                                    val action = step.copyChanges?.let { "Copy changes" } ?: step.tagAction?.change?.label
                                        ?: step.control?.name ?: step.type.name
                                    val title = step.label.ifEmpty { action.lowercase().replace('_', ' ') }
                                    graph.database.journal(request.id,
                                        "Step $number/${request.steps.size}: $title", emptyList())
                                }, onEvent = emit, onOperation = { stepDestination = it.destination }, onStepFinished = { number, step, result ->
                                    val action = step.copyChanges?.let { "Copy changes" } ?: step.tagAction?.change?.label
                                        ?: step.control?.name ?: step.type.name
                                    val title = step.label.ifEmpty { action.lowercase().replace('_', ' ') }
                                    val detail = "Step $number/${request.steps.size}: $title — " +
                                        result.status.name.lowercase() +
                                        if (result.status == ProcedureStepStatus.SKIPPED) " (condition not met)"
                                        else " · ${result.outputCount} items"
                                    graph.database.journal(request.id, detail, emptyList(), detail)
                                }).also { procedureResult = it }.operation
                        } else if (request.involvesVault) {
                            DebugLog.duringVaultOperation { graph.engine.run(request, graph.queue.secretFor(request.id), emit) }
                        } else graph.engine.run(request, graph.queue.secretFor(request.id), emit)
                    }
                    graph.queue.running[request.id] = job
                    val result = job.await()
                    val conflicts = result.outcomes.filter { it.status == ItemStatus.CONFLICT }
                    val procedure = request.type == OperationType.PROCEDURE
                    graph.database.saveConflicts(request.id, if (procedure) emptyList() else conflicts, request.involvesVault)
                    val status = when {
                        conflicts.isNotEmpty() && !procedure -> "CONFLICT"
                        annotationUpdateFailed -> "PARTIAL"
                        result.outcomes.all { it.status == ItemStatus.SUCCESS || it.status == ItemStatus.SKIPPED } -> "SUCCEEDED"
                        completedMutation || result.outcomes.any { it.status == ItemStatus.SUCCESS || it.destination != null } -> "PARTIAL"
                        else -> "FAILED"
                    }
                    val counts = result.outcomes.groupingBy { it.status }.eachCount().entries.joinToString(" · ") {
                        "${it.value} ${it.key.name.lowercase()}"
                    }
                    if (!procedure) graph.database.reconcileTrash(request.id,
                        if (request.type in setOf(OperationType.MOVE, OperationType.RENAME, OperationType.DELETE)) result.outcomes
                        else emptyList())
                    val detail = if (procedure) {
                        requireNotNull(procedureResult).summary() + if (counts.isEmpty()) "" else " · $counts"
                    } else if (request.involvesVault) counts else conflicts.firstOrNull()?.message ?: counts
                    val report = if (annotationUpdateFailed) "$detail · Could not update some tags or comments" else detail
                    finish(request, status, report)
                }
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) {
                    graph.database.reconcileTrash(request.id, emptyList())
                    val byUser = graph.database.isCancelled(request.id)
                    finish(request, if (byUser) "CANCELLED" else "INTERRUPTED",
                        if (request.overwriteSource) "Overwrite interrupted. Originals may be partially overwritten."
                        else if (byUser) "Cancelled. Completed changes remain; inspect the results."
                        else "Background execution stopped. Inspect results and staging data before retrying.")
                }
                currentCoroutineContext().ensureActive()
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                graph.database.reconcileTrash(request.id, emptyList())
                val detail = if (request.involvesVault) listOfNotNull("Vault operation failed", failure.storageFailureDetail?.reportText()).joinToString(" · ")
                    else failure.message ?: "Operation failed"
                finish(request, if (completedMutation) "PARTIAL" else "FAILED", detail)
            } finally {
                graph.queue.running.remove(request.id)
                if (graph.database.queue.value.none { it.id == request.id && it.status == "CONFLICT" }) {
                    graph.queue.forgetSecret(request.id)
                }
                if (changed.isNotEmpty()) withContext(NonCancellable) {
                    try { graph.virtualIndex.markChanged(changed) } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { currentCoroutineContext().ensureActive() }
                    graph.virtualFolderChanges.trySend(changed.toSet())
                }
                if (request.sources.any { it.provider in setOf(
                    graph.incoming.id, graph.vaultSubtitleInputs.id, graph.vaultImageInputs.id, graph.vaultChecksumInputs.id,
                    graph.settingsExportInputs.id,
                ) }) {
                    withContext(NonCancellable) { graph.queue.discardFinishedInputs() }
                }
            }
        }
        Result.success()
    }
    private suspend fun finish(request: OperationRequest, status: String, detail: String) {
        graph.database.finish(request.id, status, detail)
        if (request.type == OperationType.PROCEDURE) {
            val title = graph.database.procedureRuns.value.firstOrNull { it.id == request.id }?.title ?: "Procedure"
            ProcedureNotifications(applicationContext).post(request, title, status, detail)
        }
    }
    private suspend fun record(event: OperationEvent, request: OperationRequest) {
        val vault = request.involvesVault
        // Only progress events cancel: the engine's NonCancellable cleanup must still reach its journal writes.
        if (event is OperationEvent.Progress && graph.database.isCancelled(event.requestId)) {
            throw CancellationException("Cancelled by user")
        }
        when (event) {
            is OperationEvent.Started -> graph.database.progress(event.requestId, 0, "", "Starting ${event.totalItems} item(s)")
            is OperationEvent.Progress -> {
                val name = if (vault) "Vault operation" else event.currentName
                // An extraction does not know its member count up front; totalItems is then 0.
                val items = if (event.totalItems > 0) "Item ${event.completedItems + 1}/${event.totalItems}"
                    else "Item ${event.completedItems + 1}"
                graph.database.progress(event.requestId, event.bytesCopied, name,
                    items + (event.totalBytes?.let { " · ${event.bytesCopied}/$it bytes" } ?: " · total size unknown"))
                notificationManager().notify(NOTIFICATION_ID, notification(if (vault) name else "Working on $name"))
            }
            is OperationEvent.Journal -> if (vault) {
                val phase = event.phase.name.lowercase().replace('_', ' ')
                graph.database.journal(event.requestId, event.stagingName?.let { "$phase · $it" } ?: phase,
                    listOfNotNull(event.artifact?.takeIf { it.isVaultEntry }), source = event.source?.takeIf { it.isVaultEntry },
                    destination = event.destination?.takeIf { it.isVaultEntry })
            } else graph.database.journal(event.requestId,
                "${event.phase.name.lowercase().replace('_', ' ')}: ${event.message}", listOfNotNull(event.artifact),
                if (event.phase != JournalPhase.STAGING || event.artifact == null) event.message else null,
                source = event.source, destination = event.destination)
            is OperationEvent.ItemFinished -> if (vault) {
                val detail = if (request.overwriteSource && event.outcome.status != ItemStatus.SUCCESS &&
                    event.outcome.destination != null) "Verified copy published; source removal incomplete"
                    else event.outcome.status.name.lowercase()
                val errno = event.outcome.errno?.let { "${it.call.name.lowercase()} (errno ${it.number})" }
                graph.database.journal(event.requestId, listOfNotNull(detail, event.outcome.error?.name, errno, event.outcome.detail?.reportText()).joinToString(" · "),
                    event.outcome.artifacts.filter { it.isVaultEntry })
            } else graph.database.journal(event.requestId, event.outcome.message.orEmpty(), event.outcome.artifacts,
                "${event.outcome.status.name.lowercase()}: ${event.outcome.message ?: "Item completed"}" +
                    (event.outcome.error?.let { " ($it)" } ?: ""), source = event.outcome.source, destination = event.outcome.destination)
            is OperationEvent.Finished, is OperationEvent.SourceChanged -> Unit
        }
    }
    override suspend fun getForegroundInfo(): ForegroundInfo = foreground("File operations")
    private fun notificationManager() = applicationContext.getSystemService(NotificationManager::class.java)
    private fun notification(text: String): Notification {
        notificationManager().createNotificationChannel(NotificationChannel(CHANNEL, "File operations", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(applicationContext, 0, Intent(applicationContext, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(R.drawable.ic_operation).setContentTitle("Luna Explorer").setContentText(text)
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .addAction(0, "Manage queue", open).build()
    }
    private fun foreground(text: String): ForegroundInfo = if (Build.VERSION.SDK_INT >= 29)
        ForegroundInfo(NOTIFICATION_ID, notification(text), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    else ForegroundInfo(NOTIFICATION_ID, notification(text))
    private companion object { const val CHANNEL = "file_operations"; const val NOTIFICATION_ID = 101 }
}
