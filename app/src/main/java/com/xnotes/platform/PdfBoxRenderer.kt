package com.xnotes.platform

import android.graphics.Bitmap
import android.graphics.Canvas
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.blend.BlendMode
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.graphics.state.RenderingMode
import com.tom_roush.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState
import com.tom_roush.pdfbox.util.Matrix
import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.ImageData
import com.xnotes.core.model.Rgba
import com.xnotes.core.pal.FillRule
import com.xnotes.core.pal.FontSpec
import com.xnotes.core.pal.Pen
import com.xnotes.core.pal.RasterSurface
import com.xnotes.core.pal.Renderer
import com.xnotes.core.pal.TextFlags
import java.io.ByteArrayInputStream
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import com.xnotes.core.pal.BlendMode as PalBlend

/**
 * A [Renderer] that writes **vector** PDF operators into a PdfBox content stream, so exported ink
 * and shapes stay as real paths and the imported PDF page underneath is never rasterized. One
 * instance draws the annotation layer of a single page; [PdfExporter] sets up the per-page mapping.
 *
 * Coordinates: the model paints in *content pixels* (top-left origin, y-down, page sized at the
 * document dpi). PDF user space is points (bottom-left origin, y-up), offset to the page's crop box.
 * Rather than push a flipped CTM — which would also mirror placed images and text — this maps every
 * point in software: `user = (ox + x·sx, oy + y·sy)` with `sx = +s, sy = −s, s = 72/dpi`.
 *
 * Vectorizable primitives (fills, strokes, images, and supported text glyphs) are emitted directly.
 * Effect-heavy items (neon glow, highlighter multiply, translucent ink) are rasterized by the
 * exporter and handed back as bitmaps via [drawItemBitmap]. Text glyphs missing from the embedded
 * font use that same bitmap path locally so they retain Android's fallback-font appearance.
 */
