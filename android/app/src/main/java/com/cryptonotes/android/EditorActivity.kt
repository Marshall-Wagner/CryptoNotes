package com.cryptonotes.android

import android.os.Bundle
import android.text.method.LinkMovementMethod
import android.view.View
import android.widget.Toast
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import com.cryptonotes.android.databinding.ActivityEditorBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.DateFormat
import java.util.Date
import java.util.UUID

/** Note editor with Edit / Preview toggle. Saves back into the vault on change. */
class EditorActivity : VaultActivity() {

    companion object {
        const val EXTRA_NOTE_ID = "note_id"
        const val EXTRA_FOLDER = "folder" // for a new note
    }

    private lateinit var b: ActivityEditorBinding

    private var noteId: String? = null
    private var folder: String? = null
    private var previewing = false
    private var deleted = false
    private var webImages = false // whether they may be loaded, for as long as the note is open

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityEditorBinding.inflate(layoutInflater)
        setContentView(b.root)

        val vault = Session.vault ?: run { finish(); return }
        // put in the intent, so that a new note keeps its id when the screen is rotated
        if (!intent.hasExtra(EXTRA_NOTE_ID)) intent.putExtra(EXTRA_NOTE_ID, UUID.randomUUID().toString())
        noteId = intent.getStringExtra(EXTRA_NOTE_ID)

        val existing = noteId?.let { id -> vault.notes.firstOrNull { it.id == id } }
        if (existing != null) {
            b.noteTitle.setText(existing.title)
            b.noteTags.setText(existing.tags.joinToString(", "))
            b.noteBody.setText(existing.body)
            folder = existing.folder
        } else {
            // a new note is only added to the vault once it has content
            folder = intent.getStringExtra(EXTRA_FOLDER)
        }
        b.folderBtn.text = folder ?: getString(R.string.no_folder)

        if (existing?.trashed == true) return showTrashed(existing)

        b.backBtn.setOnClickListener { finish() }
        b.modeBtn.setOnClickListener { toggleMode() }
        b.deleteBtn.setOnClickListener { moveToTrash() }
        b.folderBtn.setOnClickListener { pickFolder() }
        b.loadImagesBtn.setOnClickListener { loadWebImages() }
        for (field in listOf(b.noteTitle, b.noteTags, b.noteBody)) field.doAfterTextChanged { Session.touch() }

