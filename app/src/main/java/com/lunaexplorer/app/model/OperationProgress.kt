package com.lunaexplorer.app.model

import java.util.Locale
import kotlin.math.ceil

data class OperationProgress(
    val phase: String,
    val name: String = "",
    val bytes: Long? = null,
    val totalBytes: Long? = null,
    val transferred: Long = 0,
    val bytesPerSecond: Long? = null,
    val completedItems: Int = 0,
    val totalItems: Int = 0,
    val archive: Boolean = false,
    val step: Int = 0,
    val steps: Int = 0,
) {
    private val knownSize = totalBytes?.takeIf { it > 0 && bytes != null && bytes in 0..it }
    private val percentage = when {
        knownSize != null && bytes != null -> bytes * 100.0 / knownSize
        totalItems > 1 -> completedItems.coerceIn(0, totalItems) * 100.0 / totalItems
        else -> null
    }
    val fraction: Float? get() = percentage?.let { (it / 100).toFloat() }
    val percent: Int? get() = percentage?.toInt()
    val batchFraction: Float? get() = if (!archive && totalItems > 1 && knownSize != null)
        completedItems.coerceIn(0, totalItems).toFloat() / totalItems else null
    val secondsLeft: Long? get() {
        if (knownSize == null || bytes == null || bytesPerSecond == null || bytesPerSecond <= 0 || bytes >= knownSize) return null
        return ceil((knownSize - bytes).toDouble() / bytesPerSecond).toLong()
    }

    val position: String get() = listOfNotNull(
        if (step > 0 && steps > 0) "Step $step/$steps" else null,
        when {
            archive && totalItems > 0 -> "$completedItems/$totalItems entries"
            archive && completedItems > 0 -> if (completedItems == 1) "1 entry" else "$completedItems entries"
            totalItems > 1 && knownSize == null -> "$completedItems/$totalItems done"
            totalItems > 1 -> "Item ${(completedItems + 1).coerceAtMost(totalItems)}/$totalItems"
            else -> null
        },
    ).joinToString(" · ")

    val volume: String? get() = when {
        knownSize != null && bytes != null -> "${formatByteCount(bytes)} / ${formatByteCount(knownSize)}"
        bytes != null && bytes > 0 -> formatByteCount(bytes)
        transferred > 0 -> "${formatByteCount(transferred)} processed"
        else -> null
    }
    val speed: String? get() = bytesPerSecond?.let { "${formatByteCount(it)}/s" }
    val remaining: String? get() = secondsLeft?.let {
        when {
            it < 60 -> "~${it}s left"
            it < 3600 -> "~${it / 60}m ${it % 60}s left"
            else -> "~${it / 3600}h ${it / 60 % 60}m left"
        }
    }
    val metrics: String get() = listOfNotNull(volume, speed, remaining).joinToString(" · ")
    val heading: String get() = listOf(phase, position).filter(String::isNotEmpty).joinToString(" · ")
}

internal fun formatByteCount(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = arrayOf("KiB", "MiB", "GiB", "TiB", "PiB", "EiB")
    var value = bytes.toDouble() / 1024.0
    var index = 0
    while (value >= 1024 && index < units.lastIndex) { value /= 1024; index++ }
    return String.format(Locale.getDefault(), if (value >= 10) "%.0f %s" else "%.1f %s", value, units[index])
}