class PdfBoxRenderer(
    private val cs: PDPageContentStream,
    private val doc: PDDocument,
    ox: Double,
    oy: Double,
    s: Double,
) : Renderer {

    // Affine content→user mapping (translation + axis scale only; never rotation/shear — PAL §1).
    private var ox = ox
    private var oy = oy
    private var sx = s
    private var sy = -s
    private val stack = ArrayDeque<DoubleArray>()
    private val scaleAbs get() = (abs(sx) + abs(sy)) / 2.0

    private fun ux(x: Double): Float = (ox + x * sx).toFloat()
    private fun uy(y: Double): Float = (oy + y * sy).toFloat()

    // --- transform stack ---
    override fun save() {
        stack.addLast(doubleArrayOf(ox, oy, sx, sy))
        cs.saveGraphicsState()
    }

    override fun restore() {
        cs.restoreGraphicsState()
        stack.removeLastOrNull()?.let { ox = it[0]; oy = it[1]; sx = it[2]; sy = it[3] }
    }

    override fun saveLayerAlpha(bounds: Rect, alpha: Double) {
        save()
        cs.setGraphicsStateParameters(alphaState(alpha, null))
    }

    override fun saveLayerBlended(bounds: Rect, alpha: Double, blend: PalBlend) {
        save()
        val pdfBlend = when (blend) {
            PalBlend.MULTIPLY -> BlendMode.MULTIPLY
            PalBlend.SCREEN -> BlendMode.SCREEN
            PalBlend.SRC_OVER -> null
        }
        cs.setGraphicsStateParameters(alphaState(alpha, pdfBlend))
    }

    override fun translate(dx: Double, dy: Double) {
        ox += dx * sx
        oy += dy * sy
    }

    override fun scale(sxFactor: Double, syFactor: Double) {
        sx *= sxFactor
        sy *= syFactor
    }

    override fun clipRect(rect: Rect) {
        // Export draws unclipped: the PDF page already bounds its content and no vectorized item clips.
    }

    override fun clear() {
        // No meaningful "clear to transparent" on an append stream; unused by export.
    }

    // --- fills ---
    override fun fillBackground(rect: Rect, color: Rgba) = fillRect(rect, color)

    override fun fillRect(rect: Rect, color: Rgba) {
        setFill(color)
        rectPath(rect)
        cs.fill()
    }

    override fun fillPolygon(points: List<Pt>, color: Rgba, rule: FillRule) {
        if (points.size < 3) return
        setFill(color)
        polyPath(points, close = true)
        if (rule == FillRule.EVEN_ODD) cs.fillEvenOdd() else cs.fill()
    }

    override fun fillCircle(center: Pt, radius: Double, color: Rgba) =
        fillEllipse(center, radius, radius, color)

    override fun fillEllipse(center: Pt, rx: Double, ry: Double, color: Rgba) {
        if (rx <= 0.0 || ry <= 0.0) return
        setFill(color)
        ellipsePath(center, rx, ry)
        cs.fill()
    }

    // --- outlines ---
    override fun strokeRect(rect: Rect, pen: Pen) {
        applyPen(pen)
        rectPath(rect)
        cs.stroke()
    }

    override fun strokePolyline(points: List<Pt>, pen: Pen) {
        if (points.size < 2) return
        applyPen(pen)
        polyPath(points, close = false)
        cs.stroke()
    }

    override fun strokePolygon(points: List<Pt>, pen: Pen) {
        if (points.size < 2) return
        applyPen(pen)
        polyPath(points, close = true)
        cs.stroke()
    }

    override fun strokeEllipse(center: Pt, rx: Double, ry: Double, pen: Pen) {
        if (rx <= 0.0 || ry <= 0.0) return
        applyPen(pen)
        ellipsePath(center, rx, ry)
        cs.stroke()
    }

    // --- raster ---
    override fun drawRaster(raster: RasterSurface, dest: Rect, src: Rect?) {
        val bmp = (raster as? AndroidRasterSurface)?.bitmap ?: return
        if (bmp.isRecycled) return
        placeBitmap(bmp, dest, multiply = false)
    }

    // Inserted images embed as XObjects: decode the source (capped for file size/memory), apply the
    // stored quarter turn to the pixels, then place it like any other bitmap. A vector (SVG) source
    // has no native pixels, so it rasterizes at the placed size supersampled for print instead of at
    // the cap; the decode box is pre-swapped for quarter turns (dest already carries the turned box).
    override fun drawImage(image: ImageData, dest: Rect, orientation: Int, angle: Double) {
        if (dest.w <= 0.0 || dest.h <= 0.0) return
        val turned = orientation % 180 != 0
        val (reqW, reqH) = if (ImageDecoder.isVector(image.file.path)) {
            val w = (dest.w * abs(sx) * VECTOR_EXPORT_SCALE).toInt().coerceIn(1, EXPORT_CAP_PX)
            val h = (dest.h * abs(sy) * VECTOR_EXPORT_SCALE).toInt().coerceIn(1, EXPORT_CAP_PX)
            if (turned) h to w else w to h
        } else {
            EXPORT_CAP_PX to EXPORT_CAP_PX
        }
        var bmp = ImageDecoder.decodeSampledFile(image.file.path, reqW, reqH) ?: return
        val o = ((orientation % 360) + 360) % 360
        if (o != 0) {
            val m = android.graphics.Matrix().apply { postRotate(o.toFloat()) }
            bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        }
        if (angle == 0.0) placeBitmap(bmp, dest, multiply = false) else placeTurnedBitmap(bmp, dest, angle)
    }

    /**
     * Place a bitmap turned [angle] radians clockwise about [dest]'s centre, as a placement matrix
     * rather than a resampled bitmap, so the exported pixels are the source's own. The matrix maps
     * the unit square: content space is y-down and user space is y-up, so the page sees the turn
     * mirrored, which is the sign flip on the sine terms.
     */
    private fun placeTurnedBitmap(bmp: Bitmap, dest: Rect, angle: Double) {
        if (bmp.isRecycled) return
        val img = LosslessFactory.createFromImage(doc, bmp)
        val w = dest.w * abs(sx)
        val h = dest.h * abs(sy)
        val cx = ux(dest.centerX)
        val cy = uy(dest.centerY)
        val co = cos(angle)
        val sn = sin(angle)
        val matrix = Matrix(
            (w * co).toFloat(), (-w * sn).toFloat(),
            (h * sn).toFloat(), (h * co).toFloat(),
            (cx - w / 2.0 * co - h / 2.0 * sn).toFloat(),
            (cy + w / 2.0 * sn - h / 2.0 * co).toFloat(),
        )
        cs.drawImage(img, matrix)
    }

    /**
     * Place a pre-rendered item bitmap (an effect/text item the exporter rasterized) at its content
     * rect. [multiply] composites it with the page beneath via the Multiply blend mode — used for the
     * highlighter, so it tints the PDF/ink underneath instead of painting a flat translucent block.
     */
    fun drawItemBitmap(bmp: Bitmap, dest: Rect, multiply: Boolean) = placeBitmap(bmp, dest, multiply)

    override fun drawText(text: String, rect: Rect, font: FontSpec, color: Rgba, flags: TextFlags) {
        if (text.isEmpty() || rect.w <= 0.0) return
        val paint = AndroidText.textPaint(font, color.toArgb())
        val layout = AndroidText.layout(text, rect.w.toInt().coerceAtLeast(1), paint)
        for (line in 0 until layout.lineCount) {
            val start = layout.getLineStart(line)
            val end = layout.getLineEnd(line)
            val value = text.substring(start, end).trimEnd('\n', '\r')
            if (value.isNotEmpty()) {
                drawTextRun(
                    value,
                    rect.left + layout.getLineLeft(line),
                    rect.top + layout.getLineBaseline(line),
                    font,
                    color,
                )
            }
        }
    }

    /** Draw a pre-laid-out run on its baseline; unsupported glyphs retain the Android raster look. */
    override fun drawTextRun(text: String, x: Double, baseline: Double, font: FontSpec, color: Rgba) {
        if (text.isEmpty()) return
        val asset = FontCatalog.pdfAsset(font)
        val pdfFont = pdfFont(font, asset)
        if (canEncode(pdfFont, text)) {
            drawNativeTextRun(text, x, baseline, font, color, pdfFont, asset)
            return
        }

        val paint = AndroidText.textPaint(font, color.toArgb())
        var cursor = x
        var offset = 0
        var runStart = 0
        var runSupported: Boolean? = null
        while (offset < text.length) {
            val codePoint = text.codePointAt(offset)
            val end = offset + Character.charCount(codePoint)
            val piece = text.substring(offset, end)
            val supported = canEncode(pdfFont, piece)
            if (runSupported != null && runSupported != supported) {
                val chunk = text.substring(runStart, offset)
                if (runSupported) drawNativeTextRun(chunk, cursor, baseline, font, color, pdfFont, asset)
                else drawRasterTextRun(chunk, cursor, baseline, font, color)
                cursor += paint.measureText(chunk)
                runStart = offset
            }
            runSupported = supported
            offset = end
        }
        val chunk = text.substring(runStart)
        if (runSupported == true) drawNativeTextRun(chunk, cursor, baseline, font, color, pdfFont, asset)
        else drawRasterTextRun(chunk, cursor, baseline, font, color)
    }

    private fun canEncode(font: PDFont, text: String): Boolean = runCatching {
        font.encode(text)
        true
    }.getOrDefault(false)

    private fun drawNativeTextRun(
        text: String,
        x: Double,
        baseline: Double,
        font: FontSpec,
        color: Rgba,
        pdfFont: PDFont,
        asset: FontCatalog.PdfAsset?,
    ) {
        if (text.isEmpty()) return
        val paint = AndroidText.textPaint(font, color.toArgb())
        val targetWidth = paint.measureText(text) * abs(sx)
        val nativeWidth = runCatching { pdfFont.getStringWidth(text) / 1000.0 * font.pointSize }
            .getOrDefault(targetWidth)
        val horizontalScale = if (nativeWidth > 0.0) (targetWidth / nativeWidth * 100.0).coerceIn(25.0, 400.0) else 100.0
        cs.saveGraphicsState()
        try {
            cs.setGraphicsStateParameters(alphaState(color.a / 255.0, null))
            cs.beginText()
            cs.setFont(pdfFont, font.pointSize.toFloat().coerceAtLeast(0.1f))
            cs.setNonStrokingColor(color.r / 255f, color.g / 255f, color.b / 255f)
            if (asset?.fakeBold == true) {
                cs.setStrokingColor(color.r / 255f, color.g / 255f, color.b / 255f)
                cs.setLineWidth((font.pointSize / 36.0).toFloat().coerceAtLeast(0.15f))
                cs.setRenderingMode(RenderingMode.FILL_STROKE)
            } else {
                cs.setRenderingMode(RenderingMode.FILL)
            }
            cs.setHorizontalScaling(horizontalScale.toFloat())
            val tx = ux(x)
            val ty = uy(baseline)
            if (asset?.fakeItalic == true) {
                cs.setTextMatrix(Matrix(1f, 0f, 0.25f, 1f, tx, ty))
            } else {
                cs.setTextMatrix(Matrix.getTranslateInstance(tx, ty))
            }
            cs.showText(text)
            cs.endText()
        } finally {
            cs.restoreGraphicsState()
        }
    }

    private fun pdfFont(spec: FontSpec, asset: FontCatalog.PdfAsset?): PDFont {
        val key = "${spec.face.id}/${spec.bold}/${spec.italic}"
        synchronized(FONTS) {
            val fonts = FONTS.getOrPut(doc) { HashMap() }
            fonts[key]?.get()?.let { return it }
            val loaded = asset?.let {
                runCatching { PDType0Font.load(doc, ByteArrayInputStream(it.bytes), true) }.getOrNull()
            } ?: standardFont(spec)
            fonts[key] = WeakReference(loaded)
            return loaded
        }
    }

    private fun standardFont(spec: FontSpec): PDFont = when (spec.face) {
        com.xnotes.core.pal.FontFace.SERIF -> when {
            spec.bold && spec.italic -> PDType1Font.TIMES_BOLD_ITALIC
            spec.bold -> PDType1Font.TIMES_BOLD
            spec.italic -> PDType1Font.TIMES_ITALIC
            else -> PDType1Font.TIMES_ROMAN
        }
        com.xnotes.core.pal.FontFace.MONO -> when {
            spec.bold && spec.italic -> PDType1Font.COURIER_BOLD_OBLIQUE
            spec.bold -> PDType1Font.COURIER_BOLD
            spec.italic -> PDType1Font.COURIER_OBLIQUE
            else -> PDType1Font.COURIER
        }
        else -> when {
            spec.bold && spec.italic -> PDType1Font.HELVETICA_BOLD_OBLIQUE
            spec.bold -> PDType1Font.HELVETICA_BOLD
            spec.italic -> PDType1Font.HELVETICA_OBLIQUE
            else -> PDType1Font.HELVETICA
        }
    }

    private fun drawRasterTextRun(text: String, x: Double, baseline: Double, font: FontSpec, color: Rgba) {
        val paint = AndroidText.textPaint(font, color.toArgb())
        val fm = paint.fontMetrics
        val w = kotlin.math.ceil(paint.measureText(text) + 2f).toInt().coerceAtLeast(1)
        val h = kotlin.math.ceil(fm.descent - fm.ascent + 2f).toInt().coerceAtLeast(1)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(bmp).drawText(text, 1f, 1f - fm.ascent, paint)
        placeBitmap(bmp, Rect(x, baseline + fm.ascent, w.toDouble(), h.toDouble()), multiply = false)
        bmp.recycle()
    }

    private fun placeBitmap(bmp: Bitmap, dest: Rect, multiply: Boolean) {
        if (bmp.isRecycled || dest.w <= 0.0 || dest.h <= 0.0) return
        val img = LosslessFactory.createFromImage(doc, bmp)
        val llx = ux(dest.left)
        val lly = uy(dest.bottom) // largest content-y maps to the smallest user-y → lower-left corner
        val w = (dest.w * abs(sx)).toFloat()
        val h = (dest.h * abs(sy)).toFloat()
        if (multiply) {
            cs.saveGraphicsState()
            cs.setGraphicsStateParameters(PDExtendedGraphicsState().apply { blendMode = BlendMode.MULTIPLY })
            cs.drawImage(img, llx, lly, w, h)
            cs.restoreGraphicsState()
        } else {
            cs.drawImage(img, llx, lly, w, h)
        }
    }

    // --- helpers ---
    private fun setFill(c: Rgba) {
        cs.setNonStrokingColor(c.r / 255f, c.g / 255f, c.b / 255f)
    }

    private fun applyPen(pen: Pen) {
        cs.setStrokingColor(pen.color.r / 255f, pen.color.g / 255f, pen.color.b / 255f)
        // Widths/dashes are content-px lengths; no CTM scale is applied, so convert to points here.
        cs.setLineWidth((pen.width * scaleAbs).toFloat().coerceAtLeast(0.05f))
        cs.setLineCapStyle(1) // round
        cs.setLineJoinStyle(1) // round
        if (pen.dashed) {
            val on = (pen.dashOn * scaleAbs).toFloat().coerceAtLeast(0.1f)
            val off = (pen.dashGap * scaleAbs).toFloat().coerceAtLeast(0.1f)
            cs.setLineDashPattern(floatArrayOf(on, off), 0f)
        } else {
            cs.setLineDashPattern(floatArrayOf(), 0f)
        }
    }

    private fun rectPath(rect: Rect) {
        cs.moveTo(ux(rect.left), uy(rect.top))
        cs.lineTo(ux(rect.right), uy(rect.top))
        cs.lineTo(ux(rect.right), uy(rect.bottom))
        cs.lineTo(ux(rect.left), uy(rect.bottom))
        cs.closePath()
    }

    private fun polyPath(points: List<Pt>, close: Boolean) {
        cs.moveTo(ux(points[0].x), uy(points[0].y))
        for (i in 1 until points.size) cs.lineTo(ux(points[i].x), uy(points[i].y))
        if (close) cs.closePath()
    }

    private fun ellipsePath(center: Pt, rx: Double, ry: Double) {
        val k = 0.5522847498307936 // cubic-Bézier circle constant
        val cx = center.x
        val cy = center.y
        fun curve(x1: Double, y1: Double, x2: Double, y2: Double, x3: Double, y3: Double) =
            cs.curveTo(ux(x1), uy(y1), ux(x2), uy(y2), ux(x3), uy(y3))
        cs.moveTo(ux(cx + rx), uy(cy))
        curve(cx + rx, cy + ry * k, cx + rx * k, cy + ry, cx, cy + ry)
        curve(cx - rx * k, cy + ry, cx - rx, cy + ry * k, cx - rx, cy)
        curve(cx - rx, cy - ry * k, cx - rx * k, cy - ry, cx, cy - ry)
        curve(cx + rx * k, cy - ry, cx + rx, cy - ry * k, cx + rx, cy)
        cs.closePath()
    }

    private fun alphaState(alpha: Double, blend: BlendMode?): PDExtendedGraphicsState {
        val a = alpha.coerceIn(0.0, 1.0).toFloat()
        return PDExtendedGraphicsState().apply {
            nonStrokingAlphaConstant = a
            strokingAlphaConstant = a
            if (blend != null) blendMode = blend
        }
    }

    companion object {
        private val FONTS = WeakHashMap<PDDocument, MutableMap<String, WeakReference<PDFont>>>()
        /** Long-edge cap (px) for an exported image XObject: keeps detail without ballooning the PDF. */
        private const val EXPORT_CAP_PX = 4096

        // Vector images rasterize at 4 px per PDF point (288 dpi), a print-quality density.
        private const val VECTOR_EXPORT_SCALE = 4.0
    }
}
