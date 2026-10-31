package com.xnotes.platform

import android.content.Context
import com.xnotes.R
import com.xnotes.core.util.Svg
import com.xnotes.format.SvgDiagnostics

/**
 * The user-facing messages for SVG imports that fail or draw only partially. Import failures get a
 * specific diagnosis ([SvgDiagnostics]) instead of the generic image error, and a vector the
 * infinite canvas can only draw part of names what was left out — the gap should be explained, not
 * just visible.
 */
object SvgImport {

    /**
     * The message for an image insert that would not take: specific for SVG markup, the generic
     * image error for everything else (a corrupt PNG is not an SVG problem to diagnose).
     */
    fun errorMessage(context: Context, bytes: ByteArray): String {
        if (!Svg.sniffs(bytes)) return context.getString(R.string.err_read_image)
        val problem = SvgDiagnostics.diagnose(bytes)
        return when (problem.kind) {
            SvgDiagnostics.Kind.MALFORMED -> context.getString(R.string.err_svg_malformed, problem.detail ?: "")
            SvgDiagnostics.Kind.NOT_SVG -> context.getString(R.string.err_svg_not_svg, problem.detail ?: "")
            SvgDiagnostics.Kind.UNSUPPORTED -> context.getString(R.string.err_svg_unsupported)
        }
    }

    /**
     * The message for an SVG that placed but draws without parts of itself: [skipped] names the
     * constructs the pipeline does not render, [empty] means nothing at all was drawable.
     */
    fun partialMessage(context: Context, skipped: Set<String>, empty: Boolean): String = when {
        empty -> context.getString(R.string.err_svg_empty)
        skipped.isNotEmpty() -> context.getString(R.string.svg_drawn_without, skipped.joinToString(", "))
        else -> context.getString(R.string.err_svg_unsupported)
    }
}
