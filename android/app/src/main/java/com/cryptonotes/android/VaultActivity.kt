package com.cryptonotes.android

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.util.concurrent.Executors

/**
 * A screen that shows the unlocked vault. Locks it as chosen in the settings. In the
 * background the time is not checked, but the app is locked before it is shown again.
 */
abstract class VaultActivity : AppCompatActivity() {

    protected val io = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private val check = Runnable { lockIfIdle(returning = false) }
    protected val settings by lazy { Settings(this) }

    override fun onStart() {
        super.onStart()
        Session.visible++
        settings.applyHideScreen(this)
    }

    override fun onResume() {
        super.onResume()
        Session.picking = false
        lockIfIdle(returning = true)
    }

    override fun onPause() {
        handler.removeCallbacks(check)
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        Session.visible--
        val left = Session.visible == 0 && !isChangingConfigurations && !Session.picking
        if (left && settings.lockOnLeave && !Session.isWorking) lock()
    }

    /** Touches and keys, but not in dialogs or on the screen keyboard. So text fields call touch() too. */
    override fun onUserInteraction() {
        super.onUserInteraction()
        Session.touch()
    }

    private fun lockIfIdle(returning: Boolean) {
        val minutes = settings.lockAfter
        val idle = Session.vault != null && Session.isIdle(minutes)
        if (idle && !lock()) Session.touch() // try again later
        if (Session.vault != null) handler.postDelayed(check, CHECK_EVERY)
        else showLockScreen(if (idle) minutes else 0, returning)
    }

    /** Lock because the user asked for it. */
    protected fun lockNow() {
        if (lock()) showLockScreen(0, askFingerprint = false)
    }

    /** Save and lock. Returns false if saving failed, then it stays open. */
    private fun lock(): Boolean {
        val vault = Session.vault ?: return true
        if (!saveBeforeLock(vault)) return false
        Session.vault = null
        return true
    }

    private fun showLockScreen(idleMinutes: Int, askFingerprint: Boolean) {
        window.decorView.visibility = View.INVISIBLE // or it could be seen until the other screen is there
        // the flags also close the screens behind this one
        startActivity(Intent(this, LockActivity::class.java)
            .putExtra(LockActivity.EXTRA_IDLE, idleMinutes)
            .putExtra(LockActivity.EXTRA_ASK_FINGERPRINT, askFingerprint)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
    }

    /** Write what is not saved yet. Returns false if that failed. */
    protected open fun saveBeforeLock(vault: VaultStore.Vault): Boolean = !Session.unsaved || save(vault)

    protected fun saveInBackground(vault: VaultStore.Vault) = io.execute { save(vault) }

    /** Blocks. Tells the user if it failed, and returns false. */
    protected fun save(vault: VaultStore.Vault): Boolean = trySaving { VaultStore.save(filesDir, vault) }

    /** Delete notes for good. Blocks, and tells the user if saving failed. */
    protected fun deleteNotes(vault: VaultStore.Vault, notes: List<VaultStore.Note>) =
        trySaving { VaultStore.deleteNotes(filesDir, vault, notes) }

    private fun trySaving(write: () -> Unit): Boolean {
        try {
            write()
            Session.unsaved = false
        } catch (e: Exception) {
            Session.unsaved = true
            runOnUiThread { Toast.makeText(applicationContext, R.string.err_save, Toast.LENGTH_LONG).show() }
        }
        return !Session.unsaved
    }

    private companion object {
        const val CHECK_EVERY = 5000L
    }
}
