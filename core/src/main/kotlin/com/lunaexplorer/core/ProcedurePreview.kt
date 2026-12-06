package com.lunaexplorer.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.fold

data class ProcedureStepPreview(
    val sources: List<ProcedureMatch> = emptyList(),
    val destination: ProcedureLocation? = null,
    val destinationAnchorName: String? = null,
    val targetNames: List<String> = emptyList(),
    val existingNames: Set<String> = emptySet(),
    val createsDestination: Boolean = false,
    val affectedBy: List<Int> = emptyList(),
    val conditionalStops: List<Int> = emptyList(),
    val stoppedBy: Int? = null,
    val problem: String? = null,
)

class ProcedurePreview(private val registry: ProviderRegistry) {
    private val planner = ProcedurePlanner(registry)

    suspend fun inspect(steps: List<ProcedureStep>, names: ProcedureNames = ProcedureNames()): List<ProcedureStepPreview> {
        validateProcedureSteps(steps)
        val changes = linkedMapOf<Int, List<ProcedureLocation>>()
        val conditionalStops = mutableListOf<Int>()
        var stoppedBy: Int? = null
        return steps.mapIndexed { index, step ->
            currentCoroutineContext().ensureActive()
            val number = index + 1
            val stops = conditionalStops.toList()
            when {
                stoppedBy != null -> ProcedureStepPreview(stoppedBy = stoppedBy)
                step.control == ProcedureControl.STOP -> {
                    if (step.conditions.isEmpty()) stoppedBy = number else conditionalStops += number
                    ProcedureStepPreview(conditionalStops = stops)
                }
                else -> inspectStep(step, names, changes, number).copy(conditionalStops = stops)
            }
        }
    }

    private suspend fun inspectStep(
        step: ProcedureStep,
        names: ProcedureNames,
        changes: MutableMap<Int, List<ProcedureLocation>>,
        number: Int,
    ): ProcedureStepPreview {
        val sourceLocations = mutableListOf<ProcedureLocation>()
        var sources = emptyList<ProcedureMatch>()
        var destination = step.destination?.expand(names)
        var lookup: ProcedureLocationLookup? = null
        val name = step.name?.let(names::expand)
        var targetNames = listOfNotNull(name)
        var existing = emptyMap<String, Entry>()
        var createsDestination = false
        val problem = try {
            sources = planner.selectSources(step, names) { sourceLocations.add(it) }
            if (step.type == OperationType.CREATE_FOLDER || sources.isNotEmpty()) {
                if (step.type == OperationType.RENAME) {
                    val source = sources.single().entry
                    destination = registry.provider(source.ref).parentOf(source.ref)?.let { ProcedureLocation(it) }
                }
                if (name == null && (step.type == OperationType.COPY || step.type == OperationType.MOVE)) {
                    targetNames = sources.map { it.entry.name }
                }
                val found = destination?.let { inspectProcedureLocation(registry, it) }
                lookup = found
                if (found != null) {
                    if (!found.entry.directory) throw StorageException(StorageError.UNSUPPORTED, "Not a folder")
                    if (found.missing.isNotEmpty()) {
                        if (!step.createDestination) {
                            throw StorageException(StorageError.NOT_FOUND, "Item not found: ${found.missing.first()}")
                        }
                        if (found.throughLink) {
                            throw StorageException(StorageError.UNSUPPORTED, "Cannot create folders through a folder link")
                        }
                        createsDestination = true
                    } else {
                        val unchanged = sources.singleOrNull()?.entry?.ref.takeIf { step.type == OperationType.RENAME }
                        existing = findExisting(found.entry.ref, targetNames, unchanged)
                    }
                }
            }
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            failure.message ?: "Could not preview step"
        }

        val inferredRenameParent = if (step.type == OperationType.RENAME && sources.isEmpty()) {
            sourceLocations.singleOrNull()?.let { source ->
                if (step.sources.single().pattern != null) source
                else source.takeIf { it.children.isNotEmpty() }?.copy(children = source.children.dropLast(1))
            }
        } else null
        val targetFolder = lookup?.location ?: destination ?: inferredRenameParent
        val targets = targetFolder?.let { folder ->
            targetNames.distinct().map { target ->
                existing[target]?.let { ProcedureLocation(it.ref) } ?: folder.copy(children = folder.children + target)
            }.ifEmpty { listOf(folder) }
        }.orEmpty()
        val scopes = sourceLocations + targets
        val affectedBy = changes.entries.filter { (_, earlier) ->
            earlier.any { changed -> scopes.any { scope -> overlap(changed, scope) } }
        }.map { (index, _) -> index }

        val hasAction = step.type == OperationType.CREATE_FOLDER || sources.isNotEmpty()
        if (hasAction || affectedBy.isNotEmpty()) {
            changes[number] = buildList {
                if (step.type in setOf(OperationType.DELETE, OperationType.MOVE, OperationType.RENAME)) {
                    addAll(sources.map { ProcedureLocation(it.entry.ref) })
                    if (affectedBy.isNotEmpty()) addAll(sourceLocations)
                }
                addAll(targets)
                if (createsDestination) {
                    val parent = checkNotNull(lookup)
                    add(parent.location.copy(children = parent.missing.take(1)))
                }
                if (step.conflictPolicy == ConflictPolicy.KEEP_BOTH && existing.isNotEmpty() && targetFolder != null) {
                    add(targetFolder)
                }
            }
        }
        return ProcedureStepPreview(
            sources = sources,
            destination = targetFolder,
            destinationAnchorName = lookup?.entry?.name,
            targetNames = targetNames,
            existingNames = existing.keys,
            createsDestination = createsDestination,
            affectedBy = affectedBy,
            problem = problem,
        )
    }

    private suspend fun findExisting(folder: NodeRef, names: List<String>, unchanged: NodeRef?): Map<String, Entry> {
        val provider = registry.provider(folder)
        val distinct = names.distinct()
        return when (distinct.size) {
            0 -> emptyMap()
            1 -> provider.child(folder, distinct.single())?.takeUnless { it.ref == unchanged }
                ?.let { mapOf(distinct.single() to it) }.orEmpty()
            else -> {
                val children = provider.list(folder, complete = true).fold(linkedMapOf<String, Entry>()) { found, batch ->
                    for (entry in batch) found.putIfAbsent(entry.name, entry)
                    found
                }
                buildMap {
                    for (name in distinct) {
                        currentCoroutineContext().ensureActive()
                        val entry = children[name] ?: children.values.firstOrNull { provider.namesEqual(it.name, name) }
                        if (entry != null) put(name, entry)
                    }
                }
            }
        }
    }

    private suspend fun overlap(first: ProcedureLocation, second: ProcedureLocation): Boolean {
        if (first.ref.provider != second.ref.provider) return false
        val provider = registry.provider(first.ref)
        if (first.ref == second.ref) return first.children.zip(second.children).all { provider.namesEqual(it.first, it.second) }
        return try {
            (first.children.isEmpty() && provider.isDescendant(second.ref, first.ref)) ||
                (second.children.isEmpty() && provider.isDescendant(first.ref, second.ref))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            true
        }
    }
}
