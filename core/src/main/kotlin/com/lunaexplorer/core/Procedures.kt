package com.lunaexplorer.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

@Serializable
data class ProcedureLocation(val ref: NodeRef, val children: List<String> = emptyList())

private val procedurePlaceholder = Regex("\\{\\{(date|time|datetime)\\}\\}|\\{(date|time|datetime)\\}")

fun containsProcedurePlaceholder(value: String): Boolean = procedurePlaceholder.containsMatchIn(value)

fun escapeProcedurePlaceholders(value: String): String = procedurePlaceholder.replace(value) { "{${it.value}}" }

class ProcedureNames(time: LocalDateTime = LocalDateTime.now()) {
    private val values = mapOf(
        "date" to time.format(DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT)),
        "time" to time.format(DateTimeFormatter.ofPattern("HH-mm-ss", Locale.ROOT)),
        "datetime" to time.format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss", Locale.ROOT)),
    )

    fun expand(value: String): String = procedurePlaceholder.replace(value) { match ->
        match.groups[1]?.let { "{${it.value}}" } ?: values.getValue(match.groupValues[2])
    }
}

enum class ProcedureEntryKind { FILES, FOLDERS, ALL }
enum class ProcedureControl { STOP }
enum class ProcedureConditionTest { SUCCEEDED, FAILED, SKIPPED, HAS_OUTPUT, NO_OUTPUT }
enum class ProcedureConditionMatch { ALL, ANY }
enum class ProcedureFailurePolicy { STOP, CONTINUE }
enum class ProcedureStepStatus { SUCCEEDED, FAILED, SKIPPED }
enum class ProcedureTagChange(val label: String) { ADD("Add tag"), REMOVE("Remove tag") }
enum class ProcedureTagTarget { ORIGINALS, COPIES }

@Serializable
data class ProcedureTagAction(
    val change: ProcedureTagChange,
    val tag: String,
    val copyStepId: String? = null,
    val target: ProcedureTagTarget = ProcedureTagTarget.ORIGINALS,
)

interface ProcedureTags {
    suspend fun tagged(tag: String): Set<NodeRef>
    suspend fun change(refs: List<NodeRef>, tag: String, add: Boolean)
}

internal data class ProcedureCopyReference(
    val ref: NodeRef,
    val expected: ExpectedOperationSource?,
    val ancestors: Set<NodeRef>,
    val step: Int,
)

internal fun changedProcedureCopy(): Nothing =
    throw StorageException(StorageError.CONFLICT, "A copied item changed before its tags could be updated")

@Serializable
data class ProcedureCondition(val stepId: String, val test: ProcedureConditionTest)

data class ProcedureStepResult(
    val stepId: String,
    val status: ProcedureStepStatus,
    val outputCount: Int = 0,
)

@Serializable
data class ProcedureSource(
    val location: ProcedureLocation,
    val pattern: String? = null,
    val recursive: Boolean = false,
    val kind: ProcedureEntryKind = ProcedureEntryKind.FILES,
    val tag: String? = null,
)

