package com.shinydiscoballsdev.kifossk

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * While running (kt-viewer on screen), checks a few times a second whether
 * MainActivity says the "No Connection" page is showing; only then makes a
 * lightweight HTTP HEAD request to the target. It never stops itself, so it
 * cannot get stuck off. Network I/O never runs on the UI thread.
 */
class NoPagePinger(
    private val targetUrlProvider: () -> String,
    private val shouldPing: () -> Boolean,
    private val onSuccessfulPing: (String) -> Unit,
    // Every check's outcome, on the main thread: the HTTP status, or -1 when
    // the server did not answer at all. Lets the page explain what it sees.
    private val onPingStatus: (Int) -> Unit = {},
    // True when the target is SillyTavern on this phone: it answers at once,
    // so it's checked fast. A hosted server may be reached over slow mobile
    // data, so it gets longer to answer and is checked less often (less data).
    private val isOnPhone: (String) -> Boolean = { true }
) : AutoCloseable {

    companion object {
        private const val TAG = "NoPagePinger"
        // Only runs while the user is looking at kt-viewer, and a down server
        // refuses instantly, so frequent attempts cost almost nothing.
        private const val INTERVAL_MS = 300L
        private const val CONNECT_TIMEOUT_MS = 700
        private const val READ_TIMEOUT_MS = 700
        // Hosted server: HTTPS (and Cloudflare) over mobile data can take a few
        // seconds just to connect, and each check sets up a new secure
        // connection, so wait longer and check about once a second.
        private const val HOSTED_INTERVAL_MS = 1_000L
        private const val HOSTED_CONNECT_TIMEOUT_MS = 4_000
        private const val HOSTED_READ_TIMEOUT_MS = 4_000
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "kiTavern-url-pinger").apply { isDaemon = true }
    }
    private val inFlight = AtomicBoolean(false)
    // When the last check started (main thread only), to space hosted checks.
    private var lastPingStartedAt = 0L
    private val generation = AtomicInteger(0)

    @Volatile
    private var running = false

    private val ticker = object : Runnable {
        override fun run() {
            if (!running) return
            val runId = generation.get()
            // Not on the "No Connection" page (or settings open): just look again
            // next tick. Never stop here, so a missed page event can't leave the
            // checker off.
            if (shouldPing() && !inFlight.get()) {
                val target = targetUrlProvider()
                val onPhone = try { isOnPhone(target) } catch (_: Exception) { false }
                val now = SystemClock.uptimeMillis()
                val due = onPhone || now - lastPingStartedAt >= HOSTED_INTERVAL_MS
                if (due && inFlight.compareAndSet(false, true)) {
                    lastPingStartedAt = now
                    val connectTimeout = if (onPhone) CONNECT_TIMEOUT_MS else HOSTED_CONNECT_TIMEOUT_MS
                    val readTimeout = if (onPhone) READ_TIMEOUT_MS else HOSTED_READ_TIMEOUT_MS
                    try {
                        executor.execute {
                            try {
                                performPing(target, runId, connectTimeout, readTimeout)
                            } finally {
                                inFlight.set(false)
                            }
                        }
                    } catch (e: RuntimeException) {
                        inFlight.set(false)
                        Log.w(TAG, "Could not schedule URL ping", e)
                    }
                }
            }

            if (running && generation.get() == runId) {
                mainHandler.postDelayed(this, INTERVAL_MS)
            }
        }
    }

    fun start() {
        if (running) return
        generation.incrementAndGet()
        running = true
        mainHandler.removeCallbacks(ticker)
        mainHandler.post(ticker)
    }

    fun stop() {
        running = false
        generation.incrementAndGet()
        mainHandler.removeCallbacks(ticker)
        // Do not disconnect a network socket on the UI thread: some Android
        // implementations can block in disconnect(). The in-flight request has
        // short timeouts and finally closes its own connection; generation
        // invalidation prevents any callback from an old request.
    }

    private fun performPing(target: String, runId: Int, connectTimeout: Int, readTimeout: Int) {
        var connection: HttpURLConnection? = null
        try {
            if (!isCurrentRun(runId)) return
            val parsedUrl = URL(target)
            val headConnection = parsedUrl.openConnection() as? HttpURLConnection ?: return
            connection = headConnection
            if (!isCurrentRun(runId)) return

            headConnection.instanceFollowRedirects = true
            headConnection.requestMethod = "HEAD"
            headConnection.connectTimeout = connectTimeout
            headConnection.readTimeout = readTimeout
            headConnection.useCaches = false
            headConnection.setRequestProperty("Cache-Control", "no-cache, no-store")
            headConnection.setRequestProperty("Pragma", "no-cache")
            val status = headConnection.responseCode
            var finalStatus = status

            // Some servers do not implement HEAD. Fall back to a tiny GET in that case.
            if ((status == HttpURLConnection.HTTP_BAD_METHOD || status == HttpURLConnection.HTTP_NOT_IMPLEMENTED) &&
                isCurrentRun(runId)
            ) {
                headConnection.disconnect()
                val getConnection = parsedUrl.openConnection() as? HttpURLConnection ?: return
                connection = getConnection
                if (!isCurrentRun(runId)) return
                getConnection.requestMethod = "GET"
                getConnection.connectTimeout = connectTimeout
                getConnection.readTimeout = readTimeout
                getConnection.useCaches = false
                getConnection.setRequestProperty("Range", "bytes=0-0")
                getConnection.setRequestProperty("Cache-Control", "no-cache, no-store")
                finalStatus = getConnection.responseCode
                // Don't download the entire fallback GET body; we only need its status.
            }

            // A password-protected server (SillyTavern's basicAuthMode) answers
            // "401, log in please": it's up, and the page will ask for the login.
            val asksForLogin = finalStatus == HttpURLConnection.HTTP_UNAUTHORIZED &&
                connection?.getHeaderField("WWW-Authenticate") != null

            reportStatus(finalStatus, runId)
            // Any other HTTP error page (401 without a login request, 404, 500)
            // is NOT recovery.
            if ((finalStatus in 200..399 || asksForLogin) && isCurrentRun(runId)) {
                mainHandler.post {
                    // Network callbacks can arrive after focus, URL or Activity changes.
                    if (isCurrentRun(runId) && shouldPing()) {
                        onSuccessfulPing(target)
                    }
                }
            }
        } catch (e: Exception) {
            // Failure is expected while the target is offline; do not crash the app.
            Log.d(TAG, "Target ping failed: ${e.message}")
            reportStatus(-1, runId)
        } finally {
            if (connection != null) {
                connection.disconnect()
            }
        }
    }

    private fun reportStatus(status: Int, runId: Int) {
        if (!isCurrentRun(runId)) return
        mainHandler.post {
            if (isCurrentRun(runId) && shouldPing()) onPingStatus(status)
        }
    }

    private fun isCurrentRun(runId: Int): Boolean =
        running && generation.get() == runId

    override fun close() {
        stop()
        executor.shutdownNow()
    }
}
