package com.cryptonotes.android

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.cryptonotes.android.databinding.ActivityLockBinding
import java.util.concurrent.Executors

/** Launcher screen: create a vault on first run, otherwise unlock it. */
@SuppressLint("NewApi") // the fingerprint is only used where it is supported
class LockActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_IDLE = "idle" // minutes without use, if that is why it was locked
        const val EXTRA_ASK_FINGERPRINT = "ask" // right away, without pressing the button
    }

    private lateinit var b: ActivityLockBinding
    private val io = Executors.newSingleThreadExecutor()
    private var askFingerprint = false
    private var keyChanged = false // the vault got a new key while unlocking

    private val importPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) doImport(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityLockBinding.inflate(layoutInflater)
        setContentView(b.root)
        Settings(this).applyHideScreen(this)

        if (VaultStore.hasVault(filesDir)) showUnlockMode() else showCreateMode()

        b.unlockBtn.setOnClickListener { doUnlock() }
        b.fingerprintBtn.setOnClickListener { unlockWithFingerprint() }
        b.createBtn.setOnClickListener { doCreate() }
        b.importVaultBtn.setOnClickListener { importPicker.launch(arrayOf("*/*")) }
    }

    override fun onResume() {
        super.onResume()
        if (askFingerprint) unlockWithFingerprint()
        askFingerprint = false
    }

    private fun showUnlockMode() {
        b.lockTitle.text = getString(R.string.app_name)
        val idle = intent.getIntExtra(EXTRA_IDLE, 0)
        b.lockSubtitle.text = if (idle > 0) getString(R.string.lock_subtitle_idle, minutesText(idle))
            else getString(R.string.lock_subtitle_unlock)
        b.masterPassword2.visibility = View.GONE
        b.unlockBtn.visibility = View.VISIBLE
        b.createBtn.visibility = View.GONE
        b.importVaultBtn.visibility = View.GONE
        if (supportsFingerprint() && Fingerprint(this).isOn) {
            b.fingerprintBtn.visibility = View.VISIBLE
            askFingerprint = intent.getBooleanExtra(EXTRA_ASK_FINGERPRINT, true)
        }
    }

    private fun showCreateMode() {
        b.lockTitle.text = getString(R.string.app_name)
        b.lockSubtitle.text = getString(R.string.lock_subtitle_create, VaultStore.MIN_PASSWORD)
        b.masterPassword2.visibility = View.VISIBLE
        b.unlockBtn.visibility = View.GONE
        b.createBtn.visibility = View.VISIBLE
        b.importVaultBtn.visibility = View.VISIBLE
    }

    private fun doUnlock() {
        val pw = b.masterPassword.text.toString()
        if (pw.isEmpty()) return showError(getString(R.string.err_empty_password))
        unlock(R.string.err_wrong_password) {
            val vault = VaultStore.unlock(filesDir, pw)
            val updated = try { VaultStore.update(filesDir, vault, pw) } catch (e: Exception) { vault } // tried again next time
            keyChanged = updated !== vault
            updated
        }
    }

    private fun unlockWithFingerprint() = Fingerprint(this).unlock { key, message ->
        if (key != null) unlock(R.string.err_fingerprint_changed) {
            try {
                VaultStore.unlock(filesDir, key)
            } catch (e: WrongPasswordException) {
                Fingerprint(this).turnOff()
                throw e
            }
        }
        else if (message != null) showError(message)
        if (!Fingerprint(this).isOn) b.fingerprintBtn.visibility = View.GONE
    }

    /** [wrong] is the message for when the password or key does not fit. */
    private fun unlock(wrong: Int, open: () -> VaultStore.Vault) {
        busy(true)
        io.execute {
            try {
                val vault = open()
                try {
                    Trash.deleteOld(filesDir, vault, Settings(this).trashDays)
                } catch (e: Exception) { /* tried again next time */ }
                runOnUiThread {
                    busy(false)
                    // the fingerprint opens the vault with its key, so it needs the new one
                    if (keyChanged && supportsFingerprint() && Fingerprint(this).isOn)
                        Fingerprint(this).turnOn(vault.key) { enter(vault) }
                    else enter(vault)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    busy(false)
                    showError(getString(if (e is WrongPasswordException) wrong else R.string.err_generic))
                }
            }
        }
    }

    private fun enter(vault: VaultStore.Vault) {
        Session.vault = vault
        Session.touch()
        startActivity(Intent(this, MainActivity::class.java))
        val open = Session.openNote
        Session.openNote = null
        if (vault.notes.any { it.id == open })
            startActivity(Intent(this, EditorActivity::class.java).putExtra(EditorActivity.EXTRA_NOTE_ID, open))
        finish()
    }

    /** First run: start with a vault exported from the Windows app (or another phone). */
    private fun doImport(uri: Uri) {
        io.execute {
            try {
                val file = copyToCache(uri)
                if (!VaultStore.isExport(file)) {
                    file.delete()
                    return@execute runOnUiThread { showError(getString(R.string.err_not_a_vault)) }
                }
                runOnUiThread {
                    askExportPassword(file, io) { export ->
                        // same salt and key, so the vault keeps the password it was exported with
                        val vault = VaultStore.Vault(export.salt, export.scrypt, export.key)
                        VaultStore.importExport(filesDir, vault, file, export)
                        file.delete()
                        runOnUiThread { enter(vault) }
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { showError(getString(R.string.err_not_a_vault)) }
            }
        }
    }

    private fun doCreate() {
        val pw = b.masterPassword.text.toString()
        val pw2 = b.masterPassword2.text.toString()
        newPasswordProblem(pw, pw2)?.let { return showError(it) }
        busy(true)
        io.execute {
            try {
                val vault = VaultStore.create(filesDir, pw)
                runOnUiThread { busy(false); enter(vault) }
            } catch (e: Exception) {
                runOnUiThread {
                    busy(false)
                    showError(e.message ?: getString(R.string.err_generic))
                }
            }
        }
    }

    private fun busy(on: Boolean) {
        b.lockProgress.visibility = if (on) View.VISIBLE else View.GONE
        b.unlockBtn.isEnabled = !on
        b.fingerprintBtn.isEnabled = !on
        b.createBtn.isEnabled = !on
        b.importVaultBtn.isEnabled = !on
        b.masterPassword.isEnabled = !on
        b.masterPassword2.isEnabled = !on
    }

    private fun showError(msg: String) {
        b.lockError.text = msg
        b.lockError.visibility = View.VISIBLE
    }
}