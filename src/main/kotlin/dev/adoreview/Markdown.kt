package dev.adoreview

/*
 * The part of Markdown that review comments use. Written by hand so that nothing from a comment can reach
 * the screen as raw HTML: an image tag would otherwise make the IDE load a remote address.
 */

sealed class MdBlock {
    data class Code(val language: String, val code: String) : MdBlock()
    data class Html(val html: String) : MdBlock()
}

private val FENCE = Regex("^\\s*```\\s*([\\w+#.-]*).*$")
private val HEADING = Regex("^(#{1,6})\\s+(.*)$")
private val BULLET = Regex("^\\s*[-*+]\\s+(.*)$")
private val NUMBERED = Regex("^\\s*\\d+[.)]\\s+(.*)$")
private val QUOTE = Regex("^\\s*>\\s?(.*)$")

fun markdownBlocks(text: String): List<MdBlock> {
    val blocks = mutableListOf<MdBlock>()
    val html = StringBuilder()
    var list: String? = null

    fun closeList() {
        list?.let { html.append("</$it>") }
        list = null
    }

    fun flush() {
        closeList()
        val out = html.toString().removeSuffix("<br>")
        if (out.isNotEmpty()) blocks += MdBlock.Html(out)
        html.clear()
    }

    val lines = text.replace("\r\n", "\n").split('\n')
    var i = 0
    while (i < lines.size) {
        val line = lines[i++]
        val fence = FENCE.matchEntire(line)
        if (fence != null) {
            flush()
            val code = mutableListOf<String>()
            while (i < lines.size && lines[i].trim() != "```") code += lines[i++]
            i++
            blocks += MdBlock.Code(fence.groupValues[1], code.joinToString("\n"))
            continue
        }
        val item = BULLET.matchEntire(line)?.let { "ul" to it.groupValues[1] }
            ?: NUMBERED.matchEntire(line)?.let { "ol" to it.groupValues[1] }
        if (item != null) {
            if (list != item.first) {
                closeList()
                list = item.first
                html.append("<$list>")
            }
            html.append("<li>${inline(item.second)}</li>")
            continue
        }
        closeList()
        val heading = HEADING.matchEntire(line)
        val quote = QUOTE.matchEntire(line)
        when {
            heading != null -> html.append("<b>${inline(heading.groupValues[2])}</b><br>")
            quote != null -> html.append("<blockquote><i>${inline(quote.groupValues[1])}</i></blockquote>")
            else -> html.append(inline(line)).append("<br>")
        }
    }
    flush()
    return blocks
}

private val SPAN = Regex("`([^`]+)`")
private val LINK = Regex("\\[([^\\]]+)]\\((https?://[^\\s)\"]+)\\)")
private val BOLD = Regex("\\*\\*(.+?)\\*\\*|(?<!\\w)__(.+?)__(?!\\w)")
private val ITALIC = Regex("(?<![*\\w])\\*(?![\\s*])(.+?)(?<![\\s*])\\*(?![*\\w])|(?<!\\w)_(?![\\s_])(.+?)(?<![\\s_])_(?!\\w)")
private val STRIKE = Regex("~~(.+?)~~")

private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

/** Code spans are cut out first: what they contain is shown as written. */
private fun inline(line: String): String {
    val out = StringBuilder()
    var from = 0
    for (span in SPAN.findAll(line)) {
        out.append(styles(line.substring(from, span.range.first)))
        out.append("<code>").append(escape(span.groupValues[1])).append("</code>")
        from = span.range.last + 1
    }
    return out.append(styles(line.substring(from))).toString()
}

private fun styles(text: String): String = escape(text)
    .replace(LINK) { "<a href=\"${it.groupValues[2]}\">${it.groupValues[1]}</a>" }
    .replace(BOLD) { "<b>${it.groupValues[1]}${it.groupValues[2]}</b>" }
    .replace(ITALIC) { "<i>${it.groupValues[1]}${it.groupValues[2]}</i>" }
    .replace(STRIKE) { "<s>${it.groupValues[1]}</s>" }

/** A fenced block, ready to paste in a comment. */
fun codeBlock(code: String, language: String = "") = "```$language\n$code\n```"
