package com.nuvio.tv.core.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CatalogTitleTranslationTest {
    @Test
    fun `popular series keeps the media type separate`() {
        val parts = splitCatalogueTitle("Popular - مسلسل")
        assertEquals("الأكثر شعبية - مسلسل", parts.withHeading(requireNotNull(knownCatalogueHeading(parts.heading))))
    }

    @Test
    fun `featured movie headings translate even with mixed scripts`() {
        for (title in listOf("Featured - فيلم", "Featured - Movie")) {
            val parts = splitCatalogueTitle(title)
            assertEquals("مختارات - فيلم", parts.withHeading(requireNotNull(knownCatalogueHeading(parts.heading))))
        }
    }

    @Test
    fun `unrecognized hyphenated names are not split`() {
        val title = "Science - Fiction"
        assertEquals(title, splitCatalogueTitle(title).heading)
        assertNull(splitCatalogueTitle(title).type)
    }

    @Test
    fun `long headings use only the final known media type`() {
        val parts = splitCatalogueTitle("Action - Adventure - Movies")
        assertEquals("Action - Adventure", parts.heading)
        assertEquals("أفلام", parts.type)
    }

    @Test
    fun `known catalogue headings are deterministic and unknown names preserved`() {
        assertEquals("المسلسلات الأكثر شعبية", localizeCatalogueTitle("Popular - مسلسل"))
        assertEquals("أفلام مختارة", localizeCatalogueTitle("Featured - فيلم"))
        assertEquals("الأفلام الرائجة الآن", localizeCatalogueTitle("Trending - Movie"))
        assertEquals("المسلسلات التي تُعرض الآن", localizeCatalogueTitle("On the Air - Series"))
        assertEquals("أعلى المسلسلات تقييماً", localizeCatalogueTitle("Top Rated - مسلسل"))
        assertEquals("مسلسلات نتفلكس", localizeCatalogueTitle("Netflix - Series"))
        assertEquals("أفلام نتفلكس", localizeCatalogueTitle("Netflix - Movie"))
        assertEquals("My Custom Collection - فيلم", localizeCatalogueTitle("My Custom Collection - Movie"))
        assertEquals("Science - Fiction", localizeCatalogueTitle("Science - Fiction"))
    }
}