@Serializable
data class ProcedureStep(
    val type: OperationType = OperationType.COPY,
    val sources: List<ProcedureSource> = emptyList(),
    val destination: ProcedureLocation? = null,
    val name: String? = null,
    val conflictPolicy: ConflictPolicy = ConflictPolicy.ASK,
    val archive: ArchiveSpec? = null,
    val keepVersions: Boolean = false,
    val id: String = UUID.randomUUID().toString(),
    val label: String = "",
    val control: ProcedureControl? = null,
    val createDestination: Boolean = false,
    val conditions: List<ProcedureCondition> = emptyList(),
    val conditionMatch: ProcedureConditionMatch = ProcedureConditionMatch.ALL,
    val onFailure: ProcedureFailurePolicy = ProcedureFailurePolicy.STOP,
    val ignoreMissingSources: Boolean = false,
    val tagAction: ProcedureTagAction? = null,
    val copyChanges: ProcedureCopyChanges? = null,
) {
    val isCopyAction get() = type == OperationType.COPY && control == null && tagAction == null

    fun validate() {
        require(id.isNotEmpty()) { "A step ID is required" }
        require(destination?.ref?.isVaultEntry != true && sources.none { it.location.ref.isVaultEntry }) {
            "Vault locations belong to an unlocked session and cannot be saved in a procedure"
        }
        sources.forEach { source ->
            require(source.pattern == null || source.pattern.isNotEmpty()) { "A pattern is required" }
            require(source.tag == null || source.tag.isNotBlank()) { "Enter a tag" }
            require(source.location.children.all(::validProcedureChild)) { "Invalid child name" }
        }
        require(destination?.children?.all(::validProcedureChild) != false) { "Invalid child name" }
        if (control == ProcedureControl.STOP) {
            require(sources.isEmpty() && destination == null && name == null && archive == null &&
                !createDestination && !keepVersions && !ignoreMissingSources && tagAction == null && copyChanges == null) {
                "Stop does not accept file options"
            }
            return
        }
        if (copyChanges != null) {
            val source = sources.singleOrNull()
            require(source != null && source.pattern == null && source.tag == null && !source.recursive && destination != null) {
                "Choose a source folder and a destination folder"
            }
            require(type == OperationType.COPY && tagAction == null && name == null && archive == null &&
                !createDestination && !keepVersions && !ignoreMissingSources && conflictPolicy == ConflictPolicy.ASK) {
                "Copy changes compares two existing folders"
            }
            copyChanges.validate()
            return
        }
        if (tagAction != null) {
            require(tagAction.tag.isNotBlank()) { "Enter a tag" }
            require(type == OperationType.COPY && destination == null && name == null && archive == null &&
                !createDestination && !keepVersions) { "Tag actions do not accept file operation options" }
            if (tagAction.copyStepId == null) {
                require(sources.isNotEmpty()) { "Select at least one source" }
            } else {
                require(sources.isEmpty() && !ignoreMissingSources) { "Select either sources or a Copy step" }
            }
            return
        }
        require(type != OperationType.PROCEDURE) { "Procedures cannot contain procedures" }
        require(!createDestination || type in setOf(OperationType.COPY, OperationType.MOVE,
            OperationType.CREATE_FOLDER, OperationType.CREATE_ARCHIVE, OperationType.EXTRACT_ARCHIVE)) {
            "This action does not use a destination folder"
        }
        if (type == OperationType.CREATE_FOLDER) {
            require(sources.isEmpty()) { "Create folder does not accept sources" }
        } else {
            require(sources.isNotEmpty()) { "Select at least one source" }
        }
        if (type in setOf(OperationType.COPY, OperationType.MOVE, OperationType.CREATE_FOLDER,
                OperationType.CREATE_ARCHIVE, OperationType.EXTRACT_ARCHIVE)) {
            requireNotNull(destination) { "A destination folder is required" }
        }
        if (type in setOf(OperationType.RENAME, OperationType.CREATE_FOLDER, OperationType.CREATE_ARCHIVE)) {
            requireNotNull(name) { "A name is required" }
        }
        name?.let(::validateName)
        if (type == OperationType.RENAME || type == OperationType.EXTRACT_ARCHIVE) {
            require(sources.size == 1) { "Select exactly one source" }
        }
        require(archive?.needsPassword != true && (archive == null || archive.encryption == ZipEncryption.NONE)) {
            "Stored procedures cannot use archive passwords"
        }
        if (type == OperationType.CREATE_ARCHIVE) {
            requireNotNull(archive) { "Archive options are required" }
            require(archive.format.creatable) { "This archive format cannot be created" }
        }
    }
}

private fun validProcedureChild(name: String): Boolean =
    name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\u0000' !in name

fun validateProcedureSteps(steps: List<ProcedureStep>) {
    require(steps.isNotEmpty()) { "Add an action" }
    val previous = mutableMapOf<String, ProcedureStep>()
    for (step in steps) {
        step.validate()
        require(step.id !in previous) { "Step IDs must be unique" }
        require(step.conditions.all { it.stepId in previous }) { "Conditions must refer to an earlier step" }
        step.tagAction?.copyStepId?.let {
            require(previous[it]?.isCopyAction == true) { "Choose an earlier Copy step" }
        }
        previous[step.id] = step
    }
}

