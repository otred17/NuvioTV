package com.nuvio.tv.core.streams

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer

class MediaQualityParserTest {
    @Test fun hlsUsesHighestDeclaredHeight() {
        val playlist = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1000000,RESOLUTION=640x360
            low.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=8000000,RESOLUTION=1920x1080
            high.m3u8
        """.trimIndent()
        assertEquals(MediaQuality(1080, adaptive = true), MediaQualityParser.hls(playlist.toByteArray()))
    }

    @Test fun mediaPlaylistAndBitrateDoNotGuessResolution() {
        assertNull(MediaQualityParser.hls("#EXTM3U\n#EXTINF:8,\nsegment.ts".toByteArray()))
        assertNull(MediaQualityParser.hls("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=9000000\nvideo.m3u8".toByteArray()))
        assertNull(MediaQualityParser.reportedHeight("Episode 1080", "HD", "1.5 GB"))
    }

    @Test fun explicitFullHdWithoutGuessingGenericHd() {
        assertEquals(1080, MediaQualityParser.reportedHeight("Full HD"))
        assertEquals(1080, MediaQualityParser.reportedHeight("FHD"))
        assertNull(MediaQualityParser.reportedHeight("HD"))
        assertNull(MediaQualityParser.reportedHeight("FHDTV"))
    }

    @Test fun contentDispositionUsesActualFileName() {
        assertEquals(1080, MediaQualityParser.contentDispositionHeight(
            "attachment; filename=\"Episode [1080p].mkv\""))
        assertEquals(720, MediaQualityParser.contentDispositionHeight(
            "attachment; filename*=UTF-8''Episode%20%5B720p%5D.mp4"))
        assertEquals(1080, MediaQualityParser.reportedHeight("video.1920x1080.mp4"))
        assertEquals(360, MediaQualityParser.reportedHeight("file.640×360.mp4"))
        assertNull(MediaQualityParser.contentDispositionHeight("attachment; filename=\"Episode 1080.mkv\""))
        assertNull(MediaQualityParser.contentDispositionHeight("attachment; filename=\"Episode HD 300MB.mkv\""))
        assertNull(MediaQualityParser.contentDispositionHeight("attachment; size=1080p"))
    }

    private fun box(type: String, body: ByteArray): ByteArray =
        ByteBuffer.allocate(8 + body.size).putInt(8 + body.size)
            .put(type.toByteArray(Charsets.US_ASCII)).put(body).array()

    @Test fun mp4RequiresVideoSampleEntryAndReadsEncodedHeight() {
        val entry = ByteArray(78)
        ByteBuffer.wrap(entry).putShort(24, 1920.toShort()).putShort(26, 1080.toShort())
        val stsd = box("stsd", ByteArray(8) + box("avc1", entry))
        val minf = box("minf", box("stbl", stsd))
        val handler = box("hdlr", ByteArray(8) + "vide".toByteArray())
        val moov = box("moov", box("trak", box("mdia", handler + minf)))
        val sample = box("ftyp", "isom".toByteArray()) + moov
        assertEquals(MediaQuality(1080), MediaQualityParser.mp4(sample))
        assertEquals(MediaQuality(1080), MediaQualityParser.mp4(ByteArray(23) + moov, allowTail = true))
        assertNull(MediaQualityParser.mp4(sample.copyOf(sample.size - 10)))
        assertNull(MediaQualityParser.mp4(box("ftyp", ByteArray(4)) + box("mdat", moov)))
    }

    private fun ebml(id: ByteArray, bytes: ByteArray): ByteArray {
        require(bytes.size < 127)
        return id + byteArrayOf((0x80 or bytes.size).toByte()) + bytes
    }
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun matroskaRequiresVideoTrackAndCompleteDimensions() {
        val pixels = ebml(hex("B0"), hex("0500")) + ebml(hex("BA"), hex("02D0"))
        val track = ebml(hex("AE"), ebml(hex("83"), hex("01")) + ebml(hex("E0"), pixels))
        val sample = ebml(hex("1A45DFA3"), byteArrayOf()) +
            ebml(hex("18538067"), ebml(hex("1654AE6B"), track))
        assertEquals(MediaQuality(720), MediaQualityParser.matroska(sample))
        assertNull(MediaQualityParser.matroska(sample.copyOf(sample.size - 1)))
    }

    @Test fun labelsKeepProviderNameAndAvoidDuplicateQuality() {
        assertEquals("PixelDrain - 1080p", qualityDisplayName("PixelDrain - غير معروف", "1080p", "غير معروف"))
        assertEquals("PixelDrain - 1080p", qualityDisplayName("PixelDrain - 1080p", "1080p", "Unknown"))
        assertEquals("PixelDrain - حتى 720p", qualityDisplayName("PixelDrain - Unknown", "حتى 720p", "غير معروف"))
        assertEquals(2160, MediaQualityParser.reportedHeight("Movie.4K.mkv"))
    }
}
