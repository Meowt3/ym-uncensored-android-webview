package com.ymuncensored.core

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local loopback HTTP/1.1 streaming proxy on 127.0.0.1:<ephemeral_port>.
 *
 * Features:
 * - Instant playback from LRU disk cache (0ms, full HTTP 206 Range support for seeking)
 * - Progressive streaming on cold start: validates MP3 magic bytes (ID3 or MPEG sync) on first chunk
 *   and streams immediately to ExoPlayer while tee-writing to disk cache in parallel.
 * - Strict URL allowlist & 24MB hard cap.
 */
class StreamingAudioProxy(
    private val cacheDir: File,
    private val urlResolver: (trackId: String) -> String?,
    private val maxCacheBytes: Long = 180L * 1024L * 1024L,
    private val httpClient: OkHttpClient = defaultAudioClient(),
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var executor: ExecutorService? = null
    private val inFlightDownloads = ConcurrentHashMap<String, Any>()

    val port: Int
        get() = serverSocket?.localPort ?: -1

    fun start(): Int {
        if (running.compareAndSet(false, true)) {
            cacheDir.mkdirs()
            val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
            serverSocket = socket
            val pool = Executors.newCachedThreadPool { r ->
                Thread(r, "ym-audio-proxy").apply { isDaemon = true }
            }
            executor = pool
            pool.execute { acceptLoop(socket, pool) }
        }
        return port
    }

    fun stop() {
        if (running.compareAndSet(true, false)) {
            runCatching { serverSocket?.close() }
            serverSocket = null
            executor?.shutdownNow()
            executor = null
        }
    }

    fun trackUrl(trackId: String): String = "http://127.0.0.1:$port/track/$trackId"

    fun isCached(trackId: String): Boolean {
        val f = cachedFile(trackId)
        return f.exists() && f.length() >= 128L
    }

    fun clearCache() {
        cacheDir.listFiles()?.forEach { runCatching { it.delete() } }
    }

    private fun cachedFile(trackId: String): File = File(cacheDir, "$trackId.mp3")

    private fun acceptLoop(socket: ServerSocket, pool: ExecutorService) {
        while (running.get() && !socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (_: IOException) {
                break
            }
            pool.execute { handleClient(client) }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 15_000
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.US_ASCII))
            val out = s.getOutputStream()

            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) {
                writeError(out, 400, "Bad Request")
                return
            }
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore('?')

            var rangeHeader: String? = null
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Range:", ignoreCase = true)) {
                    rangeHeader = line.substringAfter(':').trim()
                }
            }

            if (method != "GET" && method != "HEAD") {
                writeError(out, 405, "Method Not Allowed")
                return
            }

            val match = TRACK_ROUTE.matchEntire(path)
            if (match == null) {
                writeError(out, 404, "Not Found")
                return
            }
            val trackId = match.groupValues[1]
            val cached = cachedFile(trackId)
            if (cached.exists() && cached.length() >= 128L) {
                cached.setLastModified(System.currentTimeMillis())
                serveFile(out, cached, rangeHeader, headOnly = method == "HEAD")
                return
            }

            val upstreamUrl = urlResolver(trackId)
            if (upstreamUrl == null || !CatalogAllowlist.isAllowedAudioUrl(upstreamUrl)) {
                writeError(out, 404, "Track Not In Catalog")
                return
            }

            streamAndCache(out, trackId, upstreamUrl, rangeHeader, headOnly = method == "HEAD")
        }
    }

    private fun streamAndCache(
        out: OutputStream,
        trackId: String,
        upstreamUrl: String,
        rangeHeader: String?,
        headOnly: Boolean,
    ) {
        val request = Request.Builder()
            .url(upstreamUrl)
            .get()
            .build()

        try {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    writeError(out, 502, "Upstream ${response.code}")
                    return
                }
                if (CatalogAllowlist.allowedUrl(response.request.url.toString()) != upstreamUrl) {
                    writeError(out, 502, "Blocked Redirect")
                    return
                }
                val body = response.body ?: run {
                    writeError(out, 502, "Empty Body")
                    return
                }
                val contentLength = body.contentLength()
                if (contentLength > CatalogAllowlist.MAX_AUDIO_BYTES) {
                    writeError(out, 502, "Audio Too Large")
                    return
                }

                val input = BufferedInputStream(body.byteStream(), 32 * 1024)
                val probe = ByteArray(16)
                val probeRead = readFullyUpTo(input, probe)
                if (probeRead < 3 || !CatalogAllowlist.isValidMp3Header(probe)) {
                    writeError(out, 502, "Invalid MP3 Header")
                    return
                }

                // If client requested a Range on a cold track, download quickly to cache first for accurate 206.
                if (rangeHeader != null && rangeHeader.startsWith("bytes=") && !rangeHeader.startsWith("bytes=0-")) {
                    val file = downloadRemainingToCache(trackId, probe, probeRead, input)
                    if (file != null) {
                        serveFile(out, file, rangeHeader, headOnly)
                    } else {
                        writeError(out, 502, "Download Failed")
                    }
                    return
                }

                val headers = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Type: audio/mpeg\r\n")
                    append("Accept-Ranges: bytes\r\n")
                    if (contentLength > 0L) append("Content-Length: $contentLength\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(headers.toByteArray(Charsets.US_ASCII))
                if (headOnly) {
                    out.flush()
                    return
                }

                val tmpFile = File(cacheDir, "$trackId.${System.nanoTime()}.tmp")
                var cacheOk = false
                try {
                    FileOutputStream(tmpFile).use { fos ->
                        fos.write(probe, 0, probeRead)
                        out.write(probe, 0, probeRead)
                        out.flush()

                        val buf = ByteArray(16 * 1024)
                        var total = probeRead.toLong()
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > CatalogAllowlist.MAX_AUDIO_BYTES) {
                                throw IOException("Exceeded 24MB limit")
                            }
                            fos.write(buf, 0, n)
                            out.write(buf, 0, n)
                        }
                        out.flush()
                        cacheOk = total >= 128L && (contentLength <= 0L || total == contentLength)
                    }
                } finally {
                    if (cacheOk) {
                        val dest = cachedFile(trackId)
                        if (!tmpFile.renameTo(dest)) {
                            runCatching { tmpFile.copyTo(dest, overwrite = true) }
                            tmpFile.delete()
                        }
                        pruneCacheIfNeeded()
                    } else {
                        tmpFile.delete()
                    }
                }
            }
        } catch (_: Exception) {
            runCatching { writeError(out, 502, "Upstream Error") }
        }
    }

    private fun downloadRemainingToCache(
        trackId: String,
        probe: ByteArray,
        probeRead: Int,
        input: BufferedInputStream,
    ): File? {
        val lock = inFlightDownloads.computeIfAbsent(trackId) { Any() }
        synchronized(lock) {
            val dest = cachedFile(trackId)
            if (dest.exists() && dest.length() >= 128L) return dest
            val tmp = File(cacheDir, "$trackId.${System.nanoTime()}.tmp")
            return try {
                FileOutputStream(tmp).use { fos ->
                    fos.write(probe, 0, probeRead)
                    val buf = ByteArray(16 * 1024)
                    var total = probeRead.toLong()
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > CatalogAllowlist.MAX_AUDIO_BYTES) throw IOException("Too large")
                        fos.write(buf, 0, n)
                    }
                }
                if (!tmp.renameTo(dest)) {
                    tmp.copyTo(dest, overwrite = true)
                    tmp.delete()
                }
                pruneCacheIfNeeded()
                dest
            } catch (_: Exception) {
                tmp.delete()
                null
            } finally {
                inFlightDownloads.remove(trackId)
            }
        }
    }

    private fun serveFile(out: OutputStream, file: File, rangeHeader: String?, headOnly: Boolean) {
        val total = file.length()
        val range = parseRange(rangeHeader, total)
        if (rangeHeader != null && range == null) {
            val resp = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$total\r\nConnection: close\r\n\r\n"
            out.write(resp.toByteArray(Charsets.US_ASCII))
            out.flush()
            return
        }

        val start = range?.first ?: 0L
        val end = range?.second ?: (total - 1L)
        val length = (end - start + 1L).coerceAtLeast(0L)

        val headers = buildString {
            if (range != null) {
                append("HTTP/1.1 206 Partial Content\r\n")
                append("Content-Range: bytes $start-$end/$total\r\n")
            } else {
                append("HTTP/1.1 200 OK\r\n")
            }
            append("Content-Type: audio/mpeg\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Length: $length\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.US_ASCII))
        if (headOnly) {
            out.flush()
            return
        }

        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            val buf = ByteArray(16 * 1024)
            var remaining = length
            while (remaining > 0L) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val n = raf.read(buf, 0, toRead)
                if (n <= 0) break
                out.write(buf, 0, n)
                remaining -= n
            }
            out.flush()
        }
    }

    private fun parseRange(header: String?, total: Long): Pair<Long, Long>? {
        if (header == null || !header.startsWith("bytes=") || total <= 0L) return null
        val spec = header.removePrefix("bytes=").substringBefore(',').trim()
        val dash = spec.indexOf('-')
        if (dash == -1) return null
        val startStr = spec.substring(0, dash).trim()
        val endStr = spec.substring(dash + 1).trim()
        return try {
            if (startStr.isEmpty()) {
                val suffix = endStr.toLong()
                if (suffix <= 0L) return null
                val start = (total - suffix).coerceAtLeast(0L)
                start to (total - 1L)
            } else {
                val start = startStr.toLong()
                val end = if (endStr.isEmpty()) total - 1L else endStr.toLong().coerceAtMost(total - 1L)
                if (start < 0L || start > end || start >= total) null else start to end
            }
        } catch (_: NumberFormatException) {
            null
        }
    }

    private fun pruneCacheIfNeeded() {
        val files = cacheDir.listFiles { f -> f.isFile && f.name.endsWith(".mp3") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxCacheBytes) return
        val sorted = files.sortedBy { it.lastModified() }
        for (f in sorted) {
            if (total <= maxCacheBytes) break
            val len = f.length()
            if (f.delete()) total -= len
        }
    }

    private fun readFullyUpTo(input: BufferedInputStream, dest: ByteArray): Int {
        var offset = 0
        while (offset < dest.size) {
            val n = input.read(dest, offset, dest.size - offset)
            if (n <= 0) break
            offset += n
        }
        return offset
    }

    private fun writeError(out: OutputStream, code: Int, message: String) {
        val resp = "HTTP/1.1 $code $message\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        out.write(resp.toByteArray(Charsets.US_ASCII))
        out.flush()
    }

    companion object {
        private val TRACK_ROUTE = Regex("""^/track/(\d{1,20})$""")

        fun defaultAudioClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(6500, TimeUnit.MILLISECONDS)
            .readTimeout(10_000, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}
