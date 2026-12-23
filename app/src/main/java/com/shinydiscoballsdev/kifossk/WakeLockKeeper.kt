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

    private class Request(val path: String, var lastActive: Long)

    private val handler = Handler(Looper.getMainLooper())
    private val requests = HashMap<BusyPageBridge, HashMap<String, Request>>()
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
    internal fun started(page: BusyPageBridge, key: String, path: String) {
        requests.getOrPut(page) { HashMap() }[key] = Request(path, now())
        WakeLockLog.add("${page.name} start  $path")
        update()
    }

    @Synchronized
    internal fun active(page: BusyPageBridge, key: String) {
        requests[page]?.get(key)?.lastActive = now()
    }

    @Synchronized
    internal fun ended(page: BusyPageBridge, key: String, how: String) {
        val request = requests[page]?.remove(key) ?: return
        finished(page, request, how)
        update()
    }

    /** Drops this page's requests whose key fails the test (its document is gone). */
    @Synchronized
    internal fun keepOnly(page: BusyPageBridge, why: String, keep: (String) -> Boolean) {
        val open = requests[page] ?: return
        for (key in open.keys.filterNot(keep)) {
            finished(page, open.remove(key) ?: continue, why)
        }
        update()
    }

    @Synchronized
    internal fun hasRequests(page: BusyPageBridge): Boolean = !requests[page].isNullOrEmpty()

    @Synchronized
    fun isHeld(): Boolean = lock?.isHeld == true

    private fun finished(page: BusyPageBridge, request: Request, how: String) {
        idleSince = now()
        WakeLockLog.add("${page.name} $how  ${request.path}")
    }

    private fun now() = SystemClock.elapsedRealtime()

    // Takes or releases the lock to match the current state, and comes back
    // when that could change by itself.
    @Synchronized
    private fun update() {
        handler.removeCallbacks(recheck)
        val context = serviceContext
        if (context == null) {
            release("Keep Alive stopped")
            return
        }
        if (!KioskPrefs.getSleepWhenIdle(context)) {
            acquire(context, "always on")
            return
        }
        val now = now()
        for ((page, open) in requests) {
            for (key in open.filterValues { now - it.lastActive >= STUCK_REQUEST_MS }.keys) {
                finished(page, open.remove(key) ?: continue, "stuck")
            }
        }
        requests.values.removeAll { it.isEmpty() }
        val oldest = requests.values.flatMap { it.values }.minOfOrNull { it.lastActive }
        val next = if (oldest != null) oldest + STUCK_REQUEST_MS else idleSince + IDLE_DELAY_MS
        if (oldest == null && now >= next) {
            release("idle")
            return
        }
        acquire(context, "activity")
        handler.postDelayed(recheck, (next - now).coerceAtLeast(0L) + 50L)
    }

    private fun acquire(context: Context, why: String) {
        if (lock?.isHeld == true) return
        try {
            val held = lock ?: (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "${context.packageName}:KeepAlive")
                .also {
                    it.setReferenceCounted(false)
                    lock = it
                }
            held.acquire()
            WakeLockLog.lockChanged(true, why)
        } catch (e: RuntimeException) {
            Log.e(TAG, "Wake lock could not be taken", e)
        }
    }

    private fun release(why: String) {
        val held = lock ?: return
        lock = null
        try {
            if (held.isHeld) held.release()
        } catch (e: RuntimeException) {
            Log.w(TAG, "Wake lock release failed", e)
        }
        WakeLockLog.lockChanged(false, why)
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
    val name = "Page ${nextNumber()}"
    private val documents = HashSet<String>()
    private var closed = false

    @JavascriptInterface
    fun started(document: String, request: String, path: String) = synchronized(WakeLockKeeper) {
        if (!closed && document in documents) {
            WakeLockKeeper.started(this, "$document/$request", path.take(120))
        }
    }

    @JavascriptInterface
    fun active(document: String, request: String) =
        WakeLockKeeper.active(this, "$document/$request")

    @JavascriptInterface
    fun ended(document: String, request: String, how: String) =
        WakeLockKeeper.ended(this, "$document/$request", how.take(12))

    /** An id for the document about to be asked to report. */
    fun newDocument(): String = synchronized(WakeLockKeeper) {
        UUID.randomUUID().toString().also { documents.add(it) }
    }

    /** The document now showing ("" if it doesn't report): forget all others. */
    fun showing(document: String) = synchronized(WakeLockKeeper) {
        documents.clear()
        if (document.isNotEmpty()) documents.add(document)
        WakeLockKeeper.keepOnly(this, "page left") { it.startsWith("$document/") }
    }

    fun hasRequests(): Boolean = WakeLockKeeper.hasRequests(this)

    /** The tab closed or its page crashed. */
    fun close() = synchronized(WakeLockKeeper) {
        closed = true
        documents.clear()
        WakeLockKeeper.keepOnly(this, "tab closed") { false }
    }

    private companion object {
        private var count = 0
        @Synchronized private fun nextNumber() = ++count
    }
}
