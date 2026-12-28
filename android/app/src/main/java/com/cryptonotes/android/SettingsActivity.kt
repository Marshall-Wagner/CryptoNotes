package com.cryptonotes.android

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.core.widget.doAfterTextChanged
import com.cryptonotes.android.databinding.ActivitySettingsBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** Locking, trash, fingerprint and the master password. */
@SuppressLint("NewApi") // the fingerprint switch is only shown where it is supported
class SettingsActivity : VaultActivity() {

    private lateinit var b: ActivitySettingsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.backBtn.setOnClickListener { finish() }
        b.lockAfterBtn.setOnClickListener {
            choose(R.string.set_lock_after, listOf(1, 2, 5, 10, 15, 30, 60, 0), settings.lockAfter, ::minutesText) {
                settings.lockAfter = it
            }
        }
        b.trashDaysBtn.setOnClickListener {
            choose(R.string.set_trash_days, listOf(7, 30, 90, 0), settings.trashDays, ::daysText) {
                settings.trashDays = it
            }
        }
        b.lockOnLeaveSwitch.setOnClickListener { settings.lockOnLeave = b.lockOnLeaveSwitch.isChecked }
        b.hideScreenSwitch.setOnClickListener {
            settings.hideScreen = b.hideScreenSwitch.isChecked
            settings.applyHideScreen(this)
        }
        b.fingerprintSwitch.setOnClickListener {
            if (b.fingerprintSwitch.isChecked) turnOnFingerprint() else Fingerprint(this).turnOff()
        }
        b.passwordBtn.setOnClickListener { showChangePasswordDialog() }
        show()
    }

    private fun show() {
        b.lockAfterBtn.text = minutesText(settings.lockAfter)
        b.trashDaysBtn.text = daysText(settings.trashDays)
        b.lockOnLeaveSwitch.isChecked = settings.lockOnLeave
        b.hideScreenSwitch.isChecked = settings.hideScreen
        val supported = supportsFingerprint()
        b.fingerprintSwitch.visibility = if (supported) View.VISIBLE else View.GONE
        b.fingerprintSwitch.isChecked = supported && Fingerprint(this).isOn
    }

    private fun choose(title: Int, values: List<Int>, current: Int, label: (Int) -> String, onChoose: (Int) -> Unit) {
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setSingleChoiceItems(values.map(label).toTypedArray(), values.indexOf(current)) { dialog, i ->
                onChoose(values[i])
                show()
                dialog.dismiss()
            }
            .show()
    }

    private fun turnOnFingerprint() {
        val key = Session.vault?.key ?: return
        Fingerprint(this).turnOn(key) { message ->
            if (message != null) toast(message)
            show()
        }
    }

    // Change password

    private fun showChangePasswordDialog() {
        val dlg = layoutInflater.inflate(R.layout.dialog_change_password, null)
        val oldPw = dlg.findViewById<TextView>(R.id.oldPw)
        val newPw = dlg.findViewById<TextView>(R.id.newPw)
        val newPw2 = dlg.findViewById<TextView>(R.id.newPw2)
        val err = dlg.findViewById<TextView>(R.id.pwError)
        for (field in listOf(oldPw, newPw, newPw2)) field.doAfterTextChanged { Session.touch() }

        val dialog = MaterialAlertDialogBuilder(this)
            .setView(dlg)
            .create()

        dlg.findViewById<View>(R.id.pwCancel).setOnClickListener { dialog.dismiss() }
        dlg.findViewById<View>(R.id.pwOk).setOnClickListener {
            val o = oldPw.text.toString(); val n = newPw.text.toString(); val n2 = newPw2.text.toString()
            val problem = newPasswordProblem(n, n2)
            if (problem != null) {
                err.text = problem
                return@setOnClickListener
            }
            io.execute {
                try {
                    Session.working {
                        Session.vault = VaultStore.changePassword(filesDir, Session.vault!!, o, n)
                    }
                    runOnUiThread {
                        dialog.dismiss()
                        toast(getString(R.string.password_changed))
                        // the vault has a new key now
                        if (b.fingerprintSwitch.isChecked) turnOnFingerprint()
                    }
                } catch (e: Exception) {
                    val msg = if (e is WrongPasswordException) R.string.err_wrong_password else R.string.err_generic
                    runOnUiThread { err.text = getString(msg) }
                }
            }
        }
        dialog.show()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
