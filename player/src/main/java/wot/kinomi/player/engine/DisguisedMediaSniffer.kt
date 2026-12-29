package wot.kinomi.player.engine

import java.util.Locale

object DisguisedMediaSniffer {
    const val PEEK_BYTES: Long = 1024L

    const val MIME_HLS = "application/vnd.apple.mpegurl"
    const val MIME_DASH = "application/dash+xml"
    const val MIME_VTT = "text/vtt; charset=utf-8"
    const val MIME_MPEG_TS = "video/mp2t"
    const val MIME_MP4 = "video/mp4"

    private const val TS_PACKET_SIZE = 188
    private const val TS_SYNC_BYTE: Byte = 0x47

    private val INSPECTABLE_TYPES = setOf(
        "text/css",
        "text/html",
        "text/plain",
        "application/javascript",
        "text/javascript",
        "application/x-javascript",
        "application/octet-stream",
        "binary/octet-stream",
    )

    fun shouldInspectContentType(contentType: String?): Boolean {
        val base = contentType
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase(Locale.ENGLISH)
            .orEmpty()
        if (base.isEmpty()) return true
        if (base.startsWith("image/")) return true
        return base in INSPECTABLE_TYPES
    }

    fun sniffMimeType(bytes: ByteArray, length: Int = bytes.size): String? {
        val n = length.coerceAtMost(bytes.size)
        if (n <= 0) return null

        // Check MPEG-TS (three consecutive 188-byte-aligned 0x47 sync bytes)
        if (
            n > TS_PACKET_SIZE * 2 &&
            bytes[0] == TS_SYNC_BYTE &&
            bytes[TS_PACKET_SIZE] == TS_SYNC_BYTE &&
            bytes[TS_PACKET_SIZE * 2] == TS_SYNC_BYTE
        ) {
            return MIME_MPEG_TS
        }

        // Check ISO BMFF / fMP4 box type at offset 4..7
        if (n >= 12) {
            val b4 = bytes[4].toInt().toChar()
            val b5 = bytes[5].toInt().toChar()
            val b6 = bytes[6].toInt().toChar()
            val b7 = bytes[7].toInt().toChar()
            val box = "$b4$b5$b6$b7"
            if (box == "ftyp" || box == "styp" || box == "moof" || box == "sidx") {
                return MIME_MP4
            }
        }

        // Skip optional UTF-8 BOM and leading ASCII whitespace for text manifests/subtitles
        var offset = 0
        if (
            n >= 3 &&
            (bytes[0].toInt() and 0xFF) == 0xEF &&
            (bytes[1].toInt() and 0xFF) == 0xBB &&
            (bytes[2].toInt() and 0xFF) == 0xBF
        ) {
            offset = 3
        }
        while (offset < n) {
            val c = bytes[offset].toInt() and 0xFF
            if (c == 0x20 || c == 0x09 || c == 0x0D || c == 0x0A) {
                offset++
            } else {
                break
            }
        }
        if (offset >= n) return null

        val prefixLen = (n - offset).coerceAtMost(512)
        val prefix = String(bytes, offset, prefixLen, Charsets.ISO_8859_1)
        val upper = prefix.uppercase(Locale.ENGLISH)

        if (upper.startsWith("#EXTM3U")) {
            return MIME_HLS
        }
        if (
            upper.startsWith("WEBVTT") &&
            (upper.length == 6 || upper[6] == '\n' || upper[6] == '\r' || upper[6] == ' ' || upper[6] == '\t')
        ) {
            return MIME_VTT
        }
        if (upper.startsWith("<MPD") || (upper.startsWith("<?XML") && upper.contains("<MPD"))) {
            return MIME_DASH
        }

        return null
    }
}
