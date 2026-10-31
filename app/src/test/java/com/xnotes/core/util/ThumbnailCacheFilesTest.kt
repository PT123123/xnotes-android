package com.xnotes.core.util

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ThumbnailCacheFilesTest {
    @get:Rule val folder = TemporaryFolder()
    private fun cache(dir: File = folder.root, format: Int = 3) = ThumbnailCacheFiles(dir, format)

    @Test fun themeChangeDropsEveryDocumentAndThumbnailShape() {
        val cache = cache()
        val old = cache.useTheme("dark red")
        val keys = listOf("note", "note#page", "canvas", "canvas#page")
        keys.forEach { cache.store(it, old) { file -> file.writeText("old pixels") } }
        val current = cache.useTheme("light blue")
        assertNotEquals(old, current)
        for (key in keys) {
            assertNull(cache.load(key, current) { it.readText() })
            cache.store(key, old) { it.writeText("late old pixels") }
            assertNull(cache.load(key, current) { it.readText() })
        }
        cache.store("note", current) { it.writeText("new pixels") }
        assertEquals("new pixels", cache.load("note", current) { it.readText() })
    }

    @Test fun unchangedThemeKeepsThumbnailsAcrossPanes() {
        val first = cache()
        val generation = first.useTheme("dark")
        first.store("note", generation) { it.writeText("pixels") }
        val second = cache()
        assertEquals(generation, second.useTheme("dark"))
        assertEquals("pixels", second.load("note", generation) { it.readText() })
        assertEquals(generation, first.useTheme("dark"))
    }

    @Test fun previousLaunchThemeIsCheckedBeforeLoadingDiskCache() {
        val original = cache()
        val generation = original.useTheme("dark")
        original.store("canvas", generation) { it.writeText("pixels") }
        val restarted = folder.newFolder("restarted")
        folder.root.listFiles()!!.filter { it.isFile }.forEach { it.copyTo(File(restarted, it.name)) }
        val cache = cache(restarted)
        val current = cache.useTheme("light")
        assertNull(cache.load("canvas", current) { it.readText() })
        assertEquals(listOf("format"), restarted.listFiles()!!.map { it.name })
    }

    @Test fun previousLaunchWithSameThemeKeepsDiskCache() {
        val original = cache()
        val generation = original.useTheme("dark")
        original.store("canvas", generation) { it.writeText("pixels") }
        val restarted = folder.newFolder("restarted")
        folder.root.listFiles()!!.filter { it.isFile }.forEach { it.copyTo(File(restarted, it.name)) }
        val cache = cache(restarted)
        val current = cache.useTheme("dark")
        assertEquals("pixels", cache.load("canvas", current) { it.readText() })
    }

    @Test fun anotherPaneCannotPublishAnOldRenderEvenAfterReturningToSameTheme() {
        val first = cache()
        val second = cache()
        val old = first.useTheme("dark")
        second.useTheme("light")
        val current = second.useTheme("dark")
        assertFalse(first.isCurrent(old))
        first.store("note", old) { fail("Old generation must not invoke the writer") }
        assertNull(second.load("note", current) { it.readText() })
    }

    @Test fun renderFinishingAfterThemeChangeCannotRepopulateCache() {
        val cache = cache()
        val old = cache.useTheme("dark")
        val rendering = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val done = CountDownLatch(1)
        val worker = thread {
            rendering.countDown()
            finish.await(5, TimeUnit.SECONDS)
            cache.store("canvas", old) { it.writeText("stale") }
            done.countDown()
        }
        try {
            assertTrue(rendering.await(5, TimeUnit.SECONDS))
            val current = cache.useTheme("light")
            cache.store("canvas", current) { it.writeText("fresh") }
            finish.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertEquals("fresh", cache.load("canvas", current) { it.readText() })
        } finally {
            finish.countDown()
            worker.join(5000)
        }
    }

    @Test fun legacyFormatIsDiscardedAndContentInvalidationStillWorks() {
        File(folder.root, "format").writeText("2")
        File(folder.root, "legacy.png").writeText("old")
        val cache = cache()
        val current = cache.useTheme("dark")
        assertFalse(File(folder.root, "legacy.png").exists())
        cache.store("note", current) { it.writeText("pixels") }
        cache.remove("note")
        assertNull(cache.load("note", current) { it.readText() })
        cache.store("note#page", current) { it.writeText("pixels") }
        cache.prune(emptySet())
        assertNull(cache.load("note#page", current) { it.readText() })
        assertTrue(cache.isCurrent(current))
    }

    // --- capacity caps and eviction ---

    private val keyPrefix = "d9e1f2c3" // arbitrary distinct prefix for readability below

    /** Store through an uncapped cache, then pin a distinct age so eviction order is deterministic. */
    private fun seed(cache: ThumbnailCacheFiles, gen: Long, key: String, bytes: Int, ageMs: Long) {
        cache.store("$keyPrefix$key", gen) { it.writeBytes(ByteArray(bytes)) }
        val file = folder.root.listFiles()!!.first { it.name.startsWith(keyOf(key)) }
        file.setLastModified(System.currentTimeMillis() - ageMs)
    }

    private fun keyOf(key: String): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        return md.digest("$keyPrefix$key".toByteArray()).joinToString("") { "%02x".format(it) }.take(32)
    }

    private fun pngNames(): List<String> =
        folder.root.listFiles()!!.filter { it.name.endsWith(".png") }.map { it.name.substringBeforeLast('.') }

    @Test fun storeBeyondTheFileCapEvictsTheOldestRendered() {
        val seeder = cache()
        val gen = seeder.useTheme("dark")
        seed(seeder, gen, "a", 8, ageMs = 4000)
        seed(seeder, gen, "b", 8, ageMs = 3000)
        seed(seeder, gen, "c", 8, ageMs = 2000)
        seed(seeder, gen, "d", 8, ageMs = 1000)
        // Re-open with a tighter cap than the four files on disk: the open sweep drops the oldest,
        // and the new store evicts the next-oldest to take its place.
        val cache = ThumbnailCacheFiles(folder.root, format = 3, maxFiles = 3)
        cache.store("$keyPrefix e", gen) { it.writeText("newest") }
        val left = pngNames()
        assertEquals(3, left.size)
        assertFalse(left.contains(keyOf("a")))
        assertFalse(left.contains(keyOf("b")))
        assertTrue(left.contains(keyOf("d")))
    }

    @Test fun openingAnOversizedCacheEvictsDownToTheFileCap() {
        val seeder = cache()
        val gen = seeder.useTheme("dark")
        for (i in 0 until 5) seed(seeder, gen, "s$i", 8, ageMs = 10_000L - i)
        ThumbnailCacheFiles(folder.root, format = 3, maxFiles = 3)
        assertEquals(3, pngNames().size)
    }

    @Test fun byteBudgetEvictsOldestFirstEvenUnderTheFileCount() {
        val seeder = cache()
        val gen = seeder.useTheme("dark")
        for (i in 0 until 5) seed(seeder, gen, "b$i", 1000, ageMs = 5000L - i)
        // 5000 bytes on disk, 2500 allowed: the two newest (2000 bytes) are what fits.
        ThumbnailCacheFiles(folder.root, format = 3, maxFiles = 10, maxBytes = 2500)
        val left = pngNames()
        assertEquals(2, left.size)
        assertTrue(left.contains(keyOf("b3")))
        assertTrue(left.contains(keyOf("b4")))
    }

    @Test fun aFileLargerThanTheWholeBudgetIsNotKept() {
        val seeder = cache()
        val gen = seeder.useTheme("dark")
        seed(seeder, gen, "huge", 10_000, ageMs = 0)
        ThumbnailCacheFiles(folder.root, format = 3, maxFiles = 10, maxBytes = 5000)
        assertTrue(pngNames().isEmpty())
    }

    @Test fun capsNeverTouchTheThemeMark() {
        val seeder = cache()
        val gen = seeder.useTheme("dark")
        seed(seeder, gen, "x", 8, ageMs = 0)
        ThumbnailCacheFiles(folder.root, format = 3, maxFiles = 10, maxBytes = 1)
        assertEquals(listOf("format"), folder.root.listFiles()!!.filter { !it.name.endsWith(".png") }.map { it.name })
        // The cache still works: storing under the current generation lands and loads back.
        val cache = ThumbnailCacheFiles(folder.root, format = 3, maxFiles = 10, maxBytes = 1)
        cache.store("tiny", cache.useTheme("dark")) { it.writeText("px") }
        // ...but the byte cap immediately evicts it again, as the caps say it must.
        assertTrue(pngNames().isEmpty())
    }
}
