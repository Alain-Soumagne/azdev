package dev.adoreview

import org.junit.Assert.assertEquals
import org.junit.Test

class MarkdownTest {
    @Test
    fun `code fences are kept as written, the rest is formatted`() {
        val blocks = markdownBlocks("Use **this** `a<b>`:\n```kotlin\nval x = 1 < 2\n```\n- one\n- two")
        assertEquals(
            listOf(
                MdBlock.Html("Use <b>this</b> <code>a&lt;b&gt;</code>:"),
                MdBlock.Code("kotlin", "val x = 1 < 2"),
                MdBlock.Html("<ul><li>one</li><li>two</li></ul>"),
            ), blocks
        )
    }

    @Test
    fun `no raw html and no image gets through`() {
        val html = (markdownBlocks("<img src=\"http://x/y.png\"> ![a](http://x/y.png)").single() as MdBlock.Html).html
        assertEquals(false, "<img" in html)
    }

    @Test
    fun `underscores inside names stay, an unclosed fence is code`() {
        assertEquals(listOf(MdBlock.Html("my_var_name and <i>this</i>")), markdownBlocks("my_var_name and _this_"))
        assertEquals(listOf(MdBlock.Code("suggestion", "a\nb")), markdownBlocks("```suggestion\na\nb"))
    }
}
