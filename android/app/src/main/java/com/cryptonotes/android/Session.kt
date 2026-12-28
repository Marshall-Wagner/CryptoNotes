package com.cryptonotes.android

import android.os.SystemClock
import java.util.concurrent.atomic.AtomicInteger

/** The unlocked vault, shared by the activities until it is locked. See [VaultActivity]. */
object Session {
    private const val MINUTE = 60 * 1000L

    var vault: VaultStore.Vault? = null

    /** The note that was open when it was locked. */
    var openNote: String? = null

    /** Whether the last save failed, so locking would lose a change. */
    @Volatile var unsaved = false

    /** How many screens with the vault are on the display. */
    var visible = 0

    /** Whether the user is choosing a file, which happens in another app. */
    var picking = false

    private val running = AtomicInteger()
    val isWorking get() = running.get() > 0
    @Volatile private var lastUse = 0L

    fun touch() {
        lastUse = SystemClock.elapsedRealtime()
    }

    /** Run something that uses the vault for longer, like an import. It isn't locked meanwhile. */
    fun <T> working(block: () -> T): T {
        running.incrementAndGet()
        try {
            return block()
        } finally {
            touch()
            running.decrementAndGet()
        }
    }

    /** Whether it was not used for this long. Never for 0 minutes. */
    fun isIdle(minutes: Int): Boolean =
        minutes > 0 && !isWorking && SystemClock.elapsedRealtime() - lastUse >= minutes * MINUTE
}
