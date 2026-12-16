package dev.adoreview

import org.junit.Assert.assertEquals
import org.junit.Test

class TagsTest {
    @Test
    fun readsLightweightAndAnnotatedTags() {
        val output = "v2\u0000aaa1111\u0000bbb2222\u00002026-01-02\u0000Release 2\n" +
                "v1\u0000ccc3333\u0000\u00002026-01-01\u0000Initial import\n"
        assertEquals(
            listOf(Tag("v2", "bbb2222", "2026-01-02", "Release 2"), Tag("v1", "ccc3333", "2026-01-01", "Initial import")),
            parseTags(output),
        )
    }
}
