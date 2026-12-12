package com.lunaexplorer.app.storage.pdfworker

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import com.lunaexplorer.app.storage.PdfEditPasswordRequired
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal suspend fun openPdfWorker(context: Context, kind: Int, source: ParcelFileDescriptor? = null,
    password: String? = null): PdfWorkerConnection {
    val binding = PdfWorkerBinding(context.applicationContext)
    var opened: PdfWorkerConnection? = null
    var delivered = false
    try {
        return source.use { input ->
            binding.bind()
            val worker = withTimeoutOrNull(15_000) { binding.service.await() }
                ?: throw IOException("The PDF process could not start.")
            withContext(Dispatchers.IO) {
                val owner = Binder()
                val failure = Bundle()
                val remote = try {
                    worker.open(kind, input, password, owner, failure)
                } catch (error: RemoteException) {
                    throw IOException("The PDF process stopped.", error)
                }
                if (remote == null) {
                    when (failure.getInt(PDF_ERROR_CODE)) {
                        PDF_PASSWORD_REQUIRED -> throw PdfEditPasswordRequired(false)
                        PDF_PASSWORD_INCORRECT -> throw PdfEditPasswordRequired(true)
                        else -> throw IOException(failure.getString(PDF_ERROR_MESSAGE) ?: "This PDF could not be opened.")
                    }
                }
                PdfWorkerConnection(binding, remote, owner).also {
                    opened = it
                    ensureActive()
                }
            }
        }.also { delivered = true }
    } finally {
        if (!delivered) opened?.close() ?: binding.close()
    }
}

internal class PdfWorkerConnection internal constructor(
    private val binding: PdfWorkerBinding,
    private val session: IPdfWorkerSession,
    @Suppress("unused") private val owner: IBinder,
) : Closeable {
    private val closed = AtomicBoolean()

    @Synchronized
    fun <T> call(command: Int, resource: ParcelFileDescriptor? = null, checkActive: () -> Unit = {},
        write: (DataOutputStream) -> Unit = {}, read: (DataInputStream) -> T): T {
        fun active() {
            checkActive()
            check(!closed.get()) { "The PDF has been closed." }
        }
        active()
        val (client, worker) = ParcelFileDescriptor.createSocketPair()
        return client.use { socket ->
            try {
                worker.use { session.request(command, it, resource) }
                val output = socket.pdfOutput()
                write(output)
                output.flush()
                val input = socket.pdfInput(::active)
                if (!input.readBoolean()) throw IOException(input.readPdfString())
                read(input)
            } catch (error: RemoteException) {
                throw IOException("The PDF process stopped.", error)
            } catch (error: EOFException) {
                val message = if (session.asBinder().isBinderAlive) "The PDF request did not finish." else "The PDF process stopped."
                throw IOException(message, error)
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try { session.close() }
        catch (_: RemoteException) { }
        finally { binding.close() }
    }
}

internal class PdfWorkerBinding(private val context: Context) : ServiceConnection, Closeable {
    val service = CompletableDeferred<IPdfWorker>()
    private var bound = false

    fun bind() {
        bound = context.bindService(Intent(context, PdfWorkerService::class.java), this, Context.BIND_AUTO_CREATE)
        if (!bound) throw IOException("The PDF process could not start.")
    }

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        service.complete(IPdfWorker.Stub.asInterface(binder))
    }

    override fun onServiceDisconnected(name: ComponentName) {
        service.completeExceptionally(IOException("The PDF process stopped."))
    }

    override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)

    override fun onNullBinding(name: ComponentName) {
        service.completeExceptionally(IOException("The PDF process could not start."))
    }

    override fun close() {
        if (bound) {
            context.unbindService(this)
            bound = false
        }
    }
}
