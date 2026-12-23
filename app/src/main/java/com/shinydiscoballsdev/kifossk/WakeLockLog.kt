package com.shinydiscoballsdev.kifossk

import android.os.SystemClock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * TEST BUILD ONLY: what kept the phone awake, shown in settings. In memory,
 * limited in size, request paths only (never message text or query strings).
 */
object WakeLockLog {
    private const val MAX_LINES = 500
    private val lines = ArrayDeque<String>()
    private val startedAt = SystemClock.elapsedRealtime()
    private val sleptAtStart = slept()
    private var heldSince = 0L
    private var heldTotal = 0L

    @Synchronized
    fun add(text: String) {
        lines.addLast(SimpleDateFormat("dd/MM HH:mm:ss", Locale.US).format(Date()) + "  " + text)
        while (lines.size > MAX_LINES) lines.removeFirst()
    }

    @Synchronized
    fun lockChanged(held: Boolean, why: String) {
        val now = SystemClock.elapsedRealtime()
        if (held) heldSince = now
        else if (heldSince > 0L) {
            heldTotal += now - heldSince
            heldSince = 0L
        }
        add(if (held) "== LOCK ON ($why)" else "== LOCK OFF ($why)")
    }

    @Synchronized
    fun text(): String {
        val now = SystemClock.elapsedRealtime()
        val held = heldTotal + if (heldSince > 0L) now - heldSince else 0L
        return "App running: ${duration(now - startedAt)}\n" +
            "Lock held: ${duration(held)}\n" +
            "Phone actually slept: ${duration(slept() - sleptAtStart)}\n\n" +
            lines.reversed().joinToString("\n")
    }

    @Synchronized
    fun clear() = lines.clear()

    // Deep sleep since boot: uptimeMillis stops during it, elapsedRealtime doesn't.
    private fun slept() = SystemClock.elapsedRealtime() - SystemClock.uptimeMillis()

    private fun duration(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) "${s / 3600}h ${s % 3600 / 60}m" else "${s / 60}m ${s % 60}s"
    }
}
