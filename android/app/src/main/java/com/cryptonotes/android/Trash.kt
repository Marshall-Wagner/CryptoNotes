package com.cryptonotes.android

import java.io.File

/**
 * A deleted note stays in the vault, marked as trashed. Like a move to a folder this
 * has its own time, so it is carried over to other devices on import. Same rules as
 * renderer.js.
 */
object Trash {
    fun put(note: VaultStore.Note) = set(note, true)

    fun restore(note: VaultStore.Note) = set(note, false)

    private fun set(note: VaultStore.Note, trashed: Boolean) {
        note.trashed = trashed
        note.trashAt = System.currentTimeMillis()
    }

    /** Delete notes that have been in the trash for more than [days] days. */
    fun deleteOld(dir: File, vault: VaultStore.Vault, days: Int) {
        val limit = System.currentTimeMillis() - days * 24L * 60 * 60 * 1000
        val old = vault.notes.filter { it.trashed && it.trashAt < limit }
        if (days > 0 && old.isNotEmpty()) VaultStore.deleteNotes(dir, vault, old)
    }
}
