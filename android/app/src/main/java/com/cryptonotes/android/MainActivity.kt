package com.cryptonotes.android

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.cryptonotes.android.databinding.ActivityMainBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Note list: search, folders, trash, tag filter chips, new note, import/export. */
class MainActivity : VaultActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var adapter: NoteAdapter

    private var query: String = ""
    private var activeTag: String? = null
    private var activeFolder: String? = null // see Folders.contains()

    // SAF pickers

    private val importPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) doImport(uri)
    }

    private val exportPicker = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) doExport(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Session.vault == null) {
            // Android killed the app in the background, so unlock again
            startActivity(Intent(this, LockActivity::class.java))
            finish()
            return
        }
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        adapter = NoteAdapter { note -> openNote(note.id) }
        b.noteList.layoutManager = LinearLayoutManager(this)
        b.noteList.adapter = adapter

        b.searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun afterTextChanged(s: Editable?) {
                Session.touch()
                query = s?.toString().orEmpty()
                refreshList()
            }
        })

        b.newNoteBtn.setOnClickListener { openNote(null) }
        b.folderBtn.setOnClickListener { pickFolder() }
        b.renameFolderBtn.setOnClickListener { renameFolder() }
        b.deleteFolderBtn.setOnClickListener { deleteFolder() }
        b.emptyTrashBtn.setOnClickListener { emptyTrash() }
        b.importBtn.setOnClickListener {
            Session.picking = true
            importPicker.launch(arrayOf("*/*"))
        }
        b.exportBtn.setOnClickListener {
            Session.picking = true
            exportPicker.launch(exportName())
        }
        b.settingsBtn.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        b.lockBtn.setOnClickListener { lockNow() }

        refreshList()
    }

    override fun onResume() {
        super.onResume()
        refreshList()
    }

    private fun exportName() =
        "cryptonotes-" + SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date()) + ".cryptonotes"

    // List / tags

    private fun refreshList() {
        val v = Session.vault ?: return
        buildFolderBar(v)
        buildTagBar(v)
        adapter.submit(filteredNotes(v))
        b.emptyHint.visibility = if (v.notes.all { it.trashed } && activeFolder == null) View.VISIBLE else View.GONE
    }

    private fun filteredNotes(v: VaultStore.Vault): List<VaultStore.Note> {
        val q = query.trim().lowercase(Locale.ROOT)
        val folder = if (q.isNotEmpty() && activeFolder != Folders.TRASH) null else activeFolder // search looks everywhere else
        return v.notes.asSequence()
            .filter { Folders.contains(folder, it) }
            .filter { activeTag == null || it.tags.contains(activeTag) }
            .filter { q.isEmpty() || it.title.lowercase(Locale.ROOT).contains(q) || it.body.lowercase(Locale.ROOT).contains(q) }
            .sortedByDescending { it.updatedAt }
            .toList()
    }

    private fun buildTagBar(v: VaultStore.Vault) {
        b.tagBar.removeAllViews()
        val tags = v.notes.filter { Folders.contains(activeFolder, it) }.flatMap { it.tags }.distinct().sorted()
        b.tagBarScroll.visibility = if (tags.isEmpty()) View.GONE else View.VISIBLE

        for (tag in tags) {
            val chip = LayoutInflater.from(this).inflate(R.layout.view_tag_chip, b.tagBar, false) as TextView
            chip.text = tag
            val isActive = tag == activeTag
            chip.isSelected = isActive
            chip.setBackgroundResource(if (isActive) R.drawable.bg_chip_active else R.drawable.bg_chip)
            chip.setOnClickListener {
                activeTag = if (isActive) null else tag
                refreshList()
            }
            b.tagBar.addView(chip)
        }
    }

    private fun openNote(id: String?) {
        if (id == null && activeFolder == Folders.TRASH) activeFolder = null
        val i = Intent(this, EditorActivity::class.java)
        if (id != null) i.putExtra(EditorActivity.EXTRA_NOTE_ID, id)
        else if (!activeFolder.isNullOrEmpty()) i.putExtra(EditorActivity.EXTRA_FOLDER, activeFolder)
        startActivity(i)
    }

    // Folders

    private fun buildFolderBar(v: VaultStore.Vault) {
        if (activeFolder != null && v.notes.none { Folders.contains(activeFolder, it) }) activeFolder = null
        b.folderBar.visibility = if (v.notes.any { it.folder != null || it.trashed }) View.VISIBLE else View.GONE
        b.folderBtn.text = folderLabel(v, activeFolder)
        val inTrash = activeFolder == Folders.TRASH
        val named = if (activeFolder.isNullOrEmpty() || inTrash) View.GONE else View.VISIBLE
        b.renameFolderBtn.visibility = named
        b.deleteFolderBtn.visibility = named
        b.emptyTrashBtn.visibility = if (inTrash) View.VISIBLE else View.GONE
    }

    private fun folderLabel(v: VaultStore.Vault, folder: String?): String {
        val name = when (folder) {
            null -> getString(R.string.all_notes)
            "" -> getString(R.string.no_folder)
            Folders.TRASH -> getString(R.string.trash)
            else -> folder
        }
        val count = v.notes.count { Folders.contains(folder, it) }
        return getString(R.string.folder_with_count, name, count)
    }

    private fun pickFolder() {
        val v = Session.vault ?: return
        val names = Folders.names(v.notes)
        val folders = listOf(null) + names + listOf("", Folders.TRASH).filter { folder ->
            v.notes.any { Folders.contains(folder, it) } && (folder == Folders.TRASH || names.isNotEmpty())
        }
        MaterialAlertDialogBuilder(this)
            .setItems(folders.map { folderLabel(v, it) }.toTypedArray()) { _, i ->
                activeFolder = folders[i]
                activeTag = null
                refreshList()
                b.noteList.scrollToPosition(0)
            }
            .show()
    }

    private fun renameFolder() {
        val v = Session.vault ?: return
        val old = activeFolder ?: return
        val check = { name: String ->
            if (Folders.find(v.notes, name) in listOf(null, old)) null else R.string.err_folder_exists
        }
        askFolderName(R.string.rename_folder, old, check) { name ->
            if (name != old) {
                Folders.rename(v.notes, old, name)
                activeFolder = name
                foldersChanged(v)
            }
        }
    }

    private fun deleteFolder() {
        val v = Session.vault ?: return
        val folder = activeFolder ?: return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.delete_folder)
            .setMessage(getString(R.string.delete_folder_confirm, folder))
            .setPositiveButton(R.string.delete) { _, _ ->
                Folders.delete(v.notes, folder)
                activeFolder = ""
                foldersChanged(v)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun emptyTrash() {
        val v = Session.vault ?: return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.empty_trash)
            .setMessage(R.string.empty_trash_confirm)
            .setPositiveButton(R.string.delete) { _, _ ->
                io.execute {
                    deleteNotes(v, v.notes.filter { it.trashed })
                    runOnUiThread { refreshList() }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun foldersChanged(v: VaultStore.Vault) {
        refreshList()
        saveInBackground(v)
    }

    // Import / export

    private fun doImport(uri: Uri) {
        val v = Session.vault ?: return
        io.execute {
            try {
                val file = copyToCache(uri)
                if (!VaultStore.isExport(file)) return@execute Session.working { importOther(v, file) }
                val export = VaultStore.openExport(file, v.key)
                if (export != null) importExport(v, file, export)
                else runOnUiThread { askExportPassword(file, io) { importExport(v, file, it) } }
            } catch (e: Exception) {
                importFailed()
            }
        }
    }

    private fun importExport(v: VaultStore.Vault, file: File, export: VaultStore.Vault) {
        try {
            if (Session.vault !== v) return // locked in the meantime
            imported(summary(Session.working { VaultStore.importExport(filesDir, v, file, export) }))
        } catch (e: Exception) {
            importFailed()
        } finally {
            file.delete()
        }
    }

    /** Joplin exports and older, unencrypted JSON exports. */
    private fun importOther(v: VaultStore.Vault, file: File) {
        try {
            if (JoplinExport.isJex(file)) {
                JoplinExport(file).use { jex ->
                    val result = VaultStore.importNotes(filesDir, v, jex.notes, jex::image)
                    imported(summary(result) +
                        if (jex.attachments > 0) getString(R.string.skipped_attachments, jex.attachments) else "")
                }
            } else {
                val added = VaultStore.importPlainJson(v, file.readText()).added
                VaultStore.save(filesDir, v)
                imported(getString(R.string.imported_count, added))
            }
        } finally {
            file.delete() // may hold unencrypted notes
        }
    }

    private fun summary(r: VaultStore.MergeResult) =
        getString(R.string.imported_summary, r.added, r.updated) +
            if (r.missingImages > 0) getString(R.string.missing_images, r.missingImages) else ""

    private fun imported(msg: String) = runOnUiThread {
        toast(msg)
        refreshList()
    }

    private fun importFailed() = runOnUiThread { toast(getString(R.string.err_import)) }

    private fun doExport(uri: Uri) {
        val v = Session.vault ?: return
        io.execute {
            try {
                // "wt": replace the whole file if an existing one was picked
                Session.working { VaultStore.export(filesDir, v, contentResolver.openOutputStream(uri, "wt")!!) }
                runOnUiThread { toast(getString(R.string.exported_ok)) }
            } catch (e: Exception) {
                runOnUiThread { toast(getString(R.string.err_export)) }
            }
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    // Adapter

    inner class NoteAdapter(private val onClick: (VaultStore.Note) -> Unit) :
        RecyclerView.Adapter<NoteAdapter.VH>() {

        private var items: List<VaultStore.Note> = emptyList()
        private val df = SimpleDateFormat("MMM d, yyyy  HH:mm", Locale.getDefault())

        fun submit(list: List<VaultStore.Note>) {
            items = list
            notifyDataSetChanged()
        }

        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            val title: TextView = view.findViewById(R.id.noteTitle)
            val snippet: TextView = view.findViewById(R.id.noteSnippet)
            val meta: TextView = view.findViewById(R.id.noteMeta)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_note, parent, false))

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val n = items[position]
            holder.title.text = n.title.ifBlank { getString(R.string.untitled) }
            holder.snippet.text = n.body.lineSequence().firstOrNull { it.isNotBlank() }?.take(120).orEmpty()
            val folder = n.folder.takeIf { activeFolder == null || activeFolder == Folders.TRASH || query.isNotBlank() }
            holder.meta.text = listOfNotNull(df.format(Date(n.updatedAt)), folder, n.tags.joinToString(", "))
                .filter { it.isNotEmpty() }.joinToString("    ")
            holder.itemView.setOnClickListener { onClick(n) }
        }
    }
}
