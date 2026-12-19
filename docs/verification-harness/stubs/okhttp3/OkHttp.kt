package okhttp3

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okio.BufferedSource

/*
 * HARNESS-ONLY stand-in for the OkHttp 4.x API surface used by this project.
 * It performs REAL HTTP through java.net.HttpURLConnection so the same unit tests that run against
 * real OkHttp in Gradle/CI can also run in this sandbox against a local JDK HttpServer.
 * Semantics mirrored from OkHttp: Call.cancel() unblocks execute()/reads with IOException("Canceled"),
 * Request.Builder.url() throws IllegalArgumentException for non-http(s) URLs, header values are validated.
 */

class MediaType private constructor(private val raw: String) {
    override fun toString() = raw
    companion object {
        @JvmStatic
        fun String.toMediaType(): MediaType = MediaType(this)
    }
}

abstract class RequestBody {
    abstract fun contentType(): MediaType?
    abstract fun bytes(): ByteArray

    companion object {
        @JvmStatic
        fun String.toRequestBody(contentType: MediaType? = null): RequestBody {
            val data = this.toByteArray(Charsets.UTF_8)
            return object : RequestBody() {
                override fun contentType() = contentType
                override fun bytes() = data
            }
        }
    }
}

class HttpUrl internal constructor(private val raw: String) {
    private val uri: URI = URI(raw)
    val host: String get() = uri.host ?: ""
    val scheme: String get() = uri.scheme ?: ""
    val encodedPath: String get() = uri.rawPath ?: ""
    val query: String? get() = uri.rawQuery
    override fun toString() = raw
}

class Request private constructor(
    val url: HttpUrl,
    val method: String,
    private val headerMap: Map<String, String>,
    val body: RequestBody?
) {
    fun header(name: String): String? = headerMap.entries.firstOrNull { it.key.equals(name, true) }?.value
    internal fun allHeaders(): Map<String, String> = headerMap

    class Builder {
        private var url: HttpUrl? = null
        private var method = "GET"
        private val headers = linkedMapOf<String, String>()
        private var body: RequestBody? = null

        fun url(url: String): Builder {
            val lower = url.lowercase()
            val normalized = when {
                lower.startsWith("ws:") -> "http:" + url.substring(3)
                lower.startsWith("wss:") -> "https:" + url.substring(4)
                else -> url
            }
            if (!normalized.lowercase().startsWith("http://") && !normalized.lowercase().startsWith("https://")) {
                throw IllegalArgumentException("Expected URL scheme 'http' or 'https' but no colon was found")
            }
            this.url = try { HttpUrl(normalized) } catch (e: Exception) {
                throw IllegalArgumentException("unexpected url: invalid", e)
            }
            if (this.url!!.host.isEmpty()) throw IllegalArgumentException("unexpected host")
            return this
        }

        fun get(): Builder { method = "GET"; body = null; return this }
        fun post(body: RequestBody): Builder { method = "POST"; this.body = body; return this }

        fun addHeader(name: String, value: String): Builder { checkHeader(name, value); headers[name] = value; return this }
        fun header(name: String, value: String): Builder = addHeader(name, value)

        private fun checkHeader(name: String, value: String) {
            require(name.isNotEmpty()) { "name is empty" }
            for (c in value) {
                if ((c < ' ' && c != '\t') || c >= '\u007f') {
                    throw IllegalArgumentException("Unexpected char 0x${c.code.toString(16)} in $name value")
                }
            }
        }

        fun build(): Request = Request(
            checkNotNull(url) { "url == null" }, method, headers.toMap(), body
        )
    }
}

class ResponseBody internal constructor(private val stream: InputStream?, private val onClose: () -> Unit) : Closeable {
    private val reader by lazy { (stream ?: "".byteInputStream()).bufferedReader(Charsets.UTF_8) }

    fun string(): String = reader.readText()

    fun source(): BufferedSource = object : BufferedSource {
        override fun exhausted(): Boolean {
            reader.mark(1)
            val c = reader.read()
            if (c == -1) return true
            reader.reset()
            return false
        }
        override fun readUtf8Line(): String? = reader.readLine()
        override fun close() = this@ResponseBody.close()
    }

    override fun close() {
        runCatching { stream?.close() }
        onClose()
    }
}

class Response internal constructor(
    val request: Request,
    val code: Int,
    val body: ResponseBody?
) : Closeable {
    val isSuccessful: Boolean get() = code in 200..299
    override fun close() { body?.close() }
}

interface Call {
    fun request(): Request
    @Throws(IOException::class)
    fun execute(): Response
    fun cancel()
    fun isExecuted(): Boolean
    fun isCanceled(): Boolean
}

open class OkHttpClient {
    internal var connectMs = 10_000
    internal var readMs = 10_000

    open fun newCall(request: Request): Call = UrlConnectionCall(request, connectMs, readMs)

    class Builder {
        private var connect = 10_000
        private var read = 10_000
        fun connectTimeout(t: Long, u: TimeUnit): Builder { connect = u.toMillis(t).toInt(); return this }
        fun readTimeout(t: Long, u: TimeUnit): Builder { read = u.toMillis(t).toInt(); return this }
        fun writeTimeout(t: Long, u: TimeUnit): Builder = this
        fun build(): OkHttpClient = OkHttpClient().also { it.connectMs = connect; it.readMs = read }
    }
}

internal class UrlConnectionCall(
    private val req: Request,
    private val connectMs: Int,
    private val readMs: Int
) : Call {
    private val canceled = AtomicBoolean(false)
    private val executed = AtomicBoolean(false)
    @Volatile private var conn: HttpURLConnection? = null

    override fun request() = req
    override fun isExecuted() = executed.get()
    override fun isCanceled() = canceled.get()

    override fun cancel() {
        canceled.set(true)
        runCatching { conn?.disconnect() }
    }

    override fun execute(): Response {
        check(executed.compareAndSet(false, true)) { "Already Executed" }
        if (canceled.get()) throw IOException("Canceled")
        val c = URL(req.url.toString()).openConnection() as HttpURLConnection
        conn = c
        if (canceled.get()) { c.disconnect(); throw IOException("Canceled") }
        try {
            c.connectTimeout = connectMs
            c.readTimeout = readMs
            c.requestMethod = req.method
            c.instanceFollowRedirects = false
            req.allHeaders().forEach { (k, v) -> c.setRequestProperty(k, v) }
            req.body?.let { b ->
                c.doOutput = true
                req.body.contentType()?.let { c.setRequestProperty("Content-Type", it.toString()) }
                c.outputStream.use { it.write(b.bytes()) }
            }
            val code = c.responseCode
            val stream = if (code >= 400) c.errorStream else c.inputStream
            return Response(req, code, ResponseBody(stream) { c.disconnect() })
        } catch (e: IOException) {
            if (canceled.get()) throw IOException("Canceled", e)
            throw e
        }
    }
}
