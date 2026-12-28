package com.cryptonotes.android

import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * A folder is only a name saved with each note, so it exists while it has notes
 * in it. "Travel / Italy" is a subfolder of "Travel". Same rules as renderer.js.
 */
object Folders {
    private const val SEPARATOR = " / "
    const val TRASH = "/trash" // cannot be the name of a folder

    /** Whether a note is shown in a folder. null: all notes, "": notes without a folder, or [TRASH]. */
    fun contains(folder: String?, note: VaultStore.Note): Boolean =
        if (folder == TRASH || note.trashed) folder == TRASH && note.trashed
        else folder == null || note.folder.orEmpty() == folder

    fun names(notes: List<VaultStore.Note>): List<String> =
        notes.filter { !it.trashed }.mapNotNull { it.folder }.distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)

    /** An existing folder with this name, whether or not it is in capitals. */
    fun find(notes: List<VaultStore.Note>, name: String): String? =
        names(notes).find { it.equals(name, ignoreCase = true) }

    /** Tidy up a name as it was typed. */
    fun clean(name: String): String =
        name.split('/').map { it.trim() }.filter { it.isNotEmpty() }.joinToString(SEPARATOR)

    /**
     * Move a note; null is no folder. This has its own time instead of counting as an
     * edit, so moving a note here doesn't discard newer text from another device on import.
     */
    fun move(note: VaultStore.Note, folder: String?) {
        note.folder = folder
        note.folderAt = System.currentTimeMillis()
    }

    /** Rename a folder and its subfolders. */
    fun rename(notes: List<VaultStore.Note>, old: String, new: String) {
        for (n in notes) {
            val folder = n.folder ?: continue
            if (folder == old || folder.startsWith(old + SEPARATOR)) move(n, new + folder.removePrefix(old))
        }
    }

    /** The notes in it are kept. */
    fun delete(notes: List<VaultStore.Note>, folder: String) =
        notes.filter { contains(folder, it) }.forEach { move(it, null) }
}

/** Ask for a folder name. [check] returns the message to show if the name can't be used. */
fun AppCompatActivity.askFolderName(title: Int, initial: String, check: (String) -> Int?, onName: (String) -> Unit) {
    val view = layoutInflater.inflate(R.layout.dialog_folder, null)
    val input = view.findViewById<EditText>(R.id.folderName)
    input.setText(initial)
    input.setSelection(input.length())
    input.doAfterTextChanged { Session.touch() }
    val dialog = MaterialAlertDialogBuilder(this)
        .setTitle(title)
        .setView(view)
        .setPositiveButton(android.R.string.ok, null)
        .setNegativeButton(R.string.cancel, null)
        .show()
    // set here, because a listener passed to the builder would always close the dialog
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val name = Folders.clean(input.text.toString())
        val problem = if (name.isEmpty()) R.string.err_folder_empty else check(name)
        if (problem != null) {
            input.error = getString(problem)
        } else {
            dialog.dismiss()
            onName(name)
        }
    }
}