        showDates()
        showEdit()
    }

    private fun currentNote(): VaultStore.Note? =
        Session.vault?.notes?.firstOrNull { it.id == noteId }

    private fun showDates() {
        val note = currentNote() ?: return // a new note has none until it is saved
        val created = formatTime(note.createdAt)
        val edited = formatTime(note.updatedAt)
        b.createdText.text = getString(R.string.created_at, created)
        b.editedText.text = if (edited == created) "" else getString(R.string.edited_at, edited)
    }

    private fun formatTime(time: Long): String =
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(time))

    // Edit / preview

    private fun toggleMode() {
        if (previewing) showEdit() else showPreview()
    }

    private fun loadWebImages() {
        webImages = true
        showPreview()
    }

    private fun showEdit() {
        previewing = false
        b.noteBody.visibility = View.VISIBLE
        b.previewScroll.visibility = View.GONE
        b.loadImagesBtn.visibility = View.GONE
        b.modeBtn.text = getString(R.string.mode_preview)
    }

    private fun showPreview() {
        saveNow()
        previewing = true
        b.root.requestFocus() // or the keyboard would stay, and type into the title
        WindowCompat.getInsetsController(window, b.root).hide(WindowInsetsCompat.Type.ime())
        val text = MarkdownRenderer.render(b.noteBody.text.toString())
        b.previewText.movementMethod = LinkMovementMethod.getInstance() // clickable links
        b.previewText.text = text
        val blocked = if (webImages) 0 else MarkdownImages.countWebImages(text)
        b.loadImagesBtn.text = resources.getQuantityString(R.plurals.load_web_images, blocked, blocked)
        b.loadImagesBtn.visibility = if (blocked > 0) View.VISIBLE else View.GONE
        val key = Session.vault?.key ?: return
        // text width: the screen minus the margins and padding in activity_editor.xml
        val metrics = resources.displayMetrics
        val width = metrics.widthPixels - (48 * metrics.density).toInt()
        io.execute {
            MarkdownImages.resolve(this, text, width, webImages) { name -> VaultStore.readImage(filesDir, key, name) }
            runOnUiThread { if (previewing) b.previewText.text = text }
        }
        b.noteBody.visibility = View.GONE
        b.previewScroll.visibility = View.VISIBLE
        b.modeBtn.text = getString(R.string.mode_edit)
    }

    // Folder

    private fun pickFolder() {
        val notes = Session.vault?.notes ?: return
        val names = Folders.names(notes)
        val items = listOf(getString(R.string.no_folder)) + names + getString(R.string.new_folder_item)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.move_to_folder)
            .setItems(items.toTypedArray()) { _, i ->
                when (i) {
                    0 -> moveTo(null)
                    items.lastIndex -> askFolderName(R.string.new_folder, "", { null }) { moveTo(Folders.find(notes, it) ?: it) }
                    else -> moveTo(names[i - 1])
                }
            }
            .show()
    }

    private fun moveTo(name: String?) {
        folder = name
        b.folderBtn.text = name ?: getString(R.string.no_folder)
        val vault = Session.vault ?: return
        val note = currentNote() ?: return // a new note gets it when it is first saved
        if (note.folder == name) return
        Folders.move(note, name)
        saveInBackground(vault)
    }

    // Persistence

    /** Put what was typed into the vault. Returns whether anything changed. */
    private fun updateNote(vault: VaultStore.Vault): Boolean {
        val title = b.noteTitle.text.toString()
        val body = b.noteBody.text.toString()
        val tags = b.noteTags.text.toString()
            .split(',').map { it.trim() }.filter { it.isNotBlank() }.toMutableList()

        val existing = vault.notes.firstOrNull { it.id == noteId }
        if (deleted || existing?.trashed == true) return false
        if (title.isBlank() && body.isBlank()) return false // don't store empty notes

        val now = System.currentTimeMillis()
        if (existing != null) {
            // just looking at a note must not mark it as edited
            if (existing.title == title && existing.body == body && existing.tags == tags) return false
            existing.title = title
            existing.body = body
            existing.tags = tags
            existing.updatedAt = now
        } else {
            vault.notes.add(
                VaultStore.Note(noteId!!, title, body, tags, folder, now, now, if (folder == null) 0 else now)
            )
        }
        showDates()
        return true
    }

    private fun saveNow() {
        val vault = Session.vault ?: return
        if (updateNote(vault)) saveInBackground(vault)
    }

    override fun saveBeforeLock(vault: VaultStore.Vault): Boolean {
        if (updateNote(vault)) Session.unsaved = true
        Session.openNote = noteId
        return super.saveBeforeLock(vault)
    }

    // Trash

    private fun moveToTrash() {
        val vault = Session.vault ?: return
        updateNote(vault)
        val note = currentNote() // null if it is new and empty
        deleted = true // or onPause() would save it again
        if (note != null) {
            Trash.put(note)
            saveInBackground(vault)
            Toast.makeText(applicationContext, R.string.moved_to_trash, Toast.LENGTH_SHORT).show()
        }
        finish()
    }

    /** A note in the trash can only be read, restored or deleted for good. */
    private fun showTrashed(note: VaultStore.Note) {
        b.noteTitle.isEnabled = false
        b.folderBtn.visibility = View.GONE
        b.noteTags.visibility = View.GONE
        showDates()
        showPreview()
        b.editedText.text = getString(R.string.trashed_at, formatTime(note.trashAt))
        b.modeBtn.text = getString(R.string.restore)
        b.deleteBtn.text = getString(R.string.delete_for_good)

        b.backBtn.setOnClickListener { finish() }
        b.loadImagesBtn.setOnClickListener {
            loadWebImages()
            b.modeBtn.text = getString(R.string.restore)
        }
        b.modeBtn.setOnClickListener {
            Trash.restore(note)
            Session.vault?.let { saveInBackground(it) }
            recreate()
        }
        b.deleteBtn.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.delete_for_good)
                .setMessage(R.string.delete_note_confirm)
                .setPositiveButton(R.string.delete) { _, _ ->
                    deleted = true // or onPause() would save it again
                    Session.vault?.let { vault ->
                        vault.notes.remove(note) // the list must not show it anymore
                        io.execute { deleteNotes(vault, listOf(note)) }
                    }
                    finish()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    override fun onPause() {
        super.onPause()
        saveNow()
    }
}
