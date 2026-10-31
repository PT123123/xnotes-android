package com.xnotes.platform

import android.util.Log
import android.util.LruCache
import com.xnotes.core.vector.VectorScene
import com.xnotes.format.SvgReader
import java.io.File

/**
 * Parsed vector documents by file path, for the GPU-resident canvas.
 *
 * A derived render artifact and never persisted: the bundle keeps the SVG file itself, and this is
 * rebuilt on demand. Count-bounded rather than byte-bounded, the same way [ImageDecoder]'s parsed
 * document cache is, since a scene has no cheap byte size. Image files are immutable temp files, so
 * the path alone is a sound key.
 *
 * Whatever the reader could not draw is logged once per file and reported to [onUnsupported], so
 * the host can name the gap in the interface rather than only in logcat: the infinite canvas skips
 * an unsupported construct rather than falling back to a raster, and a missing drop shadow should
 * be explained, not just visible.
 */
object VectorScenes {

    private val cache = LruCache<String, VectorScene>(4)
    private val reported = HashSet<String>()
    private val glyphs = AndroidGlyphOutliner()

    /**
     * Told once per parsed file whose scene draws only partially: [skipped] names the constructs
     * left out, [empty] means the pipeline could draw nothing at all. Called off the main thread
     * (parsing happens on the decode worker); the host hops if it needs to.
     */
    var onUnsupported: ((file: File, skipped: Set<String>, empty: Boolean) -> Unit)? = null

    /** The parsed scene for [file], or null when it is not a vector or will not read. */
    @Synchronized
    fun sceneFor(file: File): VectorScene? {
        val path = file.path
        cache.get(path)?.let { return it }
        if (!ImageDecoder.isVector(path)) return null
        val length = runCatching { file.length() }.getOrDefault(0L)
        if (length > MAX_BYTES) {
            Log.w(TAG, "svg not meshed, $length bytes is past the $MAX_BYTES parse ceiling: $path")
            return null
        }
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        val scene = SvgReader.parse(bytes, glyphs)
        cache.put(path, scene)
        report(file, scene)
        return scene
    }

    private fun report(file: File, scene: VectorScene) {
        if (!reported.add(file.path)) return
        if (scene.skipped.isNotEmpty()) {
            Log.w(TAG, "svg drawn without ${scene.skipped.joinToString(", ")}: $file")
        }
        if (scene.isEmpty) Log.w(TAG, "svg has nothing this pipeline can draw: $file")
        if (scene.skipped.isNotEmpty() || scene.isEmpty) {
            onUnsupported?.invoke(file, scene.skipped, scene.isEmpty)
        }
    }

    /** A ceiling on what is worth pulling through a DOM parser, which costs several times the file. */
    private const val MAX_BYTES = 12L shl 20

    private const val TAG = "VectorScenes"
}
