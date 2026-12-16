package dev.adoreview

import org.junit.Assert.assertEquals
import org.junit.Test

class CardLayoutTest {
    @Test
    fun cardsNeverOverlapAndTheFocusedOneKeepsItsLine() {
        assertEquals(listOf(0, 100), placeCards(listOf(0, 100), listOf(50, 50), -1, 500, 5))
        assertEquals(listOf(45, 100, 155), placeCards(listOf(90, 100, 110), listOf(50, 50, 50), 1, 500, 5))
    }

    @Test
    fun focusedCardOnTheLastLineStaysVisible() {
        assertEquals(listOf(380), placeCards(listOf(480), listOf(120), 0, 500, 5))
        // Scrolled out of view: it leaves with its line.
        assertEquals(listOf(900), placeCards(listOf(900), listOf(120), 0, 500, 5))
    }
}
