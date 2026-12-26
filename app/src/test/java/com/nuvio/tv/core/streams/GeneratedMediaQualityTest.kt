package com.nuvio.tv.core.streams

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

class GeneratedMediaQualityTest {
    @Test fun readsRealEncodedMp4FromBoundedPrefix() {
        val path = System.getenv("FILMR_TEST_MEDIA")
        assumeTrue("Generated media is supplied by the JVM verification workflow", !path.isNullOrBlank())
        val bytes = File(requireNotNull(path)).inputStream().use { it.readNBytes(256 * 1024) }
        assertEquals(MediaQuality(720), MediaQualityParser.mp4(bytes))
    }
}
