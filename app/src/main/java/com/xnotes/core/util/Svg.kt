package com.xnotes.core.util

import java.io.File

/**
 * Sniffs whether a file holds SVG markup. Every raster image format opens with a binary magic
 * number, so a leading '<' (after an optional UTF-8 BOM and whitespace) means vector markup.
 * Content-based on purpose: inserted images live in extension-less temp files.
 */
object Svg {

    /** How many leading bytes the sniff reads. */
    private const val SNIFF_LEN = 64

    fun isSvgFile(file: File): Boolean = runCatching {
        file.inputStream().use { input ->
            val head = ByteArray(SNIFF_LEN)
            val n = input.read(head)
            sniffs(if (n < 0) ByteArray(0) else if (n == SNIFF_LEN) head else head.copyOf(n))
        }
    }.getOrDefault(false)

    /** True when [head] — the first bytes of a file already in hand — opens as markup. */
    fun sniffs(head: ByteArray): Boolean {
        var i = 0
        if (head.size >= 3 && head[0] == 0xEF.toByte() && head[1] == 0xBB.toByte() && head[2] == 0xBF.toByte()) i = 3
        while (i < head.size && head[i].toInt().toChar().isWhitespace()) i++
        return i < head.size && head[i] == '<'.code.toByte()
    }
}
