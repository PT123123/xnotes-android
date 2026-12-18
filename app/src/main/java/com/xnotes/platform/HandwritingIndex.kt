package com.xnotes.platform

import android.content.Context
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.vision.digitalink.recognition.Ink
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognition
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognitionModel
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognitionModelIdentifier
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognizer
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognizerOptions
import com.google.mlkit.vision.digitalink.recognition.RecognitionContext
import com.google.mlkit.vision.digitalink.recognition.WritingArea
import com.xnotes.core.model.Document
import com.xnotes.core.model.Stroke
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** App-private search sidecar. It contains recognition output only; the .xnote bundle is read-only. */
class HandwritingIndex(context: Context) {
    // noBackupFilesDir keeps recognized note text out of Android Auto Backup as well as outside .xnote.
    private val file = File(context.applicationContext.noBackupFilesDir, "handwriting-index.json")
    private val lock = INDEX_LOCK

    data class Hit(val page: Int, val text: String, val confidence: Float, val x: Double, val y: Double) {
        val lowConfidence get() = confidence < LOW_CONFIDENCE
    }

    data class IndexedDocument(val uri: String, val modified: Long, val size: Long, val language: String, val pages: List<List<Hit>>)

    fun model(language: String): DigitalInkRecognitionModel {
        val tag = if (language == "zh") "zh-Hani-CN" else "en-US"
        val identifier = DigitalInkRecognitionModelIdentifier.fromLanguageTag(tag)
            ?: error("No handwriting model for $tag")
        return DigitalInkRecognitionModel.builder(identifier).build()
    }

    fun isDownloaded(language: String): Boolean = runCatching {
        Tasks.await(RemoteModelManager.getInstance().isModelDownloaded(model(language)))
    }.getOrDefault(false)

    fun download(language: String) {
        Tasks.await(RemoteModelManager.getInstance().download(model(language), DownloadConditions.Builder().build()))
    }

    fun clearIndex() = synchronized(lock) { rootCache = JSONObject(); file.delete() }

    /** Re-recognize one page, replacing only that page's private index entry. */
    fun retryPage(uri: String, modified: Long, size: Long, document: Document, pageIndex: Int, language: String) {
        val pages = cached(uri, modified, size, language)?.pages?.map { it.toMutableList() }?.toMutableList()
            ?: MutableList(document.pages.size) { mutableListOf() }
        while (pages.size < document.pages.size) pages.add(mutableListOf())
        pages.getOrNull(pageIndex)?.let { it.clear(); it.addAll(recognizePage(document, pageIndex, language)) }
        write(IndexedDocument(uri, modified, size, language, pages))
    }

    /** Mark a page as intentionally disabled, so search won't silently rebuild it on the next query. */
    fun disablePage(uri: String, modified: Long, size: Long, pageIndex: Int, pageCount: Int, language: String) {
        val pages = cached(uri, modified, size, language)?.pages?.map { it.toMutableList() }?.toMutableList()
            ?: MutableList(pageCount) { mutableListOf() }
        while (pages.size < pageCount) pages.add(mutableListOf())
        pages.getOrNull(pageIndex)?.let { it.clear() }
        write(IndexedDocument(uri, modified, size, language, pages))
    }

    fun searchOrIndex(uri: String, modified: Long, size: Long, query: String, language: String, load: () -> Document?): List<Hit> {
        val indexed = cached(uri, modified, size, language)
        val pages = if (indexed == null) {
            val document = load() ?: return emptyList()
            MutableList(document.pages.size) { mutableListOf<Hit>() }.also { out ->
                for (i in document.pages.indices) out[i].addAll(recognizePage(document, i, language))
                write(IndexedDocument(uri, modified, size, language, out))
            }
        } else indexed.pages
        return pages.flatten().filter { it.text.contains(query, ignoreCase = true) }
    }

