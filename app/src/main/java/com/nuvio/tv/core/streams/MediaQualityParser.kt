package com.nuvio.tv.core.streams

/** A measured video height, or maximum advertised height for adaptive playlists. */
internal data class MediaQuality(val height: Int, val adaptive: Boolean = false)

internal object MediaQualityParser {
    private val hlsResolution = Regex("""(?:^|,)\s*RESOLUTION=(\d{2,5})x(\d{2,5})(?:,|$)""", RegexOption.IGNORE_CASE)
    private val explicitResolution = Regex("""(?i)(?<![\p{L}\d])(4320|2160|1440|1080|900|800|720|576|540|480|360|240)p(?![\p{L}\d])""")
    private val fourK = Regex("""(?i)(?<![\p{L}\d])4k(?![\p{L}\d])""")
    private val eightK = Regex("""(?i)(?<![\p{L}\d])8k(?![\p{L}\d])""")
    private val dimensions = Regex("""(?i)(?<![\p{L}\d])(\d{3,5})[x×](\d{3,4})(?![\p{L}\d])""")
    private val fullHd = Regex("""(?i)(?<![\p{L}\d])(?:FHD|FULL[ ._-]?HD)(?![\p{L}\d])""")
    fun reportedHeight(vararg values: String?): Int? =
        values.firstNotNullOfOrNull { value ->
            val text = value.orEmpty().take(4096)
            explicitResolution.find(text)?.groupValues?.get(1)?.toIntOrNull()
                ?: dimensions.findAll(text).mapNotNull { match ->
                    val width = match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                    val height = match.groupValues[2].toIntOrNull() ?: return@mapNotNull null
                    height.takeIf { width in 100..16384 && it in 100..8640 }
                }.firstOrNull()
                ?: if (fourK.containsMatchIn(text)) 2160 else if (eightK.containsMatchIn(text)) 4320 else if (fullHd.containsMatchIn(text)) 1080 else null
        }

    /** Use explicit resolution from HTTP file names, not file size or bitrate. */
    fun contentDispositionHeight(header: String?): Int? {
        val value = header.orEmpty()
        val encoded = Regex("""(?i)(?:^|;)\s*filename\*\s*=\s*UTF-8'[^']*'([^;]+)""")
            .find(value)?.groupValues?.get(1)?.trim()?.trim('"')
        val decoded = encoded?.let {
            runCatching { java.net.URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }.getOrNull()
        }
        val plain = Regex("""(?i)(?:^|;)\s*filename\s*=\s*(?:"([^"]+)"|([^;]+))""")
            .find(value)?.let { it.groupValues[1].ifEmpty { it.groupValues[2].trim() } }
        return reportedHeight(decoded, plain)
    }

    fun hls(data: ByteArray): MediaQuality? {
        val prefix = data.copyOfRange(0, minOf(data.size, 32)).toString(Charsets.UTF_8)
        if (!prefix.trimStart('\uFEFF', ' ', '\n', '\r', '\t').startsWith("#EXTM3U")) return null
        val text = data.toString(Charsets.UTF_8).trimStart('\uFEFF', ' ', '\n', '\r')
        if (!text.startsWith("#EXTM3U")) return null
        val height = text.lineSequence().filter { it.startsWith("#EXT-X-STREAM-INF:") }
            .mapNotNull { hlsResolution.find(it.substringAfter(':'))?.groupValues?.get(2)?.toIntOrNull() }
            .filter { it in 100..8640 }.maxOrNull() ?: return null
        return MediaQuality(height, adaptive = true)
    }

