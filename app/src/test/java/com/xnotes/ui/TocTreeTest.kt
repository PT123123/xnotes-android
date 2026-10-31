package com.xnotes.ui

import com.xnotes.platform.PdfOutlineEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TocTreeTest {

    private fun e(title: String, page: Int, level: Int) = PdfOutlineEntry(title, page, level)

    private val book = listOf(
        e("Cover", 0, 0),
        e("Chapter 1", 1, 0),
        e("1.1 First", 2, 1),
        e("1.1.1 Deep", 3, 2),
        e("1.2 Second", 4, 1),
        e("Chapter 2", 5, 0),
        e("Appendix", 8, 0),
    )

    @Test fun everythingVisibleAndExpandedWhenNothingCollapsed() {
        val rows = TocTree.visible(book, emptySet())
        assertEquals(book.indices.toList(), rows.map { it.index })
        // Parents: Chapter 1 (1), 1.1 (2); the deepest entry and childless rows carry no toggle.
        assertEquals(listOf(1, 2), rows.filter { it.hasChildren }.map { it.index })
        assertTrue(rows.all { it.expanded })
    }

    @Test fun collapsingHidesTheWholeSubtreeIrregularDepthsIncluded() {
        val rows = TocTree.visible(book, setOf(1))
        // Chapter 1 stays; its 1.1, 1.1.1 and 1.2 descendants do not; Chapter 2 comes back.
        assertEquals(listOf(0, 1, 5, 6), rows.map { it.index })
        val chapter1 = rows.first { it.index == 1 }
        assertFalse(chapter1.expanded)
        assertTrue(chapter1.hasChildren)
    }

    @Test fun collapsingMidLevelHidesOnlyItsOwnBranch() {
        val rows = TocTree.visible(book, setOf(2))
        // 1.1.1 goes; its sibling 1.2 (same level as 1.1) stays.
        assertEquals(listOf(0, 1, 2, 4, 5, 6), rows.map { it.index })
    }

    @Test fun collapsingTheDeepestLevelHidesNothing() {
        val rows = TocTree.visible(book, setOf(3))
        assertEquals(book.indices.toList(), rows.map { it.index })
        // A leaf carries no toggle at all, so its flag is meaningless — only its presence matters.
        assertFalse(rows.first { it.index == 3 }.hasChildren)
    }

    @Test fun reExpandingRestoresEveryRow() {
        // Collapsing Chapter 1 already swallows 1.1 and its subtree, so {1, 2} folds the same set.
        val collapsed = TocTree.visible(book, setOf(1, 2)).map { it.index }
        assertEquals(listOf(0, 1, 5, 6), collapsed)
        assertEquals(book.indices.toList(), TocTree.visible(book, emptySet()).map { it.index })
    }

    @Test fun emptyOutlineAndSingleEntry() {
        assertTrue(TocTree.visible(emptyList(), emptySet()).isEmpty())
        val rows = TocTree.visible(listOf(e("Only", 0, 0)), emptySet())
        assertEquals(1, rows.size)
        assertFalse(rows[0].hasChildren)
        assertTrue(rows[0].expanded)
    }

    @Test fun unresolvableEntriesStillShow() {
        val entries = listOf(e("Goes nowhere", -1, 0), e("After", 2, 0))
        val rows = TocTree.visible(entries, emptySet())
        assertEquals(2, rows.size)
        assertFalse(rows[0].hasChildren)
    }
}
