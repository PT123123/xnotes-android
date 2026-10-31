package com.xnotes.core.util

import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * A shared generation prevents another pane or an old render from restoring discarded thumbnails.
 *
 * Bounded twice over: at most [maxFiles] files **and** at most [maxBytes] of PNG payload, so neither
 * a folder of many documents nor a handful of large ones can grow the cache without limit. The
 * oldest-modified files go first (the least-recently rendered), the caps are enforced after every
 * [store] and once when the cache is opened, so a directory left oversized by an older version
 * converges to the caps even if nothing new is ever stored. Byte sizes are taken from the files
 * themselves, and a lone file larger than the whole budget is evicted like any other — a thumbnail
 * that big has no business being cached.
 */
class ThumbnailCacheFiles(
    private val dir: File,
    private val format: Int,
    private val maxFiles: Int = 256,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
) {
    private class State {
        var theme: String? = null
        var generation = 0L
    }

    private val state = states.getOrPut(dir.canonicalPath) { State() }

    init {
        // One sweep at open: a cache written before a cap existed (or by a crashed run) is brought
        // under both caps right away instead of whenever the next store happens to land.
        runCatching { enforceCaps() }
    }

    fun useTheme(theme: String): Long = synchronized(state) {
        val signature = "$format\n$theme"
        if (state.theme != signature) {
            state.generation++
            state.theme = signature
            runCatching {
                val mark = File(dir, MARK)
                if (!mark.exists() || mark.readText() != signature) {
                    dir.listFiles()?.forEach { it.delete() }
                    dir.mkdirs()
                    mark.writeText(signature)
                }
            }
        }
        state.generation
    }

    fun isCurrent(generation: Long): Boolean = synchronized(state) {
        state.theme != null && state.generation == generation
    }

    fun <T> load(uri: String, generation: Long, read: (File) -> T?): T? = synchronized(state) {
        if (!isCurrent(generation)) return@synchronized null
        val file = File(dir, "${key(uri)}.png")
        if (!file.exists()) return@synchronized null
        runCatching { read(file) }.getOrNull()
    }

    fun store(uri: String, generation: Long, write: (File) -> Unit) = synchronized(state) {
        if (!isCurrent(generation)) return@synchronized
        runCatching {
            dir.mkdirs()
            write(File(dir, "${key(uri)}.png"))
            enforceCaps()
        }
        Unit
    }

    fun remove(uri: String) = synchronized(state) {
        removeFile(File(dir, "${key(uri)}.png"))
    }

    fun prune(keep: Set<String>) = synchronized(state) {
        runCatching {
            val keys = keep.mapTo(HashSet()) { key(it) }
            dir.listFiles()?.forEach { file ->
                if (file.name != MARK && file.name.substringBeforeLast('.') !in keys) file.delete()
            }
        }
        Unit
    }

    /**
     * Evict oldest-modified-first while either cap is exceeded, so what stays is the most recently
     * rendered thumbnail within budget. Never touches the [MARK] signature file.
     */
    private fun enforceCaps() {
        val pngs = dir.listFiles { f -> f.name.endsWith(".png") }.orEmpty()
        if (pngs.isEmpty()) return
        val oldestFirst = pngs.sortedBy { it.lastModified() }
        var bytes = oldestFirst.sumOf { it.length() }
        var count = oldestFirst.size
        for (file in oldestFirst) {
            if (count <= maxFiles && bytes <= maxBytes) break
            bytes -= file.length()
            count--
            removeFile(file)
        }
    }

    private fun removeFile(file: File) {
        runCatching { file.delete() }
        runCatching { File(dir, "${file.nameWithoutExtension}.txt").delete() }
    }

    private fun key(uri: String): String =
        MessageDigest.getInstance("SHA-256").digest(uri.toByteArray()).joinToString("") { "%02x".format(it) }.take(32)

    private companion object {
        const val MARK = "format"

        /** Default ceiling on the cache's total PNG payload, across all files. */
        const val DEFAULT_MAX_BYTES = 32L * 1024 * 1024

        val states = ConcurrentHashMap<String, State>()
    }
}
