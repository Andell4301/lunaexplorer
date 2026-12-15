package com.lunaexplorer.app.data

import com.lunaexplorer.core.DeferredWrites
import com.lunaexplorer.core.Feature
import com.lunaexplorer.core.FileAnnotation
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.OperationEvent
import com.lunaexplorer.core.ProcedureTags
import com.lunaexplorer.core.ProviderRegistry
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

@Serializable
internal data class AnnotationAncestor(val ref: NodeRef, val childName: String)

@Serializable
internal data class StoredFileAnnotation(
    val tags: Set<String> = emptySet(),
    val comment: String? = null,
    val ancestors: List<AnnotationAncestor> = emptyList(),
) {
    val annotation get() = FileAnnotation(tags, comment)
}

internal class FileAnnotations(
    private val database: LunaDatabase,
    private val providers: ProviderRegistry,
    private val transientProvider: String,
) : ProcedureTags {
    private val lock = Mutex()
    private val _revision = MutableStateFlow(0L)
    val revision = _revision.asStateFlow()

    fun canAnnotate(ref: NodeRef): Boolean =
        !ref.isVaultEntry && ref.provider != transientProvider &&
            providers.all.any { it.id == ref.provider && Feature.STABLE_KEYS in it.features && it !is DeferredWrites }

    override suspend fun snapshot(): Map<NodeRef, FileAnnotation> = database.fileAnnotations().mapValues { it.value.annotation }

    suspend fun get(refs: Collection<NodeRef>): Map<NodeRef, FileAnnotation> =
        database.fileAnnotations(refs).mapValues { it.value.annotation }

    suspend fun listTags(): Set<String> = snapshot().values.flatMapTo(mutableSetOf()) { it.tags }

    override suspend fun tagged(tag: String): Set<NodeRef> =
        snapshot().filterValues { tag in it.tags }.keys

    override suspend fun change(refs: List<NodeRef>, tag: String, add: Boolean) =
        if (add) changeTags(refs, setOf(tag), emptySet()) else changeTags(refs, emptySet(), setOf(tag))

    suspend fun changeTags(refs: Collection<NodeRef>, add: Set<String>, remove: Set<String>) {
        require((add + remove).none(String::isBlank)) { "Enter a tag" }
        edit(refs) { it.copy(tags = (it.tags - remove) + add) }
    }

    suspend fun setComment(ref: NodeRef, comment: String?) =
        edit(listOf(ref)) { it.copy(comment = comment?.takeUnless(String::isEmpty)) }

    private suspend fun edit(refs: Collection<NodeRef>, transform: (StoredFileAnnotation) -> StoredFileAnnotation) {
        require(refs.all(::canAnnotate)) { "Tags and comments are unavailable here" }
        withContext(Dispatchers.IO) {
            lock.withLock {
                val current = database.fileAnnotations(refs)
                val updates = buildMap {
                    for (ref in refs.distinct()) {
                        val previous = current[ref]
                        val next = transform(previous ?: StoredFileAnnotation())
                        if (next == previous || (previous == null && next.empty)) continue
                        put(ref, when {
                            next.empty -> null
                            previous != null -> next
                            else -> {
                                val entry = providers.provider(ref).stat(ref)
                                next.copy(ancestors = ancestors(ref, entry.name))
                            }
                        })
                    }
                }
                write(updates)
            }
        }
    }

    suspend fun sourceChanged(event: OperationEvent.SourceChanged) =
        sourceChanged(event.source, event.destination, event.relativePath, event.subtree)

    suspend fun sourceChanged(
        source: NodeRef, destination: NodeRef?, relativePath: List<String> = emptyList(), subtree: Boolean = false,
    ) {
        if (!canAnnotate(source)) return
        withContext(Dispatchers.IO) {
            lock.withLock {
                val records = if (subtree) database.annotationTree(source)
                    else database.fileAnnotations(listOf(source))
                if (records.isEmpty()) return@withLock
                val targetRef = destination?.takeIf(::canAnnotate)
                if (targetRef == null) {
                    write(records.mapValues { null })
                    return@withLock
                }
                val target = providers.provider(targetRef)
                val picked = mutableMapOf<Pair<NodeRef, String>, NodeRef>()
                val replacements = records.map { (ref, record) ->
                    val path = if (ref == source) relativePath else relativePath +
                        record.ancestors.take(record.ancestors.indexOfFirst { it.ref == source } + 1)
                            .asReversed().map { it.childName }
                    val newRef = path.fold(targetRef) { parent, name ->
                        picked.getOrPut(parent to name) {
                            target.child(parent, name)?.ref
                                ?: throw StorageException(StorageError.NOT_FOUND, "Could not find moved item for tags and comments")
                        }
                    }
                    val name = path.lastOrNull() ?: target.stat(newRef).name
                    Triple(ref, newRef, record.copy(ancestors = ancestors(newRef, name)))
                }
                val existing = database.fileAnnotations(replacements.map { it.second })
                val updates = records.mapValues<NodeRef, StoredFileAnnotation, StoredFileAnnotation?> { null }.toMutableMap()
                for ((old, new, record) in replacements) {
                    val previous = existing[new]?.takeIf { old != new }
                    updates[new] = if (previous == null) record else record.copy(
                        tags = previous.tags + record.tags,
                        comment = listOfNotNull(previous.comment, record.comment).distinct()
                            .takeIf { it.isNotEmpty() }?.joinToString("\n\n"),
                    )
                }
                write(updates)
            }
        }
    }

    private suspend fun ancestors(ref: NodeRef, name: String): List<AnnotationAncestor> = buildList {
        val provider = providers.provider(ref)
        val visited = mutableSetOf(ref)
        var child = ref
        var childName = name
        var parent = provider.parentOf(child)
        while (parent != null && visited.add(parent)) {
            add(AnnotationAncestor(parent, childName))
            child = parent
            parent = provider.parentOf(child)
            if (parent != null) childName = provider.stat(child).name
        }
    }

    private suspend fun write(updates: Map<NodeRef, StoredFileAnnotation?>) {
        if (updates.isNotEmpty()) withContext(NonCancellable) {
            database.writeFileAnnotations(updates)
            _revision.value++
        }
    }

    private val StoredFileAnnotation.empty get() = tags.isEmpty() && comment == null
}
