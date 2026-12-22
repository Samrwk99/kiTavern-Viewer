package com.shinydiscoballsdev.kifossk

import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.text.InputType
import android.util.TypedValue
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.webkit.HttpAuthHandler
import android.webkit.WebView
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

/**
 * Logging in to a server that asks for a username and password before
 * showing anything (SillyTavern's basicAuthMode, or a proxy in front of it),
 * the way a browser does:
 *
 * - A saved login for the server is used automatically (the last one used),
 *   unless "Auto sign-in" is off in Saved Credentials.
 * - Otherwise, or if it's rejected, a login box asks, listing any saved
 *   logins to pick from, and saying so when a login was wrong.
 * - After a typed login works, "Save login?" (Save / Not now / Never for
 *   this site), or "Update saved password?" for a known username, unless
 *   "Save sign-in info" is off in Saved Credentials.
 *
 * Android keeps an accepted login until the app is closed, so reloads and
 * the server dropping out don't ask again.
 *
 * isOwnAddress: whether an IP is (or was) this phone's. mainFrameUrl: the
 * page most recently requested in the asking tab, to learn the server's
 * scheme and port (Android only passes the host name).
 */
class HttpLoginPrompt(
    private val activity: AppCompatActivity,
    private val isOwnAddress: (String) -> Boolean,
    private val mainFrameUrl: (WebView) -> String?
) {
    private class Site(val key: String, val url: String, val secure: Boolean)

    // A login sent to the server, waiting to see whether the page then loads.
    private class Pending(
        val site: Site, val username: String, val password: String,
        val savedId: String?, val at: Long
    )

    private var loginDialog: AlertDialog? = null
    private var loginDialogSite: String? = null
    // Requests waiting for the login box (a page can ask several at once).
    private val waiting = mutableListOf<HttpAuthHandler>()
    private var pending: Pending? = null
    // The login just sent, also given to the page's other requests asking now.
    private var lastSentSite: String? = null
    private var lastSentUser = ""
    private var lastSentPassword = ""
    private var lastSentAt = 0L
    private var savePrompt: AlertDialog? = null

    fun onAuthRequest(view: WebView, handler: HttpAuthHandler, host: String) {
        if (activity.isFinishing || activity.isDestroyed) {
            handler.cancel()
            return
        }
        val site = siteFor(host, view)
        // Android says so when the login it just sent was turned down.
        val rejected = !handler.useHttpAuthUsernamePassword()
        if (rejected && pending?.site?.key == site.key) pending = null

        if (loginDialog?.isShowing == true) {
            if (loginDialogSite == site.key) waiting.add(handler) else handler.cancel()
            return
        }

        val now = SystemClock.uptimeMillis()
        if (!rejected) {
            // The page's other requests asking at the same moment: same login.
            if (lastSentSite == site.key && now - lastSentAt < 3_000L) {
                handler.proceed(lastSentUser, lastSentPassword)
                return
            }
            // "Auto sign-in" off: show the box (with the saved logins to pick).
            val saved = if (KioskPrefs.getAutoSignIn(activity))
                SavedLogins.loginsFor(activity, site.key).firstOrNull() else null
            if (saved != null) {
                send(listOf(handler), site, saved.username, saved.password, saved.id)
                return
            }
        }
        showLoginBox(handler, site, wrong = rejected)
    }

    /** A page finished loading: if it was the one just logged in to, it worked. */
    fun onPageFinished(url: String?) {
        val p = pending ?: return
        if (SystemClock.uptimeMillis() - p.at > 60_000L) {
            pending = null
            return
        }
        val key = url?.let { SavedLogins.siteKeyForUrl(it, isOwnAddress) } ?: return
        if (key != p.site.key) return
        pending = null
        if (p.savedId != null) {
            SavedLogins.markUsed(activity, p.savedId)
            return
        }
        // "Save sign-in info" off, or a site chosen never to save: don't offer.
        if (!KioskPrefs.getSaveSignInInfo(activity)) return
        if (SavedLogins.isNever(activity, p.site.key)) return
        val existing = SavedLogins.find(activity, p.site.key, p.username)
        when {
            existing == null -> askToSave(p, update = false)
            existing.password == p.password -> SavedLogins.markUsed(activity, existing.id)
            else -> askToSave(p, update = true)
        }
    }

    /** The page itself came back "401 Unauthorized": the login didn't work. */
    fun onPageUnauthorized() {
        pending = null
    }

    fun dismissAll() {
        loginDialog?.setOnDismissListener(null)
        loginDialog?.dismiss()
        loginDialog = null
        cancelWaiting()
        savePrompt?.dismiss()
        savePrompt = null
    }

    // ---- Login box ----------------------------------------------------------

    private fun showLoginBox(handler: HttpAuthHandler, site: Site, wrong: Boolean) {
        waiting.clear()
        waiting.add(handler)
        val ctx = activity
        val saved = SavedLogins.loginsFor(ctx, site.key)

        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        content.addView(text("${site.url} needs a username and password."))
        if (!site.secure && !SavedLogins.isThisPhoneSite(site.key)) {
            content.addView(text("This connection isn’t secure: the password is sent unencrypted.",
                colour = 0xFFE0A030.toInt(), small = true, top = 8))
        }
        if (wrong) {
            content.addView(text("Wrong username or password.", colour = 0xFFE05A5A.toInt(), top = 8))
        }

        val username = EditText(ctx).apply {
            hint = "Username"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            noAutofill()
            isSingleLine = true
            if (wrong && lastSentSite == site.key) setText(lastSentUser)
        }
        val password = EditText(ctx).apply {
            hint = "Password"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            noAutofill()
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_DONE
        }

        var dialog: AlertDialog? = null
        if (saved.isNotEmpty()) {
            content.addView(text("Saved logins", small = true, bold = true, top = 16))
            saved.forEach { login ->
                content.addView(text(login.username.ifEmpty { "(no username)" }, top = 0).apply {
                    setPadding(0, dp(10), 0, dp(10))
                    val outValue = TypedValue()
                    ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
                    setBackgroundResource(outValue.resourceId)
                    setOnClickListener {
                        val handlers = takeWaiting()
                        dialog?.dismiss()
                        send(handlers, site, login.username, login.password, login.id)
                    }
                })
            }
            content.addView(text("Or log in with another:", small = true, top = 12))
        }
        content.addView(username)
        content.addView(password)

        fun submit() {
            val handlers = takeWaiting()
            dialog?.dismiss()
            send(handlers, site, username.text.toString(), password.text.toString(), null)
        }

        val created = AlertDialog.Builder(ctx)
            .setTitle("Log in")
            .setView(ScrollView(ctx).apply { addView(content) })
            .setPositiveButton("Log in") { _, _ -> submit() }
            .setNegativeButton("Cancel", null)
            .create()
        dialog = created
        created.setCanceledOnTouchOutside(false)
        // Cancel, Back, or the box closing any other way: stop asking.
        created.setOnDismissListener {
            if (loginDialog === created) loginDialog = null
            cancelWaiting()
        }
        password.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submit()
                true
            } else false
        }
        loginDialog = created
        loginDialogSite = site.key
        created.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        created.show()
        if (saved.isEmpty() || wrong) {
            (if (username.text.isNotEmpty()) password else username).requestFocus()
        }
    }

    private fun send(handlers: List<HttpAuthHandler>, site: Site, user: String, pass: String,
                     savedId: String?) {
        if (handlers.isEmpty()) return
        lastSentSite = site.key
        lastSentUser = user
        lastSentPassword = pass
        lastSentAt = SystemClock.uptimeMillis()
        pending = Pending(site, user, pass, savedId, lastSentAt)
        handlers.forEach { it.proceed(user, pass) }
    }

    private fun takeWaiting(): List<HttpAuthHandler> {
        val handlers = waiting.toList()
        waiting.clear()
        return handlers
    }

    private fun cancelWaiting() {
        val handlers = takeWaiting()
        handlers.forEach { it.cancel() }
    }

    // ---- Save / update popup ------------------------------------------------

    private fun askToSave(p: Pending, update: Boolean) {
        if (activity.isFinishing || activity.isDestroyed) return
        savePrompt?.dismiss()
        val who = if (p.username.isEmpty()) "this login" else "“${p.username}”"
        val builder = AlertDialog.Builder(activity)
        if (update) {
            builder.setTitle("Update saved password?")
                .setMessage("Update the saved password for $who on ${p.site.url}?")
                .setPositiveButton("Update") { _, _ ->
                    SavedLogins.save(activity, p.site.key, p.site.url, p.username, p.password)
                }
                .setNegativeButton("Not now", null)
        } else {
            builder.setTitle("Save login?")
                .setMessage("Save the password for $who on ${p.site.url}?")
                .setPositiveButton("Save") { _, _ ->
                    SavedLogins.save(activity, p.site.key, p.site.url, p.username, p.password)
                }
                .setNegativeButton("Not now", null)
                .setNeutralButton("Never for this site") { _, _ ->
                    SavedLogins.addNever(activity, p.site.key, p.site.url)
                }
        }
        savePrompt = builder.create().also {
            it.setOnDismissListener { _ -> savePrompt = null }
            it.show()
        }
    }

    // ---- Helpers ------------------------------------------------------------

    // The server asking: Android gives only its host, so take the scheme and
    // port from the page being loaded (or shown, or set in settings) on it.
    private fun siteFor(host: String, view: WebView): Site {
        val h = host.trim('[', ']').lowercase()
        val candidates = listOfNotNull(mainFrameUrl(view), view.url, KioskPrefs.getUrl(activity))
        val url = candidates.firstOrNull { candidate ->
            try {
                Uri.parse(candidate).host?.trim('[', ']')?.lowercase() == h
            } catch (_: Exception) {
                false
            }
        } ?: "http://$host"
        val siteUrl = SavedLogins.siteUrlFor(url) ?: "http://$host"
        val key = SavedLogins.siteKeyForUrl(url, isOwnAddress) ?: SavedLogins.siteKey(h, 80, isOwnAddress)
        return Site(key, siteUrl, siteUrl.startsWith("https://"))
    }

    private fun text(value: String, colour: Int? = null, small: Boolean = false,
                     bold: Boolean = false, top: Int = 0): TextView =
        TextView(activity).apply {
            text = value
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (small) 13f else 15f)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            colour?.let { setTextColor(it) }
            if (top > 0) setPadding(0, dp(top), 0, 0)
        }

    // Keep the phone's password manager out: logins are saved by the app.
    private fun EditText.noAutofill() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
    }

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()
}
