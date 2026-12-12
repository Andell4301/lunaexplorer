package com.lunaexplorer.core

data class StoredFileVersion(val entry: Entry, val storedAt: Long, val current: Boolean)

data class FileVersionHistory(
    val file: NodeRef,
    val versions: List<StoredFileVersion>,
    val current: Entry?,
    val hidden: Boolean,
    val canRestore: Boolean,
)

interface HiddenVersionCursor

data class HiddenVersionFile(val ref: NodeRef, val relativePath: String, val hiddenAt: Long)

data class HiddenVersionPage(val files: List<HiddenVersionFile>, val next: HiddenVersionCursor?)

interface StorageVersionHistory {
    fun supportsVersionHistory(ref: NodeRef, directory: Boolean): Boolean
    suspend fun versionHistory(ref: NodeRef): FileVersionHistory
    suspend fun hiddenVersionFiles(folder: NodeRef, cursor: HiddenVersionCursor?): HiddenVersionPage
    fun restoreVersion(history: FileVersionHistory, version: StoredFileVersion): OperationRequest
}
