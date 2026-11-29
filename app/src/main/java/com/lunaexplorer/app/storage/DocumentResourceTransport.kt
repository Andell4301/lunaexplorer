package com.lunaexplorer.app.storage

import com.lunaexplorer.core.ReadBudget
import com.lunaexplorer.core.ReadBudgetExceeded
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownServiceException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody

internal sealed interface DocumentResourceResult {
    data class Downloaded(val finalUrl: String, val bytes: ByteArray) : DocumentResourceResult
    data class NeedsApproval(val url: String) : DocumentResourceResult
}

internal fun documentHttpUrl(raw: String): HttpUrl? {
    if (raw.any { it.code < 32 || it.code == 127 || it == '\\' } || raw != raw.trim()) return null
    val scheme = raw.indexOf("://")
    if (scheme < 0 || raw.substring(0, scheme).lowercase() !in setOf("http", "https")) return null
    val authority = raw.substring(scheme + 3).takeWhile { it != '/' && it != '?' && it != '#' }
    if (authority.isEmpty() || '@' in authority) return null
    return raw.toHttpUrlOrNull()?.newBuilder()?.fragment(null)?.build()
}

internal class DocumentResourceTransport(totalBytes: Long = 24L * 1024 * 1024, private val resourceBytes: Int = 8 * 1024 * 1024) {
    private val budget = ReadBudget(totalBytes)
    private val mutex = Mutex()
    private val redirects = HashMap<String, String>()
    private var requests = 0

    suspend fun fetch(url: String, approved: Set<String>): DocumentResourceResult = mutex.withLock {
        var target = documentHttpUrl(url) ?: throw IOException("Unsupported external resource address.")
        val visited = HashSet<String>()
        repeat(9) {
            currentCoroutineContext().ensureActive()
            val address = target.toString()
            if (address !in approved) return DocumentResourceResult.NeedsApproval(address)
            if (!visited.add(address)) throw IOException("Too many external resource redirects.")
            val cached = redirects[address]
            if (cached != null) {
                target = checkNotNull(documentHttpUrl(cached))
                return@repeat
            }
            if (budget.remaining == 0L) throw ResourceTooLarge()
            if (++requests > 128) throw IOException("Too many external resource requests.")
            when (val result = request(target)) {
                is DocumentResourceResult.Downloaded -> return result
                is DocumentResourceResult.NeedsApproval -> {
                    redirects[address] = result.url
                    target = checkNotNull(documentHttpUrl(result.url))
                }
            }
        }
        throw IOException("Too many external resource redirects.")
    }

    private suspend fun request(url: HttpUrl): DocumentResourceResult = suspendCancellableCoroutine { continuation ->
        val request = Request.Builder().url(url).header("Accept-Encoding", "identity")
            .tag(AtomicBoolean::class.java, AtomicBoolean()).build()
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                val reason = when {
                    e is UnknownServiceException && e.message.orEmpty().contains("not permitted by network security policy") ->
                        "Android blocks unencrypted connections to this server."
                    e is SSLException -> "External resource TLS connection failed."
                    e is SocketTimeoutException -> "External resource request timed out."
                    else -> "Could not connect to external resource."
                }
                continuation.resumeWithException(IOException(reason))
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val result = when {
                        response.code in setOf(301, 302, 303, 307, 308) -> {
                            val next = response.header("Location")?.let { redirectUrl(url, it) }
                                ?: throw IOException("Unsupported external resource redirect.")
                            call.cancel()
                            DocumentResourceResult.NeedsApproval(next.toString())
                        }
                        !response.isSuccessful -> throw IOException("External resource returned HTTP ${response.code}.")
                        else -> {
                            val body = response.body ?: throw IOException("Empty external resource response.")
                            val bytes = readBody(body)
                            DocumentResourceResult.Downloaded(url.toString(), bytes)
                        }
                    }
                    continuation.resume(result)
                } catch (failure: IOException) {
                    call.cancel()
                    continuation.resumeWithException(failure)
                } finally { response.close() }
            }
        })
    }

    private fun readBody(body: ResponseBody): ByteArray {
        val length = body.contentLength()
        if (length > minOf(resourceBytes.toLong(), budget.remaining)) throw ResourceTooLarge()
        val input = body.byteStream()
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        try {
            while (output.size().toLong() != length) {
                val remaining = resourceBytes - output.size()
                val count = budget.read(minOf(remaining.coerceAtLeast(1), buffer.size)) { input.read(buffer, 0, it) }
                if (count < 0) {
                    if (length >= 0) throw IOException("Incomplete external resource.")
                    break
                }
                if (count > remaining) throw ResourceTooLarge()
                output.write(buffer, 0, count)
            }
        } catch (_: ReadBudgetExceeded) {
            throw ResourceTooLarge()
        } catch (failure: ResourceTooLarge) {
            throw failure
        } catch (_: IOException) {
            throw IOException("Could not read external resource.")
        }
        return output.toByteArray()
    }

    private fun redirectUrl(base: HttpUrl, location: String): HttpUrl? {
        if (location.isBlank() || location != location.trim() || location.any { it.code < 32 || it.code == 127 || it == '\\' }) return null
        return when {
            location.startsWith("//") -> documentHttpUrl("${base.scheme}:$location")
            URI_SCHEME.containsMatchIn(location) -> documentHttpUrl(location)
            else -> base.resolve(location)?.toString()?.let(::documentHttpUrl)
        }
    }

    private class ResourceTooLarge : IOException("External content is too large to preview.")

    private companion object {
        val URI_SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
        val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .callTimeout(20, TimeUnit.SECONDS)
            .addNetworkInterceptor { chain ->
                // OkHttp can repeat a GET on HTTP 503 even with connection retries disabled.
                val sent = checkNotNull(chain.request().tag(AtomicBoolean::class.java))
                if (sent.getAndSet(true)) throw IOException("External resource request was already sent.")
                chain.proceed(chain.request())
            }.build()
    }
}