    private fun recognizePage(document: Document, pageIndex: Int, language: String): List<Hit> {
        val page = document.pages.getOrNull(pageIndex) ?: return emptyList()
        val strokes = page.items.filterIsInstance<Stroke>().filter { it.sampleCount > 0 }
        if (strokes.isEmpty()) return emptyList()
        val groups = lineGroups(strokes)
        val recognizer = DigitalInkRecognition.getClient(DigitalInkRecognizerOptions.builder(model(language)).build())
        try {
            return groups.mapNotNull { line ->
                val ink = Ink.builder()
                line.strokes.forEach { stroke ->
                    val points = Ink.Stroke.builder()
                    for (i in 0 until stroke.sampleCount) {
                        points.addPoint(Ink.Point.create(stroke.xAt(i).toFloat(), stroke.yAt(i).toFloat(), stroke.tAt(i).toLong()))
                    }
                    ink.addStroke(points.build())
                }
                val box = line.bounds
                val context = RecognitionContext.builder()
                    .setWritingArea(WritingArea(maxOf(box.right, 1.0).toFloat(), maxOf(box.bottom, 1.0).toFloat()))
                    .build()
                val candidates = Tasks.await(recognizer.recognize(ink.build(), context)).candidates
                val best = candidates.firstOrNull()?.text?.trim()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
                // Text models do not expose calibrated scores. Mark alternatives as uncertain;
                // shape scores are model-specific and cannot safely be treated as text confidence.
                val confidence = if (candidates.size > 1) 0.55f else 0.85f
                Hit(pageIndex, best, confidence, box.center.x, box.center.y)
            }
        } finally {
            recognizer.close()
        }
    }

    private data class Line(val strokes: MutableList<Stroke>, var top: Double, var bottom: Double, var left: Double, var right: Double) {
        val bounds get() = com.xnotes.core.geometry.Rect(left, top, right, bottom)
    }

    private fun lineGroups(strokes: List<Stroke>): List<Line> {
        val sorted = strokes.map { it to it.bounds() }.sortedBy { it.second.center.y }
        val lines = ArrayList<Line>()
        for ((stroke, bounds) in sorted) {
            val line = lines.minByOrNull { kotlin.math.abs((it.top + it.bottom) / 2.0 - bounds.center.y) }
                ?.takeIf { kotlin.math.abs((it.top + it.bottom) / 2.0 - bounds.center.y) <= maxOf(18.0, (it.bottom - it.top) * 1.2, bounds.h * 1.2) }
            if (line == null) lines.add(Line(mutableListOf(stroke), bounds.top, bounds.bottom, bounds.left, bounds.right))
            else {
                line.strokes.add(stroke)
                line.top = minOf(line.top, bounds.top); line.bottom = maxOf(line.bottom, bounds.bottom)
                line.left = minOf(line.left, bounds.left); line.right = maxOf(line.right, bounds.right)
            }
        }
        return lines.sortedBy { it.top }.map { it.copy(strokes = it.strokes.sortedBy { s -> s.samples.firstOrNull()?.t ?: 0.0 }.toMutableList()) }
    }

    private fun cached(uri: String, modified: Long, size: Long, language: String): IndexedDocument? = synchronized(lock) {
        runCatching {
            val root = rootCache ?: JSONObject(file.takeIf(File::exists)?.readText() ?: "{}").also { rootCache = it }
            val row = root.optJSONObject(key(uri, language)) ?: return@synchronized null
            if (row.optLong("modified") != modified || row.optLong("size") != size || row.optString("language") != language) return@synchronized null
            val pages = row.optJSONArray("pages") ?: return@synchronized null
            IndexedDocument(uri, modified, size, language, (0 until pages.length()).map { pi ->
                val arr = pages.optJSONArray(pi) ?: JSONArray()
                (0 until arr.length()).mapNotNull { i ->
                    val h = arr.optJSONObject(i) ?: return@mapNotNull null
                    Hit(pi, h.optString("text"), h.optDouble("confidence", 0.0).toFloat(), h.optDouble("x"), h.optDouble("y"))
                }
            })
        }.getOrNull()
    }

    private fun write(doc: IndexedDocument) = synchronized(lock) {
        runCatching {
            val root = rootCache ?: JSONObject(file.takeIf(File::exists)?.readText() ?: "{}").also { rootCache = it }
            val pages = JSONArray().apply {
                doc.pages.forEach { hits -> put(JSONArray().apply {
                    hits.forEach { put(JSONObject().put("text", it.text).put("confidence", it.confidence.toDouble()).put("x", it.x).put("y", it.y)) }
                }) }
            }
            root.put(key(doc.uri, doc.language), JSONObject().put("modified", doc.modified).put("size", doc.size).put("language", doc.language).put("pages", pages))
            rootCache = root
            val temp = File(file.parentFile, "${file.name}.tmp")
            temp.writeText(root.toString())
            if (!temp.renameTo(file)) { file.writeText(root.toString()); temp.delete() }
        }
    }

    private fun key(uri: String, language: String): String = MessageDigest.getInstance("SHA-256")
        .digest("$uri|$language".toByteArray()).take(16).joinToString("") { "%02x".format(it) }

    companion object {
        private val INDEX_LOCK = Any()
        @Volatile private var rootCache: JSONObject? = null
        const val LOW_CONFIDENCE = 0.7f
    }
}