    fun dash(data: ByteArray): MediaQuality? {
        val prefix = data.copyOfRange(0, minOf(data.size, 256)).toString(Charsets.UTF_8)
            .trimStart('\uFEFF', ' ', '\n', '\r', '\t')
        if (!prefix.startsWith("<MPD") && !prefix.startsWith("<?xml")) return null
        val text = data.toString(Charsets.UTF_8)
        if (!Regex("""<MPD(?:\s|>)""").containsMatchIn(text) || !text.contains("</MPD>")) return null
        val tag = Regex("""<(?:Representation|AdaptationSet)\s+[^>]*>""")
        val height = Regex("""\bheight\s*=\s*["'](\d{2,5})["']""")
        val width = Regex("""\bwidth\s*=\s*["'](\d{2,5})["']""")
        val maximum = tag.findAll(text).mapNotNull { match ->
            val w = width.find(match.value)?.groupValues?.get(1)?.toIntOrNull() ?: return@mapNotNull null
            val h = height.find(match.value)?.groupValues?.get(1)?.toIntOrNull() ?: return@mapNotNull null
            h.takeIf { w in 100..16384 && it in 100..8640 }
        }.maxOrNull() ?: return null
        return MediaQuality(maximum, adaptive = true)
    }

    private fun uint(data: ByteArray, at: Int, length: Int): Long {
        if (at < 0 || length !in 1..8 || at > data.size - length) return -1
        var value = 0L
        repeat(length) { value = (value shl 8) or (data[at + it].toLong() and 255L) }
        return value
    }
    private fun ascii(data: ByteArray, at: Int, length: Int): String =
        if (at < 0 || at > data.size - length) "" else String(data, at, length, Charsets.US_ASCII)

    fun isMp4(data: ByteArray) = ascii(data, 4, 4) == "ftyp"
    private data class Box(val type: String, val start: Int, val end: Int)
    private fun box(data: ByteArray, offset: Int, limit: Int): Box? {
        if (offset > limit - 8) return null
        val size = uint(data, offset, 4)
        val header = if (size == 1L) 16 else 8
        val total = when (size) {
            0L -> (limit - offset).toLong()
            1L -> uint(data, offset + 8, 8)
            else -> size
        }
        if (total < header || total > limit - offset) return null
        return Box(ascii(data, offset + 4, 4), offset + header, offset + total.toInt())
    }
    private fun boxes(data: ByteArray, start: Int, end: Int): List<Box> {
        val result = mutableListOf<Box>()
        var pos = start
        while (pos < end && result.size < 2048) {
            val item = box(data, pos, end) ?: break
            result.add(item)
            pos = item.end
        }
        return result
    }

    fun mp4(data: ByteArray, allowTail: Boolean = false): MediaQuality? {
        val movies = if (!allowTail) {
            if (!isMp4(data)) return null
            boxes(data, 0, data.size).filter { it.type == "moov" }
        } else {
            // A tail-range may begin midway through mdat. Validate candidate
            // moov box and its video-track structure before trusting dimensions.
            (4 until data.size - 4).asSequence()
                .filter { data[it] == 'm'.code.toByte() && ascii(data, it, 4) == "moov" }
                .mapNotNull { box(data, it - 4, data.size) }
                .filter { it.type == "moov" }.take(8).toList()
        }
        val height = movies.flatMap { movie ->
            boxes(data, movie.start, movie.end).filter { it.type == "trak" }.mapNotNull { track ->
                val children = boxes(data, track.start, track.end)
                val video = children.filter { it.type == "mdia" }.any { media ->
                    boxes(data, media.start, media.end).any {
                        it.type == "hdlr" && it.end - it.start >= 12 && ascii(data, it.start + 8, 4) == "vide"
                    }
                }
                if (!video) return@mapNotNull null
                // Read encoded sample-entry dimensions, not the display matrix in tkhd.
                children.filter { it.type == "mdia" }.flatMap { media ->
                    boxes(data, media.start, media.end).filter { it.type == "minf" }.flatMap { minf ->
                        boxes(data, minf.start, minf.end).filter { it.type == "stbl" }.flatMap { stbl ->
                            boxes(data, stbl.start, stbl.end).filter { it.type == "stsd" }.flatMap { stsd ->
                                boxes(data, stsd.start + 8, stsd.end).mapNotNull { entry ->
                                    if (entry.type !in setOf("avc1", "avc3", "hvc1", "hev1", "av01", "vp09", "vp08", "mp4v", "dvh1", "dvhe")
                                        || entry.end - entry.start < 78) return@mapNotNull null
                                    val width = uint(data, entry.start + 24, 2)
                                    val h = uint(data, entry.start + 26, 2).toInt()
                                    h.takeIf { width in 100L..16384L && it in 100..8640 }
                                }
                            }
                        }
                    }
                }.maxOrNull()
            }
        }.maxOrNull() ?: return null
        return MediaQuality(height)
    }

