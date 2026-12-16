package dev.adoreview

/**
 * Vertical positions of the comment cards, in column coordinates. Each card wants to be at [tops], next to its line,
 * and cards never overlap. The [focus] card (-1 for none) keeps its line, or moves up just enough to stay visible
 * in a column of [viewHeight]; its neighbours make room.
 */
fun placeCards(tops: List<Int>, heights: List<Int>, focus: Int, viewHeight: Int, gap: Int): List<Int> {
    val y = tops.toMutableList()
    val pivot = focus.coerceAtLeast(0)
    if (y.isEmpty()) return y
    if (focus >= 0 && tops[focus] in 0 until viewHeight) {
        y[focus] = minOf(tops[focus], viewHeight - heights[focus]).coerceAtLeast(0)
    }
    for (i in pivot - 1 downTo 0) y[i] = minOf(tops[i], y[i + 1] - heights[i] - gap)
    for (i in pivot + 1 until y.size) y[i] = maxOf(tops[i], y[i - 1] + heights[i - 1] + gap)
    return y
}
