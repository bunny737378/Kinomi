package wot.kinomi.app.download

import java.io.BufferedInputStream
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors

object LocalDownloadProxyServer {
    private val serverLock = Any()
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var port: Int = -1
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "KinomiDlProxy").apply { isDaemon = true }
    }

    fun ensureStarted(): Int {
        if (port > 0 && serverSocket?.isClosed == false) return port
        synchronized(serverLock) {
            if (port > 0 && serverSocket?.isClosed == false) return port
            val ss = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
            serverSocket = ss
            port = ss.localPort
            Thread({
                while (!ss.isClosed) {
                    val sock = runCatching { ss.accept() }.getOrNull() ?: break
                    executor.execute {
                        runCatching { handleConnection(sock) }
                        runCatching { sock.close() }
                    }
                }
            }, "KinomiDlProxyAccept").apply {
                isDaemon = true
                start()
            }
            return port
        }
    }

    fun urlFor(downloadId: String, itemDir: File, targetFile: File): String {
        val activePort = ensureStarted()
        val encodedId = URLEncoder.encode(downloadId, "UTF-8")
        val dirCanonical = runCatching { itemDir.canonicalFile }.getOrDefault(itemDir)
        val targetCanonical = runCatching { targetFile.canonicalFile }.getOrDefault(targetFile)
        val relPath = runCatching {
            targetCanonical.toRelativeString(dirCanonical).replace(File.separatorChar, '/')
        }.getOrElse { targetFile.name }
        val encodedPath = relPath.split('/').joinToString("/") { seg ->
            URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
        }
        return "http://127.0.0.1:$activePort/dl/$encodedId/$encodedPath"
    }

    fun parseByteRangeHeader(rangeHeader: String?, contentLength: Long?): Pair<Long, Long?>? {
        if (rangeHeader.isNullOrBlank()) return null
        val trimmed = rangeHeader.trim()
        if (!trimmed.startsWith("bytes=", ignoreCase = true)) return null
        val spec = trimmed.substring(6).substringBefore(',').trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val startStr = spec.substring(0, dash).trim()
        val endStr = spec.substring(dash + 1).trim()
        if (startStr.isEmpty()) {
            val suffix = endStr.toLongOrNull() ?: return null
            val len = contentLength?.takeIf { it > 0L } ?: return null
            val start = (len - suffix).coerceAtLeast(0L)
            return start to (len - 1L)
        }
        val start = startStr.toLongOrNull()?.coerceAtLeast(0L) ?: return null
        val rawEnd = if (endStr.isNotEmpty()) endStr.toLongOrNull() else null
        val clampedEnd = when {
            rawEnd != null && contentLength != null && contentLength > 0L -> minOf(rawEnd, contentLength - 1L)
            rawEnd != null -> rawEnd
            contentLength != null && contentLength > 0L -> contentLength - 1L
            else -> null
        }
        if (clampedEnd != null && clampedEnd < start) return null
        return start to clampedEnd
    }

    private fun handleConnection(socket: Socket) {
        socket.soTimeout = 35_000
        val input = BufferedInputStream(socket.getInputStream())
        val out = socket.getOutputStream()

        val requestLine = readHttpLine(input) ?: return
        val parts = requestLine.split(' ')
        if (parts.size < 2) return
        val method = parts[0].uppercase(Locale.US)
        if (method != "GET" && method != "HEAD") {
            writeError(out, 405, "Method Not Allowed")
            return
        }
        val rawTarget = parts[1].substringBefore('?')
        val headers = HashMap<String, String>()
        while (true) {
            val line = readHttpLine(input) ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase(Locale.US)] =
                    line.substring(colon + 1).trim()
            }
        }

        if (!rawTarget.startsWith("/dl/")) {
            writeError(out, 404, "Not Found")
            return
        }
        val trimmed = rawTarget.removePrefix("/dl/")
        val slash = trimmed.indexOf('/')
        if (slash <= 0) {
            writeError(out, 404, "Not Found")
            return
        }
        val downloadId = URLDecoder.decode(trimmed.substring(0, slash), "UTF-8")
        val relPath = trimmed.substring(slash + 1).split('/')
            .filter { it.isNotBlank() && it != ".." && it != "." }
            .joinToString(File.separator) { URLDecoder.decode(it, "UTF-8") }

        val item = DownloadStore.getById(downloadId)
        if (item == null || item.directoryPath.isBlank()) {
            writeError(out, 404, "Download Not Found")
            return
        }

        val itemDir = File(item.directoryPath).canonicalFile
        val targetFile = File(itemDir, relPath).canonicalFile
        if (!targetFile.path.startsWith(itemDir.path)) {
            writeError(out, 403, "Forbidden")
            return
        }

        val lowerName = targetFile.name.lowercase(Locale.US)
        val mime = guessMime(lowerName, item.mimeType)
        val segMatch = Regex("""^seg_(\d+)\.""").find(lowerName)

        if (segMatch != null) {
            val segIdx = segMatch.groupValues[1].toIntOrNull()
            if (segIdx != null && (!targetFile.exists() || targetFile.length() == 0L)) {
                val cur = DownloadStore.getById(downloadId)
                if (cur != null && (cur.status == DownloadStatus.DOWNLOADING || cur.status == DownloadStatus.QUEUED)) {
                    DownloadProgressTracker.requestSegmentPriority(downloadId, segIdx)
                    val deadline = System.currentTimeMillis() + 25_000L
                    while (System.currentTimeMillis() < deadline && !socket.isClosed) {
                        if (targetFile.exists() && targetFile.length() > 0L) break
                        val liveStatus = DownloadStore.getById(downloadId)?.status
                        if (liveStatus != DownloadStatus.DOWNLOADING && liveStatus != DownloadStatus.QUEUED) break
                        Thread.sleep(70)
                    }
                }
            }
            if (!targetFile.exists() || targetFile.length() == 0L) {
                writeError(out, 404, "Segment Not Ready")
                return
            }
            serveStaticFile(targetFile, mime, headers["range"], method == "HEAD", out)
            return
        }

        if (lowerName.endsWith(".m3u8") || lowerName.endsWith(".mpd") || lowerName.endsWith(".key") || lowerName.startsWith("init_")) {
            val deadline = System.currentTimeMillis() + 12_000L
            while (!targetFile.exists() && System.currentTimeMillis() < deadline && !socket.isClosed) {
                val liveStatus = DownloadStore.getById(downloadId)?.status
                if (liveStatus != DownloadStatus.DOWNLOADING && liveStatus != DownloadStatus.QUEUED) break
                Thread.sleep(60)
            }
            if (!targetFile.exists()) {
                writeError(out, 404, "File Not Found")
                return
            }
            serveStaticFile(targetFile, mime, headers["range"], method == "HEAD", out)
            return
        }

        serveGrowingProgressiveFile(
            downloadId = downloadId,
            targetFile = targetFile,
            mime = mime,
            rangeHeader = headers["range"],
            headOnly = method == "HEAD",
            out = out,
            socket = socket
        )
    }

    private fun serveStaticFile(
        file: File,
        mime: String,
        rangeHeader: String?,
        headOnly: Boolean,
        out: OutputStream
    ) {
        val len = file.length()
        val range = parseByteRangeHeader(rangeHeader, len)
        if (rangeHeader != null && range == null) {
            out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$len\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush()
            return
        }
        val start = range?.first ?: 0L
        val end = range?.second ?: (len - 1L).coerceAtLeast(0L)
        val contentLen = if (len == 0L) 0L else (end - start + 1L)
        val status = if (range != null) "206 Partial Content" else "200 OK"
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(status).append("\r\n")
        sb.append("Content-Type: ").append(mime).append("\r\n")
        sb.append("Accept-Ranges: bytes\r\n")
        sb.append("Content-Length: ").append(contentLen).append("\r\n")
        if (range != null) {
            sb.append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(len).append("\r\n")
        }
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray())
        if (!headOnly && contentLen > 0L) {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(start)
                val buf = ByteArray(64 * 1024)
                var remaining = contentLen
                while (remaining > 0L) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val n = raf.read(buf, 0, toRead)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    remaining -= n
                }
            }
        }
        out.flush()
    }

    private fun serveGrowingProgressiveFile(
        downloadId: String,
        targetFile: File,
        mime: String,
        rangeHeader: String?,
        headOnly: Boolean,
        out: OutputStream,
        socket: Socket
    ) {
        val waitDeadline = System.currentTimeMillis() + 15_000L
        while (!targetFile.exists() && System.currentTimeMillis() < waitDeadline && !socket.isClosed) {
            val status = DownloadStore.getById(downloadId)?.status
            if (status != DownloadStatus.DOWNLOADING && status != DownloadStatus.QUEUED) break
            Thread.sleep(60)
        }
        if (!targetFile.exists()) {
            writeError(out, 404, "Media File Not Ready")
            return
        }

        val itemSnapshot = DownloadStore.getById(downloadId)
        val knownTotal = when {
            itemSnapshot?.status == DownloadStatus.COMPLETED -> targetFile.length()
            (itemSnapshot?.totalBytes ?: -1L) > 0L -> itemSnapshot!!.totalBytes
            else -> null
        }

        val range = parseByteRangeHeader(rangeHeader, knownTotal)
        if (rangeHeader != null && range == null) {
            val lenStr = knownTotal?.toString() ?: "*"
            out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$lenStr\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush()
            return
        }

        val start = range?.first ?: 0L
        val end = range?.second ?: knownTotal?.minus(1L)

        val sb = StringBuilder()
        val isPartial = range != null
        sb.append("HTTP/1.1 ").append(if (isPartial) "206 Partial Content" else "200 OK").append("\r\n")
        sb.append("Content-Type: ").append(mime).append("\r\n")
        sb.append("Accept-Ranges: bytes\r\n")
        if (end != null) {
            val contentLen = (end - start + 1L).coerceAtLeast(0L)
            sb.append("Content-Length: ").append(contentLen).append("\r\n")
            if (isPartial) {
                val totalStr = knownTotal?.toString() ?: "*"
                sb.append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(totalStr).append("\r\n")
            }
        } else if (isPartial) {
            sb.append("Content-Range: bytes ").append(start).append("-/*\r\n")
        }
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray())
        out.flush()
        if (headOnly) return

        val buf = ByteArray(64 * 1024)
        var pos = start
        var idleSinceMs = System.currentTimeMillis()
        RandomAccessFile(targetFile, "r").use { raf ->
            while (!socket.isClosed) {
                val avail = targetFile.length()
                if (pos < avail) {
                    idleSinceMs = System.currentTimeMillis()
                    raf.seek(pos)
                    val maxByRange = if (end != null) (end - pos + 1L) else Long.MAX_VALUE
                    if (maxByRange <= 0L) break
                    val toRead = minOf(buf.size.toLong(), avail - pos, maxByRange).toInt()
                    val n = raf.read(buf, 0, toRead)
                    if (n > 0) {
                        out.write(buf, 0, n)
                        pos += n
                        if (end != null && pos > end) break
                        continue
                    }
                }
                val liveItem = DownloadStore.getById(downloadId)
                val status = liveItem?.status
                if (status == DownloadStatus.COMPLETED && pos >= targetFile.length()) {
                    break
                }
                if (status == null || status == DownloadStatus.FAILED || status == DownloadStatus.PAUSED) {
                    if (pos >= targetFile.length()) break
                }
                if (System.currentTimeMillis() - idleSinceMs > 30_000L) {
                    break
                }
                out.flush()
                Thread.sleep(60)
            }
        }
        runCatching { out.flush() }
    }

    private fun guessMime(lowerName: String, fallback: String?): String = when {
        lowerName.endsWith(".m3u8") -> "application/vnd.apple.mpegurl"
        lowerName.endsWith(".mpd") -> "application/dash+xml"
        lowerName.endsWith(".ts") -> "video/mp2t"
        lowerName.endsWith(".aac") -> "audio/aac"
        lowerName.endsWith(".mp4") || lowerName.endsWith(".m4v") -> "video/mp4"
        lowerName.endsWith(".mkv") -> "video/x-matroska"
        lowerName.endsWith(".webm") -> "video/webm"
        !fallback.isNullOrBlank() -> fallback
        else -> "application/octet-stream"
    }

    private fun readHttpLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun writeError(out: OutputStream, code: Int, reason: String) {
        val body = "$code $reason".toByteArray()
        val header = "HTTP/1.1 $code $reason\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray()
        out.write(header)
        out.write(body)
        out.flush()
    }
}