    // Matroska/WebM: EBML Tracks -> TrackEntry -> Video -> PixelHeight.
    private data class Element(val id: Long, val start: Int, val end: Int, val complete: Boolean)
    private fun element(data: ByteArray, pos: Int, end: Int): Element? {
        fun length(at: Int): Int {
            if (at >= end) return 0
            val v = data[at].toInt() and 255
            return (1..8).firstOrNull { v and (128 shr (it - 1)) != 0 } ?: 0
        }
        val idLen = length(pos)
        if (idLen !in 1..4 || pos + idLen >= end) return null
        val sizePos = pos + idLen
        val sizeLen = length(sizePos)
        if (sizeLen == 0 || sizePos + sizeLen > end) return null
        val id = uint(data, pos, idLen)
        val mask = (1L shl (7 * sizeLen)) - 1
        val size = uint(data, sizePos, sizeLen) and mask
        val start = sizePos + sizeLen
        // Segment/Tracks may extend beyond the bounded range; descend only into
        // available bytes. Values are checked for their exact lengths below.
        val finish = if (size == mask || size > end - start) end else start + size.toInt()
        return Element(id, start, finish, size != mask && size <= end - start)
    }
    private fun elements(data: ByteArray, start: Int, end: Int): List<Element> {
        val items = mutableListOf<Element>()
        var p = start
        while (p < end && items.size < 2048) {
            val e = element(data, p, end) ?: break
            items.add(e)
            if (e.end <= p) break
            p = e.end
        }
        return items
    }
    fun matroska(data: ByteArray): MediaQuality? {
        if (uint(data, 0, 4) != 0x1A45DFA3L) return null
        val segment = elements(data, 0, data.size).firstOrNull { it.id == 0x18538067L } ?: return null
        val tracks = elements(data, segment.start, segment.end).firstOrNull { it.id == 0x1654AE6BL } ?: return null
        val height = elements(data, tracks.start, tracks.end).filter { it.id == 0xAEL }.mapNotNull { track ->
            val fields = elements(data, track.start, track.end)
            val type = fields.firstOrNull { it.id == 0x83L } ?: return@mapNotNull null
            if (!type.complete || type.end - type.start !in 1..4 || uint(data, type.start, type.end - type.start) != 1L) return@mapNotNull null
            val video = fields.firstOrNull { it.id == 0xE0L } ?: return@mapNotNull null
            val values = elements(data, video.start, video.end)
            val h = values.firstOrNull { it.id == 0xBAL } ?: return@mapNotNull null
            val w = values.firstOrNull { it.id == 0xB0L } ?: return@mapNotNull null
            if (!w.complete || !h.complete || w.end - w.start !in 1..4 || h.end - h.start !in 1..4) return@mapNotNull null
            val width = uint(data, w.start, w.end - w.start)
            uint(data, h.start, h.end - h.start).toInt().takeIf { width in 100L..16384L && it in 100..8640 }
        }.maxOrNull() ?: return null
        return MediaQuality(height)
    }
}

/** Preserve provider text and replace only a trailing unknown-quality label. */
internal fun qualityDisplayName(base: String, label: String, unknownLabel: String): String {
    val unknown = setOf(unknownLabel.lowercase(), "unknown", "unknown quality", "غير معروف")
    if (base.trim().lowercase() in unknown) return label
    val suffix = base.substringAfterLast(" - ", "").trim()
    val clean = if (suffix.lowercase() in unknown) base.substringBeforeLast(" - ").trimEnd() else base
    return if (clean.contains(label, ignoreCase = true)) clean else "$clean - $label"
}
