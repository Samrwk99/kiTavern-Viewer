package com.shinydiscoballsdev.kifossk

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.webkit.JavascriptInterface
import java.util.UUID

/**
 * Keep Alive's wake lock, which stops the phone sleeping while the screen is off.
 *
 * Held the whole time Keep Alive runs or, with "Let phone sleep when idle" on,
 * only while a page has a request open (any request, from SillyTavern or an
 * extension) and for IDLE_DELAY_MS after the last one. If in doubt it stays held.
 *
 * Process-wide, not part of MainActivity: tabs parked after a swipe-away keep
 * working with no Activity. Pages report from a WebView thread, so all state is
 * guarded by this object.
 */
object WakeLockKeeper {
    private const val TAG = "WakeLockKeeper"
    // Long enough for extensions that work in batches with pauses between them.
    const val IDLE_DELAY_MS = 90_000L
    // A request that sends nothing for this long is taken to be stuck.
    const val STUCK_REQUEST_MS = 30 * 60_000L

    private val handler = Handler(Looper.getMainLooper())
    // Each page's open requests, with when each last did something.
    private val requests = HashMap<BusyPageBridge, HashMap<String, Long>>()
    private var lock: PowerManager.WakeLock? = null
    private var serviceContext: Context? = null
    private var idleSince = 0L
    private val recheck = Runnable { update() }

    /** Keep Alive is running (called again whenever it's re-started). */
    @Synchronized
    fun onServiceRunning(context: Context) {
        if (serviceContext == null) idleSince = now()
        serviceContext = context.applicationContext
        update()
    }

    @Synchronized
    fun onServiceStopped() {
        serviceContext = null
        update()
    }

    /** "Let phone sleep when idle" was switched. */
    @Synchronized
    fun onSettingChanged() {
        idleSince = now()
        update()
    }

    /** Something is happening that isn't a request (a page starts or finishes loading). */
    @Synchronized
    fun noteActivity() {
        idleSince = now()
        update()
    }

    @Synchronized
    internal fun started(page: BusyPageBridge, key: String) {
        requests.getOrPut(page) { HashMap() }[key] = now()
        update()
    }

    @Synchronized
    internal fun active(page: BusyPageBridge, key: String) {
        requests[page]?.let { if (key in it) it[key] = now() }
    }

    @Synchronized
    internal fun ended(page: BusyPageBridge, key: String) {
        requests[page]?.remove(key) ?: return
        idleSince = now()
        update()
    }

    /** Drops this page's requests whose key fails the test (its document is gone). */
    @Synchronized
    internal fun keepOnly(page: BusyPageBridge, keep: (String) -> Boolean) {
        val open = requests[page] ?: return
        if (open.keys.retainAll(keep)) idleSince = now()
        update()
    }

    @Synchronized
    internal fun hasRequests(page: BusyPageBridge): Boolean = !requests[page].isNullOrEmpty()

    @Synchronized
    fun isHeld(): Boolean = lock?.isHeld == true

    private fun now() = SystemClock.elapsedRealtime()

    // Takes or releases the lock to match the current state, and comes back
    // when that could change by itself.
    @Synchronized
    private fun update() {
        handler.removeCallbacks(recheck)
        val context = serviceContext
        if (context == null) {
            release()
            return
        }
        if (!KioskPrefs.getSleepWhenIdle(context)) {
            acquire(context)
            return
        }
        val now = now()
        for (open in requests.values) {
            if (open.values.removeAll { now - it >= STUCK_REQUEST_MS }) idleSince = now
        }
        requests.values.removeAll { it.isEmpty() }
        val oldest = requests.values.flatMap { it.values }.minOrNull()
        val next = if (oldest != null) oldest + STUCK_REQUEST_MS else idleSince + IDLE_DELAY_MS
        if (oldest == null && now >= next) {
            release()
            return
        }
        acquire(context)
        handler.postDelayed(recheck, (next - now).coerceAtLeast(0L) + 50L)
    }

    private fun acquire(context: Context) {
        if (lock?.isHeld == true) return
        try {
            val held = lock ?: (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "${context.packageName}:KeepAlive")
                .also {
                    it.setReferenceCounted(false)
                    lock = it
                }
            held.acquire()
        } catch (e: RuntimeException) {
            Log.e(TAG, "Wake lock could not be taken", e)
        }
    }

    private fun release() {
        val held = lock ?: return
        lock = null
        try {
            if (held.isHeld) held.release()
        } catch (e: RuntimeException) {
            Log.w(TAG, "Wake lock release failed", e)
        }
    }
}

/**
 * How one tab's page reports its requests (window.KiTavernBusy, used by
 * busy_watcher.js). Kept with the WebView through rotation and swipe-away.
 *
 * Every report carries the id of the document it comes from. Ids are handed out
 * by the app, so frames inside the page can't report, and requests of a
 * document that has since been replaced can be told apart.
 */
class BusyPageBridge {
    private val documents = HashSet<String>()
    private var closed = false

    @JavascriptInterface
    fun started(document: String, request: String) = synchronized(WakeLockKeeper) {
        if (!closed && document in documents) {
            WakeLockKeeper.started(this, "$document/$request")
        }
    }

    @JavascriptInterface
    fun active(document: String, request: String) =
        WakeLockKeeper.active(this, "$document/$request")

    @JavascriptInterface
    fun ended(document: String, request: String) =
        WakeLockKeeper.ended(this, "$document/$request")

    /** An id for the document about to be asked to report. */
    fun newDocument(): String = synchronized(WakeLockKeeper) {
        UUID.randomUUID().toString().also { documents.add(it) }
    }

    /** The document now showing ("" if it doesn't report): forget all others. */
    fun showing(document: String) = synchronized(WakeLockKeeper) {
        documents.clear()
        if (document.isNotEmpty()) documents.add(document)
        WakeLockKeeper.keepOnly(this) { it.startsWith("$document/") }
    }

    fun hasRequests(): Boolean = WakeLockKeeper.hasRequests(this)

    /** The tab closed or its page crashed. */
    fun close() = synchronized(WakeLockKeeper) {
        closed = true
        documents.clear()
        WakeLockKeeper.keepOnly(this) { false }
    }
}
