package com.cryptonotes.android

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * An opened Joplin export (.jex), which is a tar archive. Same rules as
 * parseJex() in joplin.js. Images are only read when asked for, since an
 * export can be larger than the memory an app gets.
 */
class JoplinExport(file: File) : Closeable {

    private class Entry(val start: Long, val size: Long)

    private val tar = RandomAccessFile(file, "r")
    private val files = mutableMapOf<String, Entry>() // by resource id
    private val imageIds = mutableMapOf<String, String>() // name in the vault -> resource id

    /** Number of files that are not images. They are left out. */
    var attachments = 0
        private set

    val notes: List<VaultStore.Note> = try {
        read()
    } catch (e: Exception) {
        tar.close()
        throw e
    }

    fun image(name: String): ByteArray? = files[imageIds[name]]?.let { bytes(it) }

    override fun close() = tar.close()

    private fun bytes(e: Entry): ByteArray {
        val out = ByteArray(e.size.toInt())
        tar.seek(e.start)
        tar.readFully(out)
        return out
    }

    /** Reads the archive's index and returns the items in it. */
    private fun items(): List<Map<String, String>> {
        val items = mutableListOf<Map<String, String>>()
        val header = ByteArray(BLOCK)
        fun field(at: Int, len: Int) = String(header, at, len, Charsets.UTF_8).substringBefore('\u0000').trim()
        var pos = 0L
        while (pos + BLOCK <= tar.length()) {
            tar.seek(pos)
            tar.readFully(header)
            if (header[0] == 0.toByte()) break
            val name = field(0, 100)
            val entry = Entry(pos + BLOCK, field(124, 12).toLong(8))
            if (entry.start + entry.size > tar.length()) throw IOException("The file is damaged or incomplete")
            if (field(156, 1) in listOf("", "0")) {
                val resource = RESOURCE.find(name)
                if (resource != null) files[resource.groupValues[1]] = entry
                else if (ITEM.containsMatchIn(name)) items += parseItem(String(bytes(entry), Charsets.UTF_8))
            }
            pos = entry.start + (entry.size + BLOCK - 1) / BLOCK * BLOCK
        }
        return items
    }

    /** Joplin items are "title, blank line, body, blank line, key: value lines". */
    private fun parseItem(text: String): Map<String, String> {
        val end = text.lastIndexOf("\n\n") // -1 for items without a title
        val item = mutableMapOf<String, String>()
        for (line in text.substring(if (end < 0) 0 else end + 2).split('\n')) {
            val colon = line.indexOf(':')
            if (colon > 0) item[line.substring(0, colon)] = line.substring(colon + 1).trim()
        }
        val lines = text.substring(0, end.coerceAtLeast(0)).split('\n')
        item["title"] = lines[0].trim()
        item["body"] = lines.drop(2).joinToString("\n")
        return item
    }

    private fun read(): List<VaultStore.Note> {
        val byType = items().groupBy { it["type_"] }
        fun ofType(type: String) = byType[type].orEmpty()

        val imageNames = mutableMapOf<String, String>() // resource id -> name in the vault
        for (r in ofType(RESOURCE_TYPE)) {
            val id = r["id"] ?: continue
            val mime = r["mime"].orEmpty()
            val ext = r["file_extension"].orEmpty().lowercase(Locale.ROOT).replace("jpeg", "jpg")
            val image = if (mime.startsWith("image/")) EXTENSIONS[mime] ?: "img" else ext.takeIf { it in EXTENSIONS.values }
            if (image == null) {
                attachments++
            } else {
                imageNames[id] = "$id.$image"
                imageIds["$id.$image"] = id
            }
        }

        val folders = ofType(FOLDER_TYPE).associateBy { it["id"] }
        val tagTitles = ofType(TAG_TYPE).associate { it["id"] to it["title"].orEmpty() }
        val tags = ofType(NOTE_TAG_TYPE).groupBy({ it["note_id"] }, { tagTitles[it["tag_id"]].orEmpty() })

        return ofType(NOTE_TYPE).filterNot { n ->
            // locked, or in the trash
            n["encryption_applied"] == "1" || n["deleted_time"].orEmpty().ifEmpty { "0" } != "0"
        }.map { n ->
            var body = n["body"].orEmpty()
            if (n["markup_language"] != "2") { // resized images are HTML tags in Markdown notes
                body = HTML_IMAGE.replace(body) { m ->
                    val id = m.groupValues[1]
                    if (id in imageNames) "![](:/$id)" else m.value
                }
            }
            body = REFERENCE.replace(body) { m -> imageNames[m.groupValues[1]]?.let { "img/$it" } ?: m.value }

            val parents = generateSequence(folders[n["parent_id"]]) { folders[it["parent_id"]] }
                .take(100).toList().reversed() // outermost first
            // An export of only some notes or notebooks can leave out the notebooks above them.
            val complete = parents.isNotEmpty() && parents[0]["parent_id"] == ""
            val now = System.currentTimeMillis()
            VaultStore.Note(
                id = n["id"] ?: java.util.UUID.randomUUID().toString(),
                title = n["title"].orEmpty().ifEmpty { "Untitled" },
                body = body,
                // commas separate tags in the app
                tags = tags[n["id"]].orEmpty()
                    .map { it.replace(Regex("\\s*,\\s*"), " ").trim() }
                    .filter { it.isNotEmpty() }.distinct().toMutableList(),
                folder = parents.joinToString(" / ") { it["title"].orEmpty() }.ifEmpty { null },
                createdAt = time(n["user_created_time"]) ?: time(n["created_time"]) ?: now,
                updatedAt = time(n["user_updated_time"]) ?: time(n["updated_time"]) ?: now,
                // moving a note changes updated_time, but not user_updated_time
                joplinAt = if (complete) (parents + n).maxOf { time(it["updated_time"]) ?: 0 } else 0
            )
        }
    }

    private fun time(value: String?): Long? = try {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .parse(value.orEmpty())?.time
    } catch (e: java.text.ParseException) {
        null
    }

    companion object {
        private const val BLOCK = 512

        // Joplin's type numbers
        private const val NOTE_TYPE = "1"
        private const val FOLDER_TYPE = "2"
        private const val RESOURCE_TYPE = "4"
        private const val TAG_TYPE = "5"
        private const val NOTE_TAG_TYPE = "6"

        private val RESOURCE = Regex("(?:^|/)resources/([0-9a-f]{32})(?:\\.[^/]*)?$")
        private val ITEM = Regex("(?:^|/)[0-9a-f]{32}\\.md$")
        private val REFERENCE = Regex(":/([0-9a-f]{32})\\b")
        private val HTML_IMAGE = Regex("<img\\b[^>]*?\\bsrc=[\"']?:/([0-9a-f]{32})\\b[^>]*>", RegexOption.IGNORE_CASE)

        private val EXTENSIONS = mapOf(
            "image/png" to "png", "image/jpeg" to "jpg", "image/gif" to "gif",
            "image/webp" to "webp", "image/svg+xml" to "svg", "image/bmp" to "bmp"
        )

        /** Whether [file] is a tar archive. */
        fun isJex(file: File): Boolean = RandomAccessFile(file, "r").use {
            val magic = ByteArray(5)
            if (it.length() < BLOCK) return false
            it.seek(257)
            it.readFully(magic)
            String(magic, Charsets.US_ASCII) == "ustar"
        }
    }
}