fun ProcedureStep.conditionsMet(results: List<ProcedureStepResult>): Boolean {
    if (conditions.isEmpty()) return true
    val byId = results.associateBy { it.stepId }
    fun matches(condition: ProcedureCondition): Boolean {
        val result = byId[condition.stepId] ?: return false
        return when (condition.test) {
            ProcedureConditionTest.SUCCEEDED -> result.status == ProcedureStepStatus.SUCCEEDED
            ProcedureConditionTest.FAILED -> result.status == ProcedureStepStatus.FAILED
            ProcedureConditionTest.SKIPPED -> result.status == ProcedureStepStatus.SKIPPED
            ProcedureConditionTest.HAS_OUTPUT -> result.status != ProcedureStepStatus.SKIPPED && result.outputCount > 0
            ProcedureConditionTest.NO_OUTPUT -> result.status != ProcedureStepStatus.SKIPPED && result.outputCount == 0
        }
    }
    return when (conditionMatch) {
        ProcedureConditionMatch.ALL -> conditions.all(::matches)
        ProcedureConditionMatch.ANY -> conditions.any(::matches)
    }
}

class ProcedurePlanner(
    private val registry: ProviderRegistry,
    private val tags: ProcedureTags? = null,
    private val copyHistory: CopyChangesHistory? = null,
) {
    private val copyChanges = CopyChangesPlanner(registry, copyHistory)

    suspend fun plan(
        step: ProcedureStep,
        names: ProcedureNames = ProcedureNames(),
        createFolder: (suspend (OperationRequest) -> OperationResult)? = null,
    ): List<OperationRequest> {
        currentCoroutineContext().ensureActive()
        step.validate()
        if (step.control == ProcedureControl.STOP || step.tagAction != null) return emptyList()
        if (step.copyChanges != null) {
            val scope = copyChangesScope(step, names, "")
            val backup = planCopyChanges(step, scope)
            backup.conflicts.firstOrNull()?.let { throw StorageException(StorageError.CONFLICT, it.message.orEmpty()) }
            return listOfNotNull(backup.request)
        }
        val sources = selectSources(step, names).map { it.entry.ref }
        if (step.type != OperationType.CREATE_FOLDER && sources.isEmpty()) return emptyList()
        val destination = step.destination?.let { location ->
            resolveDestination(location.expand(names), step.createDestination, createFolder).ref
        } ?: if (step.type == OperationType.RENAME) {
            registry.provider(sources.single()).parentOf(sources.single())
        } else null
        return listOf(OperationRequest(
            type = step.type,
            sources = sources,
            destination = destination,
            name = step.name?.let(names::expand),
            conflictPolicy = step.conflictPolicy,
            archive = step.archive,
            keepVersions = step.keepVersions,
        ))
    }

    internal suspend fun copyChangesScope(step: ProcedureStep, names: ProcedureNames, procedureId: String): CopyChangesScope {
        suspend fun folder(place: ProcedureLocation): NodeRef {
            val found = inspectProcedureLocation(registry, place.expand(names))
            found.missing.firstOrNull()?.let { throw StorageException(StorageError.NOT_FOUND, "Item not found: $it") }
            require(!found.throughLink && found.entry.directory) { "Choose a folder without links" }
            return found.entry.ref
        }
        return CopyChangesScope(procedureId, step.id, folder(step.sources.single().location),
            folder(checkNotNull(step.destination)))
    }

    internal suspend fun planCopyChanges(step: ProcedureStep, scope: CopyChangesScope, previewOnly: Boolean = false) =
        copyChanges.plan(step, scope, previewOnly)

    internal suspend fun rememberCopies(scope: CopyChangesScope, records: List<ComparedCopy>) {
        if (records.isNotEmpty()) copyHistory?.rememberCopies(scope, records)
    }

    internal suspend fun selectSources(
        step: ProcedureStep,
        names: ProcedureNames,
        onLocation: ((ProcedureLocation) -> Unit)? = null,
    ): List<ProcedureMatch> {
        val selected = linkedMapOf<NodeRef, ProcedureMatch>()
        val tagMatches = mutableMapOf<String, Set<NodeRef>>()
        for (source in step.sources) {
            currentCoroutineContext().ensureActive()
            val expanded = source.copy(location = source.location.expand(names), pattern = source.pattern?.let(names::expand))
            val tagged = source.tag?.let { tag -> tagMatches.getOrPut(tag) { tagStore().tagged(tag) } }
            for (match in select(expanded, step.ignoreMissingSources, tagged, step.tagAction != null, onLocation)) {
                selected[match.entry.ref] = match
            }
        }
        if (selected.isNotEmpty() && (step.type == OperationType.RENAME || step.type == OperationType.EXTRACT_ARCHIVE)) {
            require(selected.size == 1) { "Select exactly one item" }
        }
        return if (step.tagAction == null && step.type in setOf(OperationType.COPY, OperationType.MOVE,
                OperationType.DELETE, OperationType.CREATE_ARCHIVE)) {
            withoutDescendants(selected.values.toList())
        } else selected.values.toList()
    }

    internal suspend fun copyReferences(items: List<ItemOutcome>, target: ProcedureTagTarget, step: Int): List<ProcedureCopyReference> {
        val refs = items.mapNotNull { if (target == ProcedureTagTarget.ORIGINALS) it.source else it.destination }.distinct()
        val parents = mutableMapOf<NodeRef, NodeRef?>()
        return refs.map { ref ->
            currentCoroutineContext().ensureActive()
            try {
                val provider = registry.provider(ref)
                val expected = ExpectedOperationSource(provider.stat(ref))
                val ancestors = mutableSetOf<NodeRef>()
                var child = ref
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val parent = if (child in parents) parents[child] else provider.parentOf(child).also { parents[child] = it }
                    if (parent == null || !ancestors.add(parent)) break
                    child = parent
                }
                ProcedureCopyReference(ref, expected, ancestors, step)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                ProcedureCopyReference(ref, null, emptySet(), step)
            }
        }
    }

    internal suspend fun changeTag(step: ProcedureStep, names: ProcedureNames, copies: List<ProcedureCopyReference>): List<ItemOutcome> {
        val action = checkNotNull(step.tagAction)
        val refs = if (action.copyStepId == null) {
            selectSources(step, names).map { it.entry.ref }
        } else {
            copies.map { copy ->
                currentCoroutineContext().ensureActive()
                val expected = copy.expected ?: changedProcedureCopy()
                val current = registry.provider(copy.ref).stat(copy.ref)
                if (!expected.matches(current)) changedProcedureCopy()
                current.ref
            }.distinct()
        }
        if (refs.isEmpty()) return emptyList()
        tagStore().change(refs, action.tag, action.change == ProcedureTagChange.ADD)
        return refs.map { ItemOutcome(it, status = ItemStatus.SUCCESS, message = action.change.label) }
    }

    private fun tagStore(): ProcedureTags = checkNotNull(tags) { "File tags are unavailable" }

    private suspend fun resolveDestination(
        location: ProcedureLocation,
        create: Boolean,
        createFolder: (suspend (OperationRequest) -> OperationResult)?,
    ): Entry {
        val found = inspectProcedureLocation(registry, location)
        var entry = found.entry
        var throughLink = found.throughLink
        requireFolder(entry)
        for ((index, name) in found.missing.withIndex()) {
            currentCoroutineContext().ensureActive()
            val provider = registry.provider(entry.ref)
            var child = if (index == 0) null else provider.child(entry.ref, name)
            if (child == null) {
                if (!create) throw StorageException(StorageError.NOT_FOUND, "Item not found: $name")
                if (throughLink) throw StorageException(StorageError.UNSUPPORTED, "Cannot create folders through a folder link")
                val prepare = requireNotNull(createFolder) { "Creating a destination requires the operation queue" }
                val result = prepare(OperationRequest(type = OperationType.CREATE_FOLDER,
                    destination = entry.ref, name = name, conflictPolicy = ConflictPolicy.MERGE))
                currentCoroutineContext().ensureActive()
                if (!result.successful) {
                    val failure = result.outcomes.firstOrNull { it.status != ItemStatus.SUCCESS }
                    throw StorageException(failure?.error ?: StorageError.IO,
                        failure?.message ?: "Could not create destination folder")
                }
                child = provider.child(entry.ref, name)
                    ?: throw StorageException(StorageError.NOT_FOUND, "Created folder not found: $name")
            }
            requireFolder(child)
            entry = child
            throughLink = throughLink || entry.link
        }
        return entry
    }

    private suspend fun select(
        source: ProcedureSource,
        ignoreMissing: Boolean,
        tagged: Set<NodeRef>?,
        includeInsideMatches: Boolean,
        onLocation: ((ProcedureLocation) -> Unit)?,
    ): List<ProcedureMatch> {
        var location = source.location
        val root = try {
            val found = inspectProcedureLocation(registry, location)
            location = found.location
            found.missing.firstOrNull()?.let { throw StorageException(StorageError.NOT_FOUND, "Item not found: $it") }
            found.entry
        } catch (failure: StorageException) {
            currentCoroutineContext().ensureActive()
            if (ignoreMissing && failure.reason == StorageError.NOT_FOUND) return emptyList()
            throw failure
        } finally {
            onLocation?.invoke(location)
        }
        val pattern = source.pattern
        if (pattern == null) {
            if (tagged != null && root.ref !in tagged) return emptyList()
            return listOf(ProcedureMatch(root, if (onLocation == null) emptyList() else source.location.children.dropLast(1)))
        }
        requireFolder(root)
        if (root.link) throw StorageException(StorageError.UNSUPPORTED, "Cannot match files through a folder link")
        if (tagged?.isEmpty() == true) return emptyList()
        val pending = ArrayDeque<Pair<NodeRef, List<String>>>()
        val visited = mutableSetOf<NodeRef>()
        val selected = mutableListOf<ProcedureMatch>()
        val parentNames = if (onLocation == null) emptyList() else source.location.children.ifEmpty { listOf(root.name) }
        pending.addLast(root.ref to parentNames)
        while (pending.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val (folder, parents) = pending.removeFirst()
            if (!visited.add(folder)) throw StorageException(StorageError.IO, "Folder cycle detected")
            registry.provider(folder).list(folder, complete = true).collect { batch ->
                for (entry in batch) {
                    currentCoroutineContext().ensureActive()
                    val kindMatches = when (source.kind) {
                        ProcedureEntryKind.FILES -> !entry.directory
                        ProcedureEntryKind.FOLDERS -> entry.directory
                        ProcedureEntryKind.ALL -> true
                    }
                    val selectedEntry = kindMatches && matchesProcedurePattern(pattern, entry.name) && (tagged == null || entry.ref in tagged)
                    if (selectedEntry) {
                        selected += ProcedureMatch(entry, parents)
                    }
                    if ((!selectedEntry || includeInsideMatches) && source.recursive && entry.directory && !entry.link) {
                        pending.addLast(entry.ref to if (parents.isEmpty()) parents else parents + entry.name)
                    }
                }
            }
        }
        return selected
    }

    private suspend fun withoutDescendants(selected: List<ProcedureMatch>): List<ProcedureMatch> {
        val folders = selected.map { it.entry }.filter { it.directory && !it.link }
        return selected.filter { (entry) ->
            currentCoroutineContext().ensureActive()
            folders.none { folder ->
                entry.ref != folder.ref && entry.ref.provider == folder.ref.provider &&
                    registry.provider(entry.ref).isDescendant(entry.ref, folder.ref)
            }
        }
    }

    private fun requireFolder(entry: Entry) {
        if (!entry.directory) throw StorageException(StorageError.UNSUPPORTED, "Not a folder")
    }

}

