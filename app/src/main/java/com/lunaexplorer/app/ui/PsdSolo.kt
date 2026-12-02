package com.lunaexplorer.app.ui

import com.lunaexplorer.core.PsdLayer

internal class PsdSolo(private val layers: List<PsdLayer>, private val visibilityIds: Set<Int>) {
    private val byId = layers.associateBy(PsdLayer::id)

    fun isolate(id: Int): List<PsdLayer>? {
        if (id !in visibilityIds) return null
        val path = generateSequence(byId[id]) { it.parentId?.let(byId::get) }.map(PsdLayer::id).toSet()
        if (path.isEmpty()) return null
        return layers.map { layer ->
            val visible = when {
                layer.id in path -> true
                layer.parentId == id -> layer.visible
                layer.parentId == null || layer.parentId in path -> false
                else -> layer.visible
            }
            if (visible == layer.visible) layer
            else if (layer.id in visibilityIds) layer.copy(visible = visible)
            else return null
        }
    }
}
