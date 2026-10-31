package com.xnotes.platform

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Reads and atomically writes a single UTF-8 JSON file (PAL §11). Failure
 * tolerant: a missing file yields an empty object, a failed write is
 * swallowed (settings are a convenience and must never crash the app), and a
 * file that will not parse is quarantined (see [read]).
 */
class JsonStore(internal val file: File) {

    /**
     * The file's object, or empty when there is no file or it will not parse.
     *
     * A file that exists but does not parse is **quarantined** rather than left in place: it is
     * renamed beside itself with a `.corrupt` suffix (kept for diagnosis, replacing any earlier
     * quarantine) so the bad bytes can never be read again, while the next [write] starts clean.
     * Every record the file held is gone either way — corrupt JSON parses to nothing — so the
     * rename changes only diagnosability, not behaviour.
     */
    fun read(): JSONObject {
        if (!file.exists()) return JSONObject()
        return try {
            JSONObject(file.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            runCatching {
                val quarantined = File(file.parentFile, "${file.name}.corrupt")
                quarantined.delete()
                if (!file.renameTo(quarantined)) file.delete()
            }
            JSONObject()
        }
    }

    fun write(obj: JSONObject) {
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(obj.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        } catch (_: Exception) {
            // ignore — settings persistence is best-effort
        }
    }

    companion object {
        /** The app's per-user settings file under the private config directory. */
        fun settings(context: Context): JsonStore =
            JsonStore(File(File(context.filesDir, "config"), "settings.json"))

        /** Per-note view state (zoom/scroll) for folder notes, under the private config directory. */
        fun viewStates(context: Context): JsonStore =
            JsonStore(File(File(context.filesDir, "config"), "view_states.json"))

        /** App-tracked creation times for explorer items, under the private config directory. */
        fun createdTimes(context: Context): JsonStore =
            JsonStore(File(File(context.filesDir, "config"), "created_times.json"))

        /** Page counts and PDF flags the explorer read from notes, under the private config directory. */
        fun docMeta(context: Context): JsonStore =
            JsonStore(File(File(context.filesDir, "config"), "doc_meta.json"))
    }
}