internal fun matchesProcedurePattern(pattern: String, name: String): Boolean {
    var patternAt = 0
    var nameAt = 0
    var starAt = -1
    var starEnd = 0
    while (nameAt < name.length) {
        when {
            patternAt < pattern.length && pattern[patternAt] == '*' -> {
                starAt = patternAt++
                starEnd = nameAt
            }
            patternAt < pattern.length && (pattern[patternAt] == '?' || pattern[patternAt] == name[nameAt]) -> {
                patternAt++
                nameAt++
            }
            starAt >= 0 -> {
                patternAt = starAt + 1
                nameAt = ++starEnd
            }
            else -> return false
        }
    }
    while (patternAt < pattern.length && pattern[patternAt] == '*') patternAt++
    return patternAt == pattern.length
}

data class ProcedureMatch(val entry: Entry, val parentNames: List<String>)

internal fun ProcedureLocation.expand(names: ProcedureNames): ProcedureLocation =
    copy(children = children.map(names::expand))

internal data class ProcedureLocationLookup(val entry: Entry, val missing: List<String>, val throughLink: Boolean) {
    val location get() = ProcedureLocation(entry.ref, missing)
}

internal suspend fun inspectProcedureLocation(registry: ProviderRegistry, location: ProcedureLocation): ProcedureLocationLookup {
    var entry = registry.provider(location.ref).stat(location.ref)
    var throughLink = entry.link
    for ((index, name) in location.children.withIndex()) {
        currentCoroutineContext().ensureActive()
        if (!entry.directory) throw StorageException(StorageError.UNSUPPORTED, "Not a folder")
        val child = registry.provider(entry.ref).child(entry.ref, name)
            ?: return ProcedureLocationLookup(entry, location.children.drop(index), throughLink)
        entry = child
        throughLink = throughLink || entry.link
    }
    return ProcedureLocationLookup(entry, emptyList(), throughLink)
}
