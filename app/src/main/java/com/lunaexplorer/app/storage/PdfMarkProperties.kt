package com.lunaexplorer.app.storage

import com.artifex.mupdf.fitz.PDFAnnotation
import com.artifex.mupdf.fitz.PDFDocument
import com.artifex.mupdf.fitz.PDFObject
import com.artifex.mupdf.fitz.PDFPage
import com.artifex.mupdf.fitz.Point

private const val lunaLockKey = "LunaLocked"
private const val lunaGroupKey = "LunaGroup"
private val lockFlags = PDFAnnotation.IS_LOCKED or PDFAnnotation.IS_LOCKED_CONTENTS

internal fun PDFAnnotation.lunaLocked(): Boolean = flags and lockFlags != 0 && `object`.usePdfObject { dictionary ->
    dictionary.get(lunaLockKey).usePdfObject { it.asBoolean() }
}

internal fun PDFAnnotation.lunaGroup(): String? = `object`.usePdfObject { dictionary ->
    dictionary.get(lunaGroupKey).usePdfObject { it.asString()?.takeIf(::validGroupId) }
}

internal fun PDFAnnotation.pdfExternallyLocked(): Boolean = flags and PDFAnnotation.IS_READ_ONLY != 0 ||
    flags and lockFlags != 0 && !lunaLocked() || type == PDFAnnotation.TYPE_FREE_TEXT && `object`.usePdfObject { dictionary ->
        dictionary.get("RC").usePdfObject { !it.isNull }
    }

internal fun PDFAnnotation.freeTextSizeForRefit(pageRotation: Int): Float? {
    if (intent != PDFAnnotation.IT_DEFAULT || !hasDefaultAppearance()) return null
    val rotation = `object`.usePdfObject { dictionary ->
        dictionary.get("Rotate").usePdfObject { Math.floorMod(it.asInteger(), 360) }
    }
    if (rotation != pageRotation) return null
    val size = defaultAppearance?.size ?: return null
    return size.takeIf(Float::isFinite)?.let { if (it > 0f) it else 12f }
}

internal fun PDFAnnotation.setLunaMarkLock(locked: Boolean) = `object`.usePdfObject { dictionary ->
    // Change only the lock flags so the existing appearance survives locking.
    val current = dictionary.get("F").usePdfObject { it.asInteger() }
    if (locked) {
        dictionary.put("F", current or lockFlags)
        dictionary.put(lunaLockKey, true)
    } else if (lunaLocked()) {
        dictionary.put("F", current and lockFlags.inv())
        dictionary.delete(lunaLockKey)
    }
}

internal fun PDFAnnotation.setLunaMarkGroup(group: String?) = `object`.usePdfObject { dictionary ->
    if (group == null) dictionary.delete(lunaGroupKey)
    else {
        require(validGroupId(group)) { "Invalid PDF annotation group." }
        dictionary.put(lunaGroupKey, group)
    }
}

internal fun PDFPage.moveMark(document: PDFDocument, annotation: PDFAnnotation, move: PdfEditPoint, checkActive: () -> Unit) {
    require(move.x in -1f..1f && move.y in -1f..1f) { "Invalid PDF annotation position." }
    if (move.x == 0f && move.y == 0f) return
    val crop = bounds
    val distance = Point(move.x * (crop.x1 - crop.x0), move.y * (crop.y1 - crop.y0))
    val previous = annotation.bounds
    require(previous.x1 + distance.x > crop.x0 && previous.x0 + distance.x < crop.x1 &&
        previous.y1 + distance.y > crop.y0 && previous.y0 + distance.y < crop.y1) { "The annotation is outside the page." }
    val inverse = transform.invert()
    val origin = Point(0f, 0f).transform(inverse)
    val destination = distance.transform(inverse)
    val offset = Point(destination.x - origin.x, destination.y - origin.y)

    fun PDFObject.moveCoordinates(key: String) = get(key).usePdfObject { old ->
        if (!old.isNull) document.newArray().usePdfObject { moved ->
            old.copyTranslatedCoordinates(moved, offset, checkActive)
            put(key, moved)
        }
    }
    // Move both the placement rectangle and the annotation's absolute coordinates without rebuilding its appearance.
    annotation.`object`.usePdfObject { dictionary ->
        for (key in listOf("Rect", "L", "CL", "QuadPoints")) dictionary.moveCoordinates(key)
        dictionary.get("InkList").usePdfObject { ink ->
            if (!ink.isNull) document.newArray().usePdfObject { moved ->
                require(ink.isArray) { "Invalid PDF annotation coordinates." }
                for (stroke in ink) stroke.usePdfObject { coordinates ->
                    document.newArray().usePdfObject { line ->
                        coordinates.copyTranslatedCoordinates(line, offset, checkActive)
                        moved.appendPdfObject(line)
                    }
                }
                dictionary.put("InkList", moved)
            }
        }
        dictionary.get("Popup").usePdfObject { popup ->
            if (popup.isDictionary) popup.moveCoordinates("Rect")
        }
    }
}

private fun validGroupId(value: String): Boolean = value.length in 1..64 &&
    value.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }

private fun PDFObject.copyTranslatedCoordinates(target: PDFObject, offset: Point, checkActive: () -> Unit) {
    require(isArray && size() % 2 == 0) { "Invalid PDF annotation coordinates." }
    for (i in 0 until size()) {
        checkActive()
        val value = get(i).usePdfObject { coordinate ->
            require(coordinate.isNumber) { "Invalid PDF annotation coordinates." }
            coordinate.asFloat() + if (i % 2 == 0) offset.x else offset.y
        }
        require(value.isFinite()) { "Invalid PDF annotation coordinates." }
        target.push(value)
    }
}
