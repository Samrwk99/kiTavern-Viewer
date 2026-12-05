package com.shinydiscoballsdev.kifossk

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.ActionMode
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat

/**
 * The Saved Credentials page of settings, like a browser's password list:
 * the "Save sign-in info" and "Auto sign-in" switches;
 * saved logins (tap to open and change; the password shows only after
 * unlocking with the phone's PIN, pattern or fingerprint), add and delete; the sites
 * chosen never to save ("excluded sites"); and clearing everything.
 *
 * launchUnlock: starts Android's own "confirm your PIN" screen (older
 * Android) and reports whether it was confirmed.
 */
class SavedLoginsSection(
    private val context: Context,
    root: View,
    private val launchUnlock: (Intent, (Boolean) -> Unit) -> Unit
) {
    private val loginList: LinearLayout = root.findViewById(R.id.savedLoginsList)
    private val excludedList: LinearLayout = root.findViewById(R.id.excludedSitesList)
    private val openDialogs = mutableListOf<AlertDialog>()

    private var unlockInProgress = false

    init {
        root.findViewById<Button>(R.id.buttonAddLogin).setOnClickListener { showEditor(null) }
        root.findViewById<Button>(R.id.buttonClearLogins).setOnClickListener { confirmClearAll() }
        root.findViewById<SwitchCompat>(R.id.switchSaveSignInInfo).apply {
            isChecked = KioskPrefs.getSaveSignInInfo(context)
            setOnCheckedChangeListener { _, on -> KioskPrefs.setSaveSignInInfo(context, on) }
        }
        root.findViewById<SwitchCompat>(R.id.switchAutoSignIn).apply {
            isChecked = KioskPrefs.getAutoSignIn(context)
            setOnCheckedChangeListener { _, on -> KioskPrefs.setAutoSignIn(context, on) }
        }
        refresh()
    }

    /** Settings or the app was left: hide any shown password and lock again. */
    fun onLeave(force: Boolean = false) {
        // The unlock screen itself covers settings: that isn't leaving.
        if (unlockInProgress && !force) return
        unlockInProgress = false
        openDialogs.toList().forEach { it.dismiss() }
        openDialogs.clear()
    }

    fun refresh() {
        loginList.removeAllViews()
        val logins = SavedLogins.logins(context)
        if (logins.isEmpty()) loginList.addView(noneText())
        logins.forEach { login ->
            loginList.addView(row(
                title = login.username.ifEmpty { "(no username)" },
                subtitle = login.siteUrl,
                onTap = { showEditor(login.id) },
                onDelete = { confirmDelete(login) }
            ))
        }

        excludedList.removeAllViews()
        val excluded = SavedLogins.neverSites(context)
        if (excluded.isEmpty()) excludedList.addView(noneText())
        excluded.forEach { site ->
            excludedList.addView(row(
                title = site.siteUrl,
                subtitle = null,
                onTap = null,
                onDelete = {
                    SavedLogins.removeNever(context, site.siteKey)
                    refresh()
                }
            ))
        }
    }

    // ---- Adding and editing -------------------------------------------------

    /**
     * The login editor, like Samsung Internet's: id null adds a new login,
     * otherwise opens that saved login ("Saved login"). Opening and saving
     * need no unlock. The password is hidden behind dots, and while hidden it
     * can be typed over, deleted or pasted into, but not copied, cut, shared
     * or selected. The eye button shows it: for a saved login, only after
     * unlocking once with the phone's PIN, pattern or fingerprint; after that
     * it toggles freely until this window is closed.
     */
    private fun showEditor(id: String?) {
        val existing = id?.let { wanted -> SavedLogins.logins(context).firstOrNull { it.id == wanted } }
        if (id != null && existing == null) return refresh()

        val content = column()
        val siteField = field("Site, e.g. http://localhost:8000", InputType.TYPE_TEXT_VARIATION_URI)
        val userField = field("Username", 0)
        val passField = field("Password", 0)
        if (existing != null) {
            siteField.setText(existing.siteUrl)
            userField.setText(existing.username)
            passField.setText(existing.password)
        }

        // Password hidden (dots) until the eye is pressed.
        var shown = false
        // Unlocked once in this window: the eye then toggles without asking.
        // A new login holds nothing saved yet, so it never needs unlocking.
        var unlockedHere = existing == null
        val eye = ImageButton(context).apply {
            setBackgroundResource(selectableBackground())
            contentDescription = "Show password"
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        fun applyShown() {
            val selStart = passField.selectionStart
            val selEnd = passField.selectionEnd
            passField.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
                if (shown) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                else InputType.TYPE_TEXT_VARIATION_PASSWORD
            passField.typeface = Typeface.DEFAULT // inputType changes reset it to monospace
            if (selStart >= 0 && selEnd >= 0) {
                val length = passField.text?.length ?: 0
                passField.setSelection(selStart.coerceAtMost(length), selEnd.coerceAtMost(length))
            }
            eye.setImageResource(if (shown) R.drawable.ic_eye_off else R.drawable.ic_eye)
            eye.contentDescription = if (shown) "Hide password" else "Show password"
        }
        // While hidden, the text menu offers only Paste: no copy, cut, share,
        // select all or anything else that could reveal the password.
        val pasteOnly = object : ActionMode.Callback {
            private fun trim(menu: Menu) {
                if (shown) return
                for (i in menu.size() - 1 downTo 0) {
                    val itemId = menu.getItem(i).itemId
                    if (itemId != android.R.id.paste && itemId != android.R.id.pasteAsPlainText) {
                        menu.removeItem(itemId)
                    }
                }
            }
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean { trim(menu); return true }
            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean { trim(menu); return true }
            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean = false
            override fun onDestroyActionMode(mode: ActionMode) = Unit
        }
        passField.customSelectionActionModeCallback = pasteOnly
        passField.customInsertionActionModeCallback = pasteOnly
        eye.setOnClickListener {
            if (shown || unlockedHere) {
                shown = !shown
                applyShown()
            } else {
                unlock {
                    unlockedHere = true
                    shown = true
                    applyShown()
                }
            }
        }
        applyShown()

        val passRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(passField, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(eye, LinearLayout.LayoutParams(dp(48), dp(48)))
        }

        content.addView(label("Site"))
        content.addView(siteField)
        content.addView(label("Username"))
        content.addView(userField)
        content.addView(label("Password"))
        content.addView(passRow)

        val dialog = AlertDialog.Builder(context)
            .setTitle(if (existing == null) "Add login" else "Saved login")
            .setView(ScrollView(context).apply { addView(content) })
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
            .create()
        track(dialog)
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val typedSite = siteField.text.toString().trim()
                val siteUrl = SavedLogins.siteUrlFor(typedSite)
                val siteKey = SavedLogins.siteKeyForUrl(typedSite)
                if (siteUrl == null || siteKey == null) {
                    siteField.error = "Enter an address starting with http:// or https://"
                    return@setOnClickListener
                }
                val username = userField.text.toString()
                val password = passField.text.toString()
                if (username.isEmpty() && password.isEmpty()) {
                    userField.error = "Enter a username or password"
                    return@setOnClickListener
                }
                val saveIt = {
                    if (existing == null) {
                        SavedLogins.save(context, siteKey, siteUrl, username, password)
                    } else {
                        SavedLogins.update(context, existing.id, siteKey, siteUrl, username, password,
                            replaceDuplicate = true)
                    }
                    dialog.dismiss()
                    refresh()
                }
                if (SavedLogins.hasDuplicate(context, existing?.id, siteKey, username)) {
                    val who = if (username.isEmpty()) "this login" else "“$username”"
                    track(AlertDialog.Builder(context)
                        .setTitle("Replace the saved password?")
                        .setMessage("A login for $who on $siteUrl is already saved. Replace it?")
                        .setPositiveButton("Replace") { _, _ -> saveIt() }
                        .setNegativeButton("Cancel", null)
                        .create()).show()
                } else {
                    saveIt()
                }
            }
        }
        dialog.show()
    }

    // ---- Deleting -----------------------------------------------------------

    private fun confirmDelete(login: SavedLogins.Login) {
        val who = if (login.username.isEmpty()) "this login" else "“${login.username}”"
        track(AlertDialog.Builder(context)
            .setTitle("Delete saved login?")
            .setMessage("Delete $who on ${login.siteUrl}?")
            .setPositiveButton("Delete") { _, _ ->
                SavedLogins.delete(context, login.id)
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .create()).show()
    }

    private fun confirmClearAll() {
        track(AlertDialog.Builder(context)
            .setTitle("Clear all saved credentials?")
            .setMessage("Removes all saved login credentials and clears excluded sites. " +
                "This can’t be undone.\n\nYou stay logged in until the app is closed.")
            .setPositiveButton("Clear") { _, _ ->
                SavedLogins.clearAll(context)
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .create()).show()
    }

    // ---- Unlocking (as browsers do before showing a password) ----------------

    private fun unlock(onUnlocked: () -> Unit) {
        if (unlockInProgress) return
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        if (keyguard == null || !keyguard.isDeviceSecure) {
            askForScreenLock()
            return
        }
        val done: (Boolean) -> Unit = { ok ->
            unlockInProgress = false
            if (ok) onUnlocked()
        }
        unlockInProgress = true
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val builder = BiometricPrompt.Builder(context)
                    .setTitle("Unlock to continue")
                    .setDescription("Confirm it’s you to see the saved password.")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    builder.setAllowedAuthenticators(
                        BiometricManager.Authenticators.BIOMETRIC_WEAK or
                            BiometricManager.Authenticators.DEVICE_CREDENTIAL
                    )
                } else {
                    @Suppress("DEPRECATION")
                    builder.setDeviceCredentialAllowed(true)
                }
                builder.build().authenticate(CancellationSignal(), context.mainExecutor,
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                            done(true)
                        }

                        override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                            done(false)
                        }
                    })
            } else {
                @Suppress("DEPRECATION")
                val intent = keyguard.createConfirmDeviceCredentialIntent(
                    "Unlock to continue", "Confirm it’s you to see the saved password."
                )
                if (intent == null) {
                    unlockInProgress = false
                    askForScreenLock()
                } else {
                    launchUnlock(intent, done)
                }
            }
        } catch (e: Exception) {
            unlockInProgress = false
            Toast.makeText(context, "Couldn’t ask to unlock: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    // No PIN, pattern or fingerprint: like Chrome, ask to set one up first.
    private fun askForScreenLock() {
        track(AlertDialog.Builder(context)
            .setTitle("Set a screen lock")
            .setMessage("To see saved passwords, first set a PIN, pattern, " +
                "password or fingerprint for this phone.")
            .setPositiveButton("Set up") { _, _ ->
                try {
                    context.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: Exception) {
                    try {
                        context.startActivity(Intent(Settings.ACTION_SETTINGS)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (_: Exception) { }
                }
            }
            .setNegativeButton("Cancel", null)
            .create()).show()
    }

    // ---- Views --------------------------------------------------------------

    private fun track(dialog: AlertDialog): AlertDialog {
        openDialogs.add(dialog)
        dialog.setOnDismissListener { openDialogs.remove(dialog) }
        return dialog
    }

    private fun row(title: String, subtitle: String?, onTap: (() -> Unit)?, onDelete: () -> Unit): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
        }
        val texts = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), dp(8), dp(6))
        }
        texts.addView(TextView(context).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        })
        if (subtitle != null) {
            texts.addView(TextView(context).apply {
                text = subtitle
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(secondaryTextColour())
            })
        }
        if (onTap != null) {
            texts.isClickable = true
            texts.setBackgroundResource(selectableBackground())
            texts.setOnClickListener { onTap() }
        }
        row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(Button(context, null, android.R.attr.borderlessButtonStyle).apply {
            text = "Delete"
            setOnClickListener { onDelete() }
        })
        return row
    }

    private fun noneText() = TextView(context).apply {
        text = "None"
        setTextColor(secondaryTextColour())
        setPadding(0, dp(4), 0, dp(4))
    }

    private fun column() = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(24), dp(8), dp(24), 0)
    }

    private fun label(text: String) = TextView(context).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setTextColor(secondaryTextColour())
        setPadding(0, dp(10), 0, 0)
    }

    private fun field(hint: String, variation: Int) = EditText(context).apply {
        this.hint = hint
        inputType = InputType.TYPE_CLASS_TEXT or variation or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        isSingleLine = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
    }

    private fun secondaryTextColour(): Int {
        val out = TypedValue()
        context.theme.resolveAttribute(android.R.attr.textColorSecondary, out, true)
        return if (out.resourceId != 0) context.getColor(out.resourceId) else out.data
    }

    private fun selectableBackground(): Int {
        val out = TypedValue()
        context.theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)
        return out.resourceId
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()
}
