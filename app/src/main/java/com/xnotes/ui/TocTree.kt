package com.xnotes.ui

import com.xnotes.platform.PdfOutlineEntry

/**
 * Folds a PDF outline's flat depth-first entry list into the rows the Contents tab shows, honouring
 * which sections the user has collapsed. Pure and JVM-testable; the composable only renders what
 * this returns.
 *
 * The outline arrives in document order (a pre-order walk), so an entry's children are the run of
 * deeper entries that follows it, ending at the first entry at or above its own level. Collapsing a
 * node hides that whole run regardless of how irregular the depths inside it are.
 */
object TocTree {

    /** One row the Contents tab draws. [index] is the entry's position in the source list. */
    data class Row(
        val index: Int,
        val entry: PdfOutlineEntry,
        /** True when a deeper entry follows, so the row carries a disclosure toggle. */
        val hasChildren: Boolean,
        /** Whether the children are shown; only meaningful when [hasChildren]. */
        val expanded: Boolean,
    )

    /**
     * The rows visible with [collapsed] (source indices of collapsed nodes) hidden away. Every
     * non-collapsed entry with children appears, so a deep section can always be reached one
     * disclosure at a time. Accepts any collection, so the composable can pass its snapshot list
     * directly and a toggle re-folds the tree in the same composition pass.
     */
    fun visible(entries: List<PdfOutlineEntry>, collapsed: Collection<Int>): List<Row> {
        val out = ArrayList<Row>(entries.size)
        // Levels strictly deeper than this belong to a collapsed section and are hidden; MAX_VALUE
        // when nothing is hidden, reset as soon as the walk leaves the collapsed subtree. Strictly,
        // because a level equal to the collapsed node's own is its sibling, not its child.
        var hideBelow = Int.MAX_VALUE
        for (i in entries.indices) {
            val level = entries[i].level
            if (level > hideBelow) continue
            hideBelow = Int.MAX_VALUE
            val hasChildren = i + 1 < entries.size && entries[i + 1].level > level
            // A leaf has nothing to fold, so the flag only matters on rows with children; it reads
            // as "not collapsed" everywhere for simplicity.
            val expanded = i !in collapsed
            out.add(Row(i, entries[i], hasChildren, expanded))
            if (hasChildren && !expanded) hideBelow = level
        }
        return out
    }
}
