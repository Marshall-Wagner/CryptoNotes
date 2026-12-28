package com.cryptonotes.android

import android.app.Activity
import android.content.Context
import android.view.WindowManager
import androidx.core.content.edit

/** The settings on this phone. They are not secret, so they are saved unencrypted. */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Minutes without use after which the vault is locked, or 0 for never. */
    var lockAfter: Int
        get() = prefs.getInt("lockAfter", 5)
        set(value) = prefs.edit { putInt("lockAfter", value) }

    var lockOnLeave: Boolean
        get() = prefs.getBoolean("lockOnLeave", false)
        set(value) = prefs.edit { putBoolean("lockOnLeave", value) }

    /** Keep the notes out of screenshots and the recent apps screen. */
    var hideScreen: Boolean
        get() = prefs.getBoolean("hideScreen", true)
        set(value) = prefs.edit { putBoolean("hideScreen", value) }

    /** Days after which a note in the trash is deleted, or 0 for never. */
    var trashDays: Int
        get() = prefs.getInt("trashDays", 30)
        set(value) = prefs.edit { putInt("trashDays", value) }

    fun applyHideScreen(activity: Activity) {
        val flag = WindowManager.LayoutParams.FLAG_SECURE
        activity.window.setFlags(if (hideScreen) flag else 0, flag)
    }
}

fun Context.minutesText(minutes: Int): String = when (minutes) {
    0 -> getString(R.string.never)
    60 -> getString(R.string.one_hour)
    else -> resources.getQuantityString(R.plurals.minutes, minutes, minutes)
}

fun Context.daysText(days: Int): String =
    if (days == 0) getString(R.string.never) else resources.getQuantityString(R.plurals.days, days, days)
