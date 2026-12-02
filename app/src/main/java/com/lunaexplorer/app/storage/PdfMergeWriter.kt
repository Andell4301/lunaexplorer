package com.lunaexplorer.app.storage

import android.os.ParcelFileDescriptor
import com.artifex.mupdf.fitz.PDFAnnotation
import com.artifex.mupdf.fitz.PDFDocument
import com.artifex.mupdf.fitz.SeekableStream
import java.io.Closeable

internal class PdfMergeWriter(private val checkActive: () -> Unit) : Closeable {
    private var merged: PDFDocument? = null
    private var pages = 0
    private var closed = false

    fun append(source: ParcelFileDescriptor) {
        source.use { descriptor ->
            check(!closed)
            checkActive()
            val pdf = try {
                openEditablePdf(PdfEditInput(descriptor, checkActive), null, checkActive)
            } catch (error: PdfEditPasswordRequired) {
                throw IllegalArgumentException("Encrypted PDFs cannot be merged.", error)
            }
            try {
                require(pdf.isUnencryptedPDF) { "Encrypted PDFs cannot be merged." }
                val access = PdfEditingAccess.inspect(pdf, checkActive)
                require(access.reason == null && access.assemble) { access.reason ?: "This PDF restricts page organization." }
                val count = pdf.countPages()
                require(count > 0) { "This PDF has no pages." }
                repeat(count) { page ->
                    checkActive()
                    pdf.withPdfPage(page) { content ->
                        val annotations = content.annotations.orEmpty()
                        try {
                            require(annotations.none { it.type == PDFAnnotation.TYPE_REDACT }) {
                                "Apply pending redactions before merging this PDF."
                            }
                        } finally { annotations.forEach(PDFAnnotation::destroy) }
                    }
                }
                pdf.bake(true, true)
                checkActive()
                check(!pdf.hasAcroForm()) { "This PDF’s form fields could not be flattened." }
                require(!pdf.wasRepaired()) { "This PDF required repair and can only be viewed." }
                val output = merged ?: PDFDocument().also { merged = it }
                val graft = output.newPDFGraftMap()
                try {
                    repeat(count) { page ->
                        checkActive()
                        pdf.withPdfPage(page) { content ->
                            val annotations = content.annotations.orEmpty()
                            try { check(annotations.isEmpty()) { "This PDF’s annotations could not be flattened." } }
                            finally { annotations.forEach(PDFAnnotation::destroy) }
                        }
                        graft.graftPage(-1, pdf, page)
                        pages++
                    }
                } finally { graft.destroy() }
            } finally { pdf.destroy() }
        }
    }

    fun writeTo(target: PdfEditOutput) {
        val document = checkNotNull(merged)
        target.checkActive = checkActive
        try {
            checkActive()
            target.seek(0L, SeekableStream.SEEK_SET)
            target.truncate()
            document.save(target, "compress,garbage=compact")
            target.seek(0L, SeekableStream.SEEK_SET)
            val saved = openEditablePdf(target, null, checkActive)
            try {
                check(saved.countPages() == pages && !saved.wasRepaired()) { "The merged PDF could not be verified." }
                checkActive()
            } finally { saved.destroy() }
        } finally { target.checkActive = {} }
    }

    override fun close() {
        closed = true
        val document = merged
        merged = null
        document?.destroy()
    }
}
