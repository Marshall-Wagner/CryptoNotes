package com.cryptonotes.android

import org.bouncycastle.crypto.generators.SCrypt
import org.bouncycastle.util.encoders.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class WrongPasswordException : Exception("Wrong password")

/**
 * Encrypted vault storage, in the same format as the Windows app's store.js:
 *
 *   file JSON : { version, algo:"aes-256-gcm", kdf:"scrypt", scryptParams:{N,r,p}, salt(b64), verifier(b64), blob(b64) }
 *   key       : scrypt(password, salt, dkLen=32) with the scryptParams in the file
 *   encrypted : iv[12] || tag[16] || ciphertext   (base64 inside the JSON)
 *   blob      : JSON { notes:[...] }, compressed with gzip since version 2
 *
 * Images are separate files, img/<name>.enc, encrypted with the same key. Note
 * bodies refer to them as ![](img/<name>).
 *
 * An export is a zip with the vault JSON as notes.enc.json plus those image files
 * (see packVault in joplin.js).
 *
 * [dir] is the app's files directory. Everything here blocks, so call it from a
 * background thread; scrypt alone can take seconds.
 */
object VaultStore {

    const val FILE_NAME = "vault.enc.json"
    const val MIN_PASSWORD = 12 // characters, for a new password
    private const val EXPORT_ENTRY = "notes.enc.json"
    private const val VERIFIER_TOKEN = "cryptonotes-verifier-v1"

    /** The settings a key was made with. The password only opens the vault again with the same ones. */
    data class Scrypt(val n: Int, val r: Int, val p: Int)

    // Must match store.js
    private val SCRYPT = Scrypt(65536, 8, 2) // takes 64 MB of memory
    private val OLD_SCRYPT = Scrypt(32768, 8, 1) // what older versions use
    private const val KEY_LEN = 32          // bytes -> AES-256
    private const val IV_LEN = 12
    private const val TAG_LEN = 16

    private val random = SecureRandom()

    class Vault(val salt: ByteArray, val scrypt: Scrypt, val key: SecretKey, notes: List<Note> = emptyList()) {
        // copy-on-write: the UI may change the list while a save runs in the background
        val notes: MutableList<Note> = CopyOnWriteArrayList(notes)
    }

    data class Note(
        var id: String,
        var title: String,
        var body: String,
        var tags: MutableList<String>,
        var folder: String? = null,
        var createdAt: Long,
        var updatedAt: Long,
        var folderAt: Long = 0, // when it was moved to its folder in the app
        var joplinAt: Long = 0, // when its place in Joplin last changed
        var trashed: Boolean = false,
        var trashAt: Long = 0 // when it was last put in or taken out of the trash
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("id", id)
            put("title", title)
            put("body", body)
            put("tags", JSONArray(tags))
            if (folder != null) put("folder", folder)
            if (folderAt > 0) put("folderAt", folderAt)
            if (joplinAt > 0) put("joplinAt", joplinAt)
            if (trashed) put("trashed", true)
            if (trashAt > 0) put("trashAt", trashAt)
            put("createdAt", createdAt)
            put("updatedAt", updatedAt)
        }

