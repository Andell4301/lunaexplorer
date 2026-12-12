package com.lunaexplorer.app.storage.pdfworker

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import com.lunaexplorer.app.storage.PdfEditPasswordRequired
import com.lunaexplorer.app.ui.openPdfWorkerReader
import com.lunaexplorer.app.ui.openPdfWorkerThumbnail
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException

class PdfWorkerService : Service() {
    private val sessions = ConcurrentHashMap.newKeySet<Session>()
    private val executor = Executors.newFixedThreadPool(2)

    private val worker = object : IPdfWorker.Stub() {
        override fun open(kind: Int, source: ParcelFileDescriptor?, password: String?, owner: IBinder,
            failure: Bundle): IPdfWorkerSession? {
            var input: ParcelFileDescriptor? = null
            val backend = try {
                input = source?.workerDescriptor()
                fun active() {
                    if (!owner.isBinderAlive) throw CancellationException("The PDF request was closed.")
                }
                active()
                when (kind) {
                    PDF_READER -> openPdfWorkerReader(requireNotNull(input), ::active)
                    PDF_THUMBNAIL -> openPdfWorkerThumbnail(requireNotNull(input))
                    PDF_EDITOR -> createPdfEditorBackend(requireNotNull(input), password, ::active)
                    PDF_MERGER -> createPdfMergerBackend()
                    PDF_INDEX -> createPdfIndexBackend(input, ::active)
                    PDF_OCR_WRITER -> createPdfOcrWriterBackend(requireNotNull(input), password, ::active)
                    else -> throw IllegalArgumentException("Unknown PDF request.")
                }
            } catch (error: PdfEditPasswordRequired) {
                input?.close()
                val code = if (error.incorrect) PDF_PASSWORD_INCORRECT else PDF_PASSWORD_REQUIRED
                failure.putInt(PDF_ERROR_CODE, code)
                return null
            } catch (error: Throwable) {
                input?.close()
                failure.putString(PDF_ERROR_MESSAGE, pdfWorkerMessage(error))
                return null
            }
            val session = Session(backend, owner)
            sessions.add(session)
            try {
                owner.linkToDeath(session, 0)
            } catch (error: Exception) {
                session.close()
                failure.putString(PDF_ERROR_MESSAGE, "The PDF request was closed.")
                return null
            }
            return session
        }
    }

    override fun onBind(intent: Intent): IBinder = worker

    override fun onDestroy() {
        sessions.forEach { it.close() }
        executor.shutdown()
        super.onDestroy()
    }

    private inner class Session(private val backend: PdfWorkerBackend, private val owner: IBinder) :
        IPdfWorkerSession.Stub(), IBinder.DeathRecipient {
        private val closed = AtomicBoolean()

        override fun request(command: Int, socket: ParcelFileDescriptor, resource: ParcelFileDescriptor?) {
            val workerSocket = socket.workerDescriptor()
            val workerResource = try { resource?.workerDescriptor() }
                catch (error: Exception) { workerSocket.close(); throw error }
            try {
                executor.execute {
                    workerSocket.use { connection ->
                        workerResource.use { attached ->
                            try {
                                synchronized(backend) { answer(command, connection, attached) }
                            } catch (_: Exception) {
                                // A closed socket discards the reply.
                            } catch (_: OutOfMemoryError) {
                                // The client sees an incomplete response.
                            }
                        }
                    }
                }
            } catch (_: RejectedExecutionException) {
                try { workerSocket.close() } finally { workerResource?.close() }
            }
        }

        private fun answer(command: Int, socket: ParcelFileDescriptor, resource: ParcelFileDescriptor?) {
            var nextPoll = 0L
            fun active() {
                if (closed.get() || !owner.isBinderAlive) throw CancellationException("The PDF request was closed.")
                val now = SystemClock.elapsedRealtime()
                if (now >= nextPoll) {
                    nextPoll = now + 30
                    socket.checkPdfPeer()
                }
            }
            val output = socket.pdfOutput()
            val response = try {
                active()
                backend.request(command, socket.pdfInput(::active), ::active, resource)
            } catch (error: Throwable) {
                output.writeBoolean(false)
                output.writePdfString(pdfWorkerMessage(error))
                output.flush()
                return
            }
            output.writeBoolean(true)
            response(output)
            output.flush()
        }

        override fun binderDied() = close()

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            sessions.remove(this)
            runCatching { owner.unlinkToDeath(this, 0) }
            val cleanup = Runnable { synchronized(backend) { runCatching { backend.close() } } }
            try { executor.execute(cleanup) }
            catch (_: RejectedExecutionException) { cleanup.run() }
        }
    }
}

private fun ParcelFileDescriptor.workerDescriptor(): ParcelFileDescriptor =
    if (Binder.getCallingPid() == Process.myPid()) dup() else this

private fun pdfWorkerMessage(error: Throwable): String = when (error) {
    is LinkageError -> "The PDF engine could not start."
    is OutOfMemoryError -> "This PDF is too large to process."
    is IOException, is RuntimeException -> error.message?.take(4096) ?: "The PDF request failed."
    else -> "The PDF request failed."
}
