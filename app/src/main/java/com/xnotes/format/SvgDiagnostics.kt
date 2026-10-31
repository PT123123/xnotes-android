package com.xnotes.format

import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.xml.sax.SAXParseException

/**
 * Names the specific reason a file that sniffs as SVG will not import, so the message says
 * "invalid XML at line 4, column 9" or "not SVG markup" instead of a generic image error.
 *
 * Pure and JVM-testable: the same DOM setup [SvgReader] uses, minus the SVG walk. A file that
 * parses as XML with an `<svg>` root but still failed the platform renderer gets [Kind.UNSUPPORTED]
 * — the one case where no more specific cause is available off the shelf.
 */
object SvgDiagnostics {

    enum class Kind {
        /** The bytes are not well-formed XML at all. */
        MALFORMED,

        /** Well-formed XML, but the root element is not `<svg>`. */
        NOT_SVG,

        /** Valid SVG markup that the platform's renderer still refused. */
        UNSUPPORTED,
    }

    class Problem(val kind: Kind, /** Human-readable cause; positioned for [Kind.MALFORMED]. */
                  val detail: String? = null)

    fun diagnose(bytes: ByteArray): Problem {
        val root = runCatching {
            DocumentBuilderFactory.newInstance()
                .apply {
                    isNamespaceAware = true
                    runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
                    runCatching { isExpandEntityReferences = false }
                }
                .newDocumentBuilder()
                .parse(ByteArrayInputStream(bytes))
                .documentElement
        }.getOrElse { e ->
            return Problem(Kind.MALFORMED, describe(e))
        } ?: return Problem(Kind.NOT_SVG, "the document has no root element")
        if (root.localName != "svg") return Problem(Kind.NOT_SVG, "the root element is <${root.localName}>")
        return Problem(Kind.UNSUPPORTED)
    }

    /**
     * A one-line cause for a parse failure, with the position when the parser reported one —
     * "line 4, column 9: not well-formed". Walks the cause chain, since builders wrap the parse
     * exception of the underlying reader.
     */
    private fun describe(e: Throwable): String {
        var t: Throwable? = e
        while (t != null) {
            if (t is SAXParseException) {
                val reason = t.message?.trim().orEmpty().ifEmpty { "invalid XML" }
                return "line ${t.lineNumber}, column ${t.columnNumber}: $reason"
            }
            t = t.cause
        }
        return e.message?.trim()?.take(160).takeUnless { it.isNullOrEmpty() } ?: "invalid XML"
    }
}
