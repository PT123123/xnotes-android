package com.xnotes.format

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SvgDiagnosticsTest {

    @Test fun malformedXmlIsNamedWithItsPosition() {
        val problem = SvgDiagnostics.diagnose("<svg><unclosed></svg>".toByteArray())
        assertEquals(SvgDiagnostics.Kind.MALFORMED, problem.kind)
        // The detail carries the parser's position, whatever the message text is.
        assertTrue("detail was: ${problem.detail}", Regex("line \\d+, column \\d+").containsMatchIn(problem.detail ?: ""))
    }

    @Test fun truncatedDocumentIsMalformed() {
        val full = "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"10\" height=\"10\"><rect width=\"5\" height=\"5\"/></svg>"
        val cut = full.toByteArray().copyOf(full.length / 2)
        assertEquals(SvgDiagnostics.Kind.MALFORMED, SvgDiagnostics.diagnose(cut).kind)
    }

    @Test fun nonSvgRootIsReportedAsSuch() {
        val problem = SvgDiagnostics.diagnose("<html><body>hi</body></html>".toByteArray())
        assertEquals(SvgDiagnostics.Kind.NOT_SVG, problem.kind)
        assertTrue(problem.detail?.contains("html") == true)
    }

    @Test fun plainTextIsMalformedNotNotSvg() {
        assertEquals(SvgDiagnostics.Kind.MALFORMED, SvgDiagnostics.diagnose("just some text".toByteArray()).kind)
    }

    @Test fun validSvgReachingTheRendererIsUnsupportedOnlyWhenTheRendererRefused() {
        // Diagnose stops at "the XML parses and the root is svg"; anything past that is the
        // renderer's call, so a healthy document comes back UNSUPPORTED with no detail.
        val svg = "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"4\" height=\"4\"/>"
        val problem = SvgDiagnostics.diagnose(svg.toByteArray())
        assertEquals(SvgDiagnostics.Kind.UNSUPPORTED, problem.kind)
        assertEquals(null, problem.detail)
    }
}
