package com.xnotes.platform

import com.xnotes.core.FakeImageCodec
import com.xnotes.core.infinite.InfiniteDocument
import com.xnotes.core.infinite.Waypoint
import com.xnotes.format.CanvasCodec
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CanvasSessionStoreTest {

    private fun codec() = CanvasCodec(FakeImageCodec())
    private fun tempDir(): File = Files.createTempDirectory("xnotes-canvas-session").toFile()
    private fun imageDir(): File = Files.createTempDirectory("xnotes-canvas-img").toFile()

    private fun document() = InfiniteDocument(dpi = 96).apply {
        path = "content://com.xnotes/canvas"
        displayName = "Sketch.xcanvas"
        dirty = true
        lastView = Waypoint("", 120.5, 340.25, 2.0)
    }

    @Test fun roundTripsDocumentAndIdentity() {
        val dir = tempDir()
        CanvasSessionStore(dir, codec(), imageDir()).save(document(), writeDocument = true)

        val loaded = CanvasSessionStore(dir, codec(), imageDir()).load()!!
        assertEquals("content://com.xnotes/canvas", loaded.path)
        assertEquals("Sketch.xcanvas", loaded.displayName)
        assertTrue(loaded.dirty)
        assertEquals(120.5, loaded.lastView?.cx!!, 1e-9)
        assertEquals(2.0, loaded.lastView?.zoom!!, 1e-9)
    }

    @Test fun loadReturnsNullWhenNoSession() {
        assertNull(CanvasSessionStore(tempDir(), codec(), imageDir()).load())
    }

    @Test fun corruptBundleIsQuarantinedAndLoadsNothing() {
        val dir = tempDir()
        val store = CanvasSessionStore(dir, codec(), imageDir())
        store.save(document(), writeDocument = true)
        // Corrupt the manifest: enough zip structure to open, garbage inside.
        File(dir, "canvas.xcanvas").writeBytes("this is not a zip bundle at all".toByteArray())

        assertNull(store.load())
        // The bad record is out of the way, kept for diagnosis, and no longer shadows anything.
        assertTrue(File(dir, "canvas.xcanvas.corrupt").isFile)
        assertFalse(File(dir, "canvas.xcanvas").exists())
        // The sidecar record pointed at the quarantined canvas; it was reset with it.
        assertEquals("{}", File(dir, "canvas-session.json").readText())
    }

    @Test fun aSaveAfterQuarantineStartsClean() {
        val dir = tempDir()
        val store = CanvasSessionStore(dir, codec(), imageDir())
        store.save(document(), writeDocument = true)
        File(dir, "canvas.xcanvas").writeBytes("garbage".toByteArray())
        assertNull(store.load())

        // The next session save replaces the quarantine and loads back cleanly.
        store.save(document(), writeDocument = true)
        val loaded = CanvasSessionStore(dir, codec(), imageDir()).load()
        assertNotNull(loaded)
        assertEquals("Sketch.xcanvas", loaded?.displayName)
    }

    @Test fun corruptSidecarStillLoadsTheDocument() {
        val dir = tempDir()
        CanvasSessionStore(dir, codec(), imageDir()).save(document(), writeDocument = true)
        File(dir, "canvas-session.json").writeText("{not json")
        // The bundle is fine; only the identity sidecar was unreadable, so the canvas loads
        // (at its in-document view) with no path/display name.
        val loaded = CanvasSessionStore(dir, codec(), imageDir()).load()
        assertNotNull(loaded)
        assertNull(loaded?.path)
        // ...and the unreadable sidecar was quarantined beside itself.
        assertTrue(File(dir, "canvas-session.json.corrupt").isFile)
    }

    @Test fun clearRemovesEverything() {
        val dir = tempDir()
        val store = CanvasSessionStore(dir, codec(), imageDir())
        store.save(document(), writeDocument = true)
        store.clear()
        assertNull(store.load())
        assertFalse(File(dir, "canvas.xcanvas").exists())
    }

    @Test fun viewOnlyRefreshKeepsTheStoredDocument() {
        val dir = tempDir()
        val store = CanvasSessionStore(dir, codec(), imageDir())
        store.save(document(), writeDocument = true)
        // A metadata-only refresh claims a different view and name but must not rewrite the bundle.
        val refreshed = document().apply {
            displayName = "Other.xcanvas"
            lastView = Waypoint("", 0.0, 0.0, 1.0)
        }
        store.save(refreshed, writeDocument = false)

        val loaded = CanvasSessionStore(dir, codec(), imageDir()).load()!!
        // The document bytes were not rewritten: the original view is still in the bundle...
        assertEquals(120.5, loaded.lastView?.cx!!, 1e-9)
        // ...while the sidecar's identity (the only place path/name live) was refreshed.
        assertEquals("Other.xcanvas", loaded.displayName)
    }
}
