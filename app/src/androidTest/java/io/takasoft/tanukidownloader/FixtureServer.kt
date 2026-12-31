package io.takasoft.tanukidownloader

import android.util.Log
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * A small HTTP/1.1 server on 127.0.0.1 inside the test process, so device tests can serve fixture media,
 * pages, and thumbnails without the internet.
 *
 * The app reaches it the same way it reaches real servers: yt-dlp's own Python networking for
 * downloads, and [java.net.HttpURLConnection] for previews and thumbnails (allowed for 127.0.0.1 only in
 * test builds, see `src/deviceTestSupport`). It answers GET and HEAD, supports byte ranges because
 * downloaders resume with them, and closes each connection after one answer.
 */
class FixtureServer : Closeable {
    /** A finished answer. [body] is read when the answer is sent. With a negative [length] it goes on until the client leaves. */
    class Response(val status: Int, val contentType: String, val length: Long, val headers: Map<String, String> = emptyMap(),
                   val body: () -> InputStream) {
        companion object {
            fun text(text: String, contentType: String = "text/plain; charset=utf-8", status: Int = 200): Response {
                val bytes = text.toByteArray()
                return Response(status, contentType, bytes.size.toLong()) { bytes.inputStream() }
            }

            fun json(json: String, status: Int = 200, headers: Map<String, String> = emptyMap()): Response {
                val bytes = json.toByteArray()
                return Response(status, "application/json; charset=utf-8", bytes.size.toLong(), headers) { bytes.inputStream() }
            }

            fun redirect(address: String) = Response(302, "text/html", 0, mapOf("Location" to address)) { ByteArray(0).inputStream() }

            fun bytes(bytes: ByteArray, contentType: String) =
                Response(200, contentType, bytes.size.toLong()) { bytes.inputStream() }

            fun file(file: File, contentType: String) = Response(200, contentType, file.length()) { file.inputStream() }

            /**
             * [file], sent only halfway until [release] opens. A byte still arrives now and then, so the
             * downloader keeps waiting instead of timing out, like a very slow connection.
             */
            fun held(file: File, contentType: String, release: CountDownLatch) = Response(200, contentType, file.length()) {
                object : FilterInputStream(file.inputStream()) {
                    private var position = 0L
                    override fun read(): Int = super.read().also { if (it >= 0) position++ }
                    override fun skip(n: Long): Long = super.skip(n).also { position += it }
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        val half = file.length() / 2
                        val count = when {
                            release.count == 0L -> len
                            position < half -> minOf(len.toLong(), half - position).toInt()
                            release.await(500, TimeUnit.MILLISECONDS) -> len
                            else -> 1
                        }
                        return super.read(b, off, count).also { if (it > 0) position += it }
                    }
                }
            }

            val notFound = text("Not found", status = 404)
        }
    }

    /** One request as received: [path] without the query, the decoded query parameters, and lowercase header names. */
    data class Request(val method: String, val path: String, val query: Map<String, String>, val headers: Map<String, String>)

    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val routes = ConcurrentHashMap<String, (Request) -> Response>()
    private val log: MutableList<Request> = Collections.synchronizedList(mutableListOf())

    val port: Int get() = socket.localPort

    fun url(path: String) = "http://127.0.0.1:$port$path"

    /** Answers [path] (exact match, no query) with [handler]. */
    fun route(path: String, handler: (Request) -> Response) {
        routes[path] = handler
    }

    fun serve(path: String, response: Response) = route(path) { response }

    /** Every request received so far, in order. */
    fun requests(): List<Request> = synchronized(log) { log.toList() }

    private val acceptor = thread(name = "fixture-server", isDaemon = true) {
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (_: SocketException) {
                break
            }
            thread(name = "fixture-client", isDaemon = true) { client.use(::answer) }
        }
    }

    private fun answer(client: Socket) {
        try {
            client.soTimeout = 30_000
            val input = BufferedInputStream(client.getInputStream())
            val requestLine = readLine(input) ?: return
            val headers = generateSequence { readLine(input)?.takeIf { it.isNotEmpty() } }
                .mapNotNull { line -> line.indexOf(':').takeIf { it > 0 }?.let { line.substring(0, it).trim().lowercase() to line.substring(it + 1).trim() } }
                .toMap()
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0]
            val target = parts[1]
            val path = URLDecoder.decode(target.substringBefore('?'), "UTF-8")
            val query = target.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.associate {
                URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
            }
            val request = Request(method, path, query, headers)
            log += request
            val response = routes[path]?.invoke(request) ?: Response.notFound
            send(client.getOutputStream(), method, response, headers["range"])
        } catch (e: IOException) {
            // Clients such as yt-dlp may close early, for example after reading only the headers.
            Log.d("TanukiDownloader", "fixture server: ${e.message}")
        }
    }

    private fun send(output: OutputStream, method: String, response: Response, range: String?) {
        var status = response.status
        var start = 0L
        var end = response.length - 1
        val match = range?.let { Regex("""bytes=(\d*)-(\d*)""").matchEntire(it.trim()) }
        if (match != null && status == 200 && response.length > 0) {
            val (from, to) = match.destructured
            start = from.toLongOrNull() ?: 0L
            end = to.toLongOrNull()?.coerceAtMost(response.length - 1) ?: (response.length - 1)
            if (start > end) {
                output.write(("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */${response.length}\r\n" +
                    "Content-Length: 0\r\nConnection: close\r\n\r\n").toByteArray())
                return
            }
            status = 206
        }
        val length = if (response.length > 0) end - start + 1 else if (response.length < 0) Long.MAX_VALUE else 0
        val header = buildString {
            append("HTTP/1.1 $status ${reason(status)}\r\n")
            append("Content-Type: ${response.contentType}\r\n")
            if (response.length >= 0) append("Content-Length: $length\r\n")
            response.headers.forEach { (name, value) -> append("$name: $value\r\n") }
            append("Accept-Ranges: bytes\r\n")
            if (status == 206) append("Content-Range: bytes $start-$end/${response.length}\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray())
        if (method != "HEAD" && length > 0) {
            response.body().use { body ->
                body.skipFully(start)
                val buffer = ByteArray(64 * 1024)
                var left = length
                while (left > 0) {
                    val n = body.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                    if (n < 0) break
                    output.write(buffer, 0, n)
                    left -= n
                }
            }
        }
        output.flush()
    }

    private fun InputStream.skipFully(count: Long) {
        var left = count
        while (left > 0) {
            val skipped = skip(left)
            if (skipped <= 0) {
                if (read() < 0) return
                left--
            } else left -= skipped
        }
    }

    private fun readLine(input: InputStream): String? {
        val line = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (line.isEmpty()) null else line.toString()
            if (c == '\n'.code) return line.toString().trimEnd('\r')
            line.append(c.toChar())
        }
    }

    private fun reason(status: Int) = when (status) {
        200 -> "OK"
        206 -> "Partial Content"
        404 -> "Not Found"
        429 -> "Too Many Requests"
        else -> "Status"
    }

    override fun close() {
        socket.close()
        acceptor.join(2_000)
    }
}
