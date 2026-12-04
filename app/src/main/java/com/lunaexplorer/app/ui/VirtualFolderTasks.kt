package com.lunaexplorer.app.ui

import android.os.FileObserver
import com.lunaexplorer.app.AppGraph
import com.lunaexplorer.app.model.VirtualFolderSource
import com.lunaexplorer.app.storage.VirtualSourcePhase
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.PathAddressable
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import java.io.File

internal class VirtualFolderTasks(
    private val graph: AppGraph,
    private val lifecycle: CoroutineScope,
    private val sources: () -> List<VirtualFolderSource>,
    private val message: (String) -> Unit,
) {
    private val index get() = graph.virtualIndex
    private var schedule: Job? = null
    private val requested = mutableMapOf<NodeRef, Job>()
    private val changes = Channel<NodeRef>(Channel.UNLIMITED)

    init {
        lifecycle.launch {
            for (first in changes) {
                delay(350)
                val refs = buildSet {
                    add(first)
                    while (true) add(changes.tryReceive().getOrNull() ?: break)
                }
                guarded { index.refreshAffected(sources(), refs) }
            }
        }
    }

    fun configure(before: List<VirtualFolderSource>, current: List<VirtualFolderSource>, restored: Boolean = false) {
        graph.virtualSourceProviders = current.mapTo(HashSet()) { it.ref.provider }
        if (restored) lifecycle.launch {
            guarded { index.cleanupSources { sources().mapTo(HashSet()) { it.ref } } }
        }
        if (before == current) return
        schedule?.cancel()
        val removed = before.map { it.ref } - current.map { it.ref }.toSet()
        removed.forEach { requested.remove(it)?.cancel() }
        lifecycle.launch {
            for (ref in removed) if (sources().none { it.ref == ref }) guarded { index.remove(ref) }
        }
        if (current.isEmpty()) return
        val old = before.associateBy { it.ref }
        schedule = lifecycle.launch {
            val local = current.filterNot { index.requiresExplicitRefresh(it.ref) }
            val watches = local.filter { !it.ref.isVaultEntry }.mapNotNull { watch(it.ref) }
            try {
                val statuses = index.statuses(local).associateBy { it.ref }
                for (source in local) {
                    val previous = old[source.ref]
                    val status = statuses[source.ref]
                    val changed = previous != null && (previous.fullText != source.fullText || previous.ocr != source.ocr) ||
                        restored && index.needsReconfigure(source)
                    val due = status?.lastScanned?.let { System.currentTimeMillis() - it >= RECONCILE_MILLIS } ?: true
                    if (changed || status?.stale == true || status?.phase in setOf(null, VirtualSourcePhase.NEW, VirtualSourcePhase.SCANNING) || source.periodic && due) {
                        guarded { index.scan(source) }
                    }
                }
                val periodic = local.filter { it.periodic }
                if (periodic.isEmpty() && watches.isNotEmpty()) awaitCancellation()
                while (periodic.isNotEmpty() && isActive) {
                    delay(RECONCILE_MILLIS)
                    periodic.forEach { source -> guarded { index.scan(source) } }
                }
            } finally { watches.forEach { it.stopWatching() } }
        }
    }

    fun refresh(refs: Set<NodeRef>, done: () -> Unit = {}) {
        val jobs = sources().filter { it.ref in refs }.map { source ->
            requested[source.ref] ?: lifecycle.launch(start = CoroutineStart.LAZY) {
                try { guarded(report = true) { index.scan(source, explicit = true) } }
                finally { requested.remove(source.ref) }
            }.also { job -> requested[source.ref] = job; job.start() }
        }
        lifecycle.launch {
            try { jobs.joinAll() } finally { done() }
        }
    }

    fun invalidate(folder: NodeRef) { changes.trySend(folder) }

    fun fileChanged(ref: NodeRef, knownParent: NodeRef?) {
        if (sources().none { it.ref.provider == ref.provider }) return
        if (knownParent != null) { invalidate(knownParent); return }
        if (index.requiresExplicitRefresh(ref)) { invalidate(ref); return }
        lifecycle.launch {
            guarded { graph.providers.provider(ref).parentOf(ref)?.let(::invalidate) }
        }
    }

    @Suppress("DEPRECATION")
    private fun watch(ref: NodeRef): FileObserver? {
        val storage = graph.providers.all.firstOrNull { it.id == ref.provider } as? PathAddressable ?: return null
        val folder = storage.pathOf(ref) ?: return null
        val mask = FileObserver.CLOSE_WRITE or FileObserver.MOVED_FROM or FileObserver.MOVED_TO or
            FileObserver.CREATE or FileObserver.DELETE or FileObserver.ATTRIB or FileObserver.DELETE_SELF or FileObserver.MOVE_SELF
        return object : FileObserver(folder, mask) {
            override fun onEvent(event: Int, path: String?) {
                if (path == null || !index.isIndexFile(File(folder, path))) invalidate(ref)
            }
        }.also { it.startWatching() }
    }

    private suspend fun guarded(report: Boolean = false, action: suspend () -> Unit) {
        try { action() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            if (report) message("Index refresh failed")
        }
    }

    private companion object { const val RECONCILE_MILLIS = 15 * 60 * 1000L }
}
