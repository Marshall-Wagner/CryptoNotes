package com.cryptonotes.android

import android.content.Context
import android.net.Uri
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.io.IOException
import java.util.concurrent.Executor

/** Copy a picked document to the cache, so it can be opened as a file. Delete it when done. */
fun Context.copyToCache(uri: Uri): File {
    val file = File(cacheDir, "import.tmp")
    val input = contentResolver.openInputStream(uri) ?: throw IOException("Cannot open the file")
    input.use { i -> file.outputStream().use { o -> i.copyTo(o) } }
    return file
}

/** What is wrong with a new password, or null. */
fun Context.newPasswordProblem(password: String, repeated: String): String? = when {
    password.length < VaultStore.MIN_PASSWORD -> getString(R.string.err_short_password, VaultStore.MIN_PASSWORD)
    password != repeated -> getString(R.string.err_pw_mismatch)
    else -> null
}

/**
 * Ask for the password of an encrypted export until it fits or the user cancels.
 * [onOpen] gets the decrypted export, on the [io] thread.
 */
fun AppCompatActivity.askExportPassword(file: File, io: Executor, onOpen: (VaultStore.Vault) -> Unit) {
    val view = layoutInflater.inflate(R.layout.dialog_export_password, null)
    val password = view.findViewById<TextView>(R.id.exportPw)
    val error = view.findViewById<TextView>(R.id.exportPwError)
    val ok = view.findViewById<View>(R.id.exportPwOk)
    password.doAfterTextChanged { Session.touch() }
    val dialog = MaterialAlertDialogBuilder(this).setView(view).setCancelable(false).create()

    view.findViewById<View>(R.id.exportPwCancel).setOnClickListener {
        dialog.dismiss()
        file.delete()
    }
    ok.setOnClickListener {
        ok.isEnabled = false
        error.text = getString(R.string.deriving_key)
        io.execute {
            try {
                val export = VaultStore.openExport(file, password.text.toString())
                runOnUiThread { dialog.dismiss() }
                onOpen(export)
            } catch (e: Exception) {
                runOnUiThread {
                    ok.isEnabled = true
                    error.text = getString(if (e is WrongPasswordException) R.string.err_wrong_password else R.string.err_import)
                }
            }
        }
    }
    dialog.show()
}
