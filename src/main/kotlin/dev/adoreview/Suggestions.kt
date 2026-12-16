package dev.adoreview

private val BLOCK = Regex("```suggestion[^\\n]*\\n(.*?)\\r?\\n?```", RegexOption.DOT_MATCHES_ALL)

/** The replacement proposed by a comment, or null. */
fun suggestionIn(comment: String): String? = BLOCK.find(comment)?.groupValues?.get(1)?.replace("\r\n", "\n")

fun suggestionBlock(code: String) = "```suggestion\n$code\n```"

/**
 * [text] with lines [start] to [end] (1-based) replaced, or null when these lines are no longer the
 * ones of [reviewed], the version the comment was written on.
 */
fun applySuggestion(text: String, reviewed: String, start: Int, end: Int, replacement: String): String? {
    val lines = text.split('\n').toMutableList()
    val expected = reviewed.split('\n')
    if (start < 1 || end < start || end > lines.size || end > expected.size) return null
    val range = lines.subList(start - 1, end)
    if (range != expected.subList(start - 1, end)) return null
    range.clear()
    if (replacement.isNotEmpty()) range.addAll(replacement.split('\n'))
    return lines.joinToString("\n")
}