        companion object {
            fun fromJson(o: JSONObject): Note = Note(
                id = o.optString("id", java.util.UUID.randomUUID().toString()),
                title = o.optString("title", ""),
                body = o.optString("body", ""),
                tags = run {
                    val arr = o.optJSONArray("tags") ?: JSONArray()
                    MutableList(arr.length()) { i -> arr.optString(i, "") }.filter { it.isNotBlank() }
                        .toMutableList()
                },
                folder = if (o.isNull("folder")) null else o.getString("folder").ifEmpty { null },
                createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                updatedAt = o.optLong("updatedAt", System.currentTimeMillis()),
                folderAt = o.optLong("folderAt", 0),
                joplinAt = o.optLong("joplinAt", 0),
                trashed = o.optBoolean("trashed", false),
                trashAt = o.optLong("trashAt", 0)
            )
        }
    }

    fun hasVault(dir: File): Boolean = File(dir, FILE_NAME).exists()

    // Crypto primitives

    private fun deriveKey(password: String, salt: ByteArray, s: Scrypt): SecretKey =
        SecretKeySpec(SCrypt.generate(password.toByteArray(Charsets.UTF_8), salt, s.n, s.r, s.p, KEY_LEN), "AES")

    private fun gcm(mode: Int, key: SecretKey, iv: ByteArray, input: ByteArray): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(mode, key, GCMParameterSpec(TAG_LEN * 8, iv))
            doFinal(input)
        }

    // Java wants the tag after the ciphertext, the file format has it before.
    private fun encrypt(key: SecretKey, plain: ByteArray): ByteArray {
        val iv = ByteArray(IV_LEN).also { random.nextBytes(it) }
        val out = gcm(Cipher.ENCRYPT_MODE, key, iv, plain)
        val tagAt = out.size - TAG_LEN
        return iv + out.copyOfRange(tagAt, out.size) + out.copyOfRange(0, tagAt)
    }

    /** Throws [AEADBadTagException] if the key is wrong or the data was altered. */
    private fun decrypt(key: SecretKey, data: ByteArray): ByteArray {
        if (data.size < IV_LEN + TAG_LEN) throw AEADBadTagException("too short")
        val iv = data.copyOfRange(0, IV_LEN)
        val tag = data.copyOfRange(IV_LEN, IV_LEN + TAG_LEN)
        return gcm(Cipher.DECRYPT_MODE, key, iv, data.copyOfRange(IV_LEN + TAG_LEN, data.size) + tag)
    }

    // Vault JSON

    private fun seal(vault: Vault): String {
        val notes = JSONObject().put("notes", JSONArray(vault.notes.map { it.toJson() }))
        val verifier = JSONObject().put("__v", VERIFIER_TOKEN)
        return JSONObject().apply {
            put("version", 2)
            put("algo", "aes-256-gcm")
            put("kdf", "scrypt")
            put("scryptParams", vault.scrypt.run { JSONObject().put("N", n).put("r", r).put("p", p) })
            put("salt", Base64.toBase64String(vault.salt))
            put("verifier", Base64.toBase64String(encrypt(vault.key, verifier.toString().toByteArray())))
            put("blob", Base64.toBase64String(encrypt(vault.key, gzip(notes.toString().toByteArray()))))
        }.toString()
    }

    private fun gzip(bytes: ByteArray): ByteArray =
        ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()

    private fun scryptOf(o: JSONObject): Scrypt =
        o.optJSONObject("scryptParams")?.run { Scrypt(getInt("N"), getInt("r"), getInt("p")) } ?: OLD_SCRYPT

    /** Decrypt vault JSON with its password. */
    private fun open(json: String, password: String): Vault {
        val o = JSONObject(json)
        val salt = Base64.decode(o.getString("salt"))
        val scrypt = scryptOf(o)
        if (scrypt != SCRYPT && scrypt != OLD_SCRYPT) throw IOException("Unsupported key settings")
        return open(o, salt, scrypt, deriveKey(password, salt, scrypt))
    }

    /** Decrypt vault JSON with its key. */
    private fun open(json: String, key: SecretKey): Vault {
        val o = JSONObject(json)
        return open(o, Base64.decode(o.getString("salt")), scryptOf(o), key)
    }

    private fun open(o: JSONObject, salt: ByteArray, scrypt: Scrypt, key: SecretKey): Vault {
        val plain = try {
            decrypt(key, Base64.decode(o.getString("blob")))
        } catch (e: AEADBadTagException) {
            throw WrongPasswordException()
        }
        val notes = if (o.optInt("version") > 1) GZIPInputStream(plain.inputStream()).use { it.readBytes() } else plain
        return Vault(salt, scrypt, key, parseNotes(JSONObject(notes.toString(Charsets.UTF_8))))
    }

    private fun parseNotes(data: JSONObject): List<Note> {
        val arr = data.optJSONArray("notes") ?: JSONArray()
        return List(arr.length()) { i -> Note.fromJson(arr.getJSONObject(i)) }
    }

    // Vault operations

    fun create(dir: File, password: String): Vault {
        val salt = ByteArray(16).also { random.nextBytes(it) }
        return Vault(salt, SCRYPT, deriveKey(password, salt, SCRYPT)).also { save(dir, it) }
    }

    /** Throws [WrongPasswordException] on a bad password or tampered file. */
    fun unlock(dir: File, password: String): Vault =
        open(vaultJson(dir), password).also { finishImageRekey(dir, it.key) }

    /** Unlock with the key itself. Throws [WrongPasswordException] if it doesn't fit (anymore). */
    fun unlock(dir: File, key: SecretKey): Vault =
        open(vaultJson(dir), key).also { finishImageRekey(dir, it.key) }

    private fun vaultJson(dir: File) = File(dir, FILE_NAME).readText()

    /** Give a vault that was made with older scrypt settings a new key. Returns the vault to use from now on. */
    fun update(dir: File, vault: Vault, password: String): Vault =
        if (vault.scrypt == SCRYPT) vault else changePassword(dir, vault, password, password)

    /** Encrypt & persist the current notes. */
    @Synchronized
    fun save(dir: File, vault: Vault) {
        val json = seal(vault)
        val f = File(dir, FILE_NAME)
        val tmp = File(dir, "$FILE_NAME.tmp")
        tmp.writeText(json)
        if (!tmp.renameTo(f)) throw IOException("Could not replace the vault file")
    }

    /**
     * Re-encrypt the vault and all images with a new password; returns the new vault.
     * The new images are staged as ".new" files first. Replacing the vault file is the
     * point of no return, after which finishImageRekey() swaps them in.
     */
    @Synchronized
    fun changePassword(dir: File, vault: Vault, oldPassword: String, newPassword: String): Vault {
        val oldKey = unlock(dir, oldPassword).key
        val salt = ByteArray(16).also { random.nextBytes(it) }
        val newVault = Vault(salt, SCRYPT, deriveKey(newPassword, salt, SCRYPT), vault.notes)
        if (imageFiles(dir, ".enc.new").isNotEmpty()) throw IOException("Images are still in use")

        val staged = mutableListOf<File>()
        try {
            for (f in imageFiles(dir, ".enc")) {
                val raw = f.readBytes()
                val plain = try { decrypt(oldKey, raw) } catch (e: AEADBadTagException) { continue } // damaged already
                val new = File(f.path + ".new")
                staged += new
                new.writeBytes(encrypt(newVault.key, plain))
            }
            save(dir, newVault)
        } catch (e: Exception) {
            staged.forEach { it.delete() }
            throw e
        }
        finishImageRekey(dir, newVault.key)
        return newVault
    }

    // Images

    private val IMAGE_NAME = Regex("[A-Za-z0-9_.\\-]+")

    // "img/<name>" not preceded by a path, so https://example.com/img/x.png doesn't count
    private val IMAGE_REF = Regex("(?<![A-Za-z0-9_/.+\\-])(?:\\./)?img/([A-Za-z0-9_\\-][A-Za-z0-9_.\\-]*\\.[A-Za-z0-9_]+)")

    private fun imageFile(dir: File, name: String): File {
        require(IMAGE_NAME.matches(name)) { "Bad image name: $name" }
        return File(File(dir, "img"), "$name.enc")
    }

    private fun imageFiles(dir: File, suffix: String): List<File> =
        File(dir, "img").listFiles { f -> f.name.endsWith(suffix) }?.toList().orEmpty()

    /** Names of the vault images mentioned in the given notes. */
    fun imageNames(notes: List<Note>): Set<String> =
        notes.flatMapTo(mutableSetOf()) { n -> IMAGE_REF.findAll(n.body).map { it.groupValues[1] } }

    fun saveImage(dir: File, key: SecretKey, name: String, bytes: ByteArray) {
        val f = imageFile(dir, name)
        f.parentFile!!.mkdirs()
        f.writeBytes(encrypt(key, bytes))
    }

    /** The decrypted image, or null if it is missing or unreadable. */
    fun readImage(dir: File, key: SecretKey, name: String): ByteArray? {
        if (!IMAGE_NAME.matches(name)) return null
        val f = imageFile(dir, name)
        // the ".new" copy only exists if a password change was cut short
        for (candidate in listOf(f, File(f.path + ".new"))) {
            try { return decrypt(key, candidate.readBytes()) } catch (_: Exception) { /* try the next one */ }
        }
        return null
    }

    /** Delete notes for good, and their images that no other note mentions. */
    fun deleteNotes(dir: File, vault: Vault, deleted: List<Note>) {
        vault.notes.removeAll(deleted)
        save(dir, vault)
        for (name in imageNames(deleted)) {
            if (vault.notes.none { it.body.contains(name) }) imageFile(dir, name).delete()
        }
    }

    /** Swap in ".new" images that match the vault key and drop leftovers that don't. */
    private fun finishImageRekey(dir: File, key: SecretKey) {
        for (f in imageFiles(dir, ".enc.new")) {
            try {
                decrypt(key, f.readBytes())
                f.renameTo(File(f.path.removeSuffix(".new")))
            } catch (e: AEADBadTagException) {
                f.delete()
            } catch (_: IOException) { /* readImage() still finds it, retried on next unlock */ }
        }
    }

    // Export / import

    /** Write all notes and images to one encrypted file. */
    fun export(dir: File, vault: Vault, out: OutputStream) {
        ZipOutputStream(out.buffered()).use { zip ->
            zip.putNextEntry(ZipEntry(EXPORT_ENTRY))
            zip.write(seal(vault).toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            for (name in imageNames(vault.notes)) {
                val plain = readImage(dir, vault.key, name) ?: continue
                zip.putNextEntry(ZipEntry("img/$name.enc"))
                zip.write(encrypt(vault.key, plain))
                zip.closeEntry()
            }
        }
    }

    /** Whether [file] is an encrypted export (and not, say, a Joplin export). */
    fun isExport(file: File): Boolean = try {
        ZipFile(file).use { it.getEntry(EXPORT_ENTRY) != null }
    } catch (e: ZipException) {
        false
    }

    /** Open an export with its password. Throws [WrongPasswordException]. */
    fun openExport(file: File, password: String): Vault = open(exportJson(file), password)

    /** Open an export with a key we already have, or null if it needs its own password. */
    fun openExport(file: File, key: SecretKey): Vault? =
        try { open(exportJson(file), key) } catch (e: WrongPasswordException) { null }

    private fun exportJson(file: File): String =
        ZipFile(file).use { it.getInputStream(it.getEntry(EXPORT_ENTRY)).readBytes().toString(Charsets.UTF_8) }

    class MergeResult(val added: Int, val updated: Int, val missingImages: Int = 0)

    /** Merge an opened export and its images into [vault], and save it. */
    fun importExport(dir: File, vault: Vault, file: File, export: Vault): MergeResult =
        ZipFile(file).use { zip ->
            importNotes(dir, vault, export.notes) { name ->
                zip.getEntry("img/$name.enc")?.let { decrypt(export.key, zip.getInputStream(it).readBytes()) }
            }
        }

    /** Merge notes and the images they use into [vault], and save it. [image] gets an image by its name. */
    fun importNotes(dir: File, vault: Vault, notes: List<Note>, image: (String) -> ByteArray?): MergeResult {
        val (result, taken) = merge(vault, notes)
        var missing = 0
        for (name in imageNames(taken)) {
            try {
                saveImage(dir, vault.key, name, image(name) ?: throw IOException("Missing image"))
            } catch (e: Exception) { missing++ }
        }
        save(dir, vault)
        return MergeResult(result.added, result.updated, missing)
    }

    /** Merge notes from an older, unencrypted JSON export. */
    fun importPlainJson(vault: Vault, json: String): MergeResult {
        val root = JSONObject(json)
        val data = root.optJSONObject("data") ?: root   // tolerate bare {notes:[...]}
        if (!data.has("notes")) throw IOException("Not a CryptoNotes export")
        return merge(vault, parseNotes(data)).first
    }

    /**
     * Same rules as mergeNotes() in renderer.js: a note we already have (same id) gets
     * the imported text if that was edited more recently, and the imported folder if it
     * was moved more recently. A move in the app counts over one in Joplin. The trash works
     * the same way, but a note that was edited after it was deleted comes back. Also returns
     * the notes whose text was used.
     */
    private fun merge(vault: Vault, imported: List<Note>): Pair<MergeResult, List<Note>> {
        val byId = vault.notes.associateByTo(mutableMapOf()) { it.id }
        val added = mutableListOf<Note>()
        val edited = mutableListOf<Note>()
        var updated = 0
        for (n in imported) {
            val mine = byId[n.id]
            if (mine != null) {
                val newer = n.updatedAt > mine.updatedAt
                val later = compareValuesBy(n, mine, { it.folderAt }, { it.joplinAt }) > 0
                val moved = later && n.folder != mine.folder
                val wasTrashed = mine.trashed
                if (newer) {
                    mine.title = n.title; mine.body = n.body; mine.tags = n.tags
                    mine.updatedAt = n.updatedAt
                    edited += n
                }
                if (later) {
                    mine.folder = n.folder; mine.folderAt = n.folderAt; mine.joplinAt = n.joplinAt
                }
                if (n.trashAt > mine.trashAt) {
                    mine.trashed = n.trashed; mine.trashAt = n.trashAt
                }
                if (mine.updatedAt > mine.trashAt) mine.trashed = false
                if (newer || moved || mine.trashed != wasTrashed) updated++
            } else {
                byId[n.id] = n
                added += n
            }
        }
        vault.notes.addAll(added)
        return MergeResult(added.count { !it.trashed }, updated) to (added + edited)
    }
}
