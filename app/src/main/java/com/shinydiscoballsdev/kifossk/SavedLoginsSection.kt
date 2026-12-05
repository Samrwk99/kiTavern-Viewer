package com.shinydiscoballsdev.kifossk

import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.os.PersistableBundle
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog

/**
 * The "Saved Logins" part of settings, like a browser's password list:
 * saved logins (tap to view, after unlocking with the phone's PIN, pattern
 * or fingerprint), add, edit (also after unlocking) and delete; the sites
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

    // Unlocked recently: viewing, then editing, doesn't ask twice (browsers
    // allow about a minute). Forgotten as soon as settings or the app is left.
    private var unlockedUntil = 0L
    private var unlockInProgress = false

    init {
        root.findViewById<Button>(R.id.buttonAddLogin).setOnClickListener { showEditor(null) }
        root.findViewById<Button>(R.id.buttonClearLogins).setOnClickListener { confirmClearAll() }
        refresh()
    }

    /** Settings or the app was left: hide any shown password and lock again. */
    fun onLeave(force: Boolean = false) {
        // The unlock screen itself covers settings: that isn't leaving.
        if (unlockInProgress && !force) return
        unlockInProgress = false
        unlockedUntil = 0L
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
                onTap = { unlock { showDetails(login.id) } },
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

    // ---- Viewing ------------------------------------------------------------

    private fun showDetails(id: String) {
        val login = SavedLogins.logins(context).firstOrNull { it.id == id } ?: return refresh()
        val content = column()
        content.addView(label("Site"))
        content.addView(value(login.siteUrl))
        content.addView(label("Username"))
        content.addView(value(login.username.ifEmpty { "(no username)" }))
        content.addView(label("Password"))
        content.addView(value(login.password.ifEmpty { "(no password)" }).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        })

        val dialog = AlertDialog.Builder(context)
            .setTitle("Saved login")
            .setView(ScrollView(context).apply { addView(content) })
            .setPositiveButton("Edit", null)
            .setNeutralButton("Copy password", null)
            .setNegativeButton("Close", null)
            .create()
        track(dialog)
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                copyPassword(login.password)
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                dialog.dismiss()
                unlock { showEditor(login.id) }
            }
        }
        dialog.show()
    }

    private fun copyPassword(password: String) {
        val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
        val clip = ClipData.newPlainText("Password", password)
        // Android 13+: mark it as a password so the clipboard preview hides it.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        clipboard.setPrimaryClip(clip)
        // Android 13+ shows its own "Copied" message.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(context, "Password copied", Toast.LENGTH_SHORT).show()
        }
    }

    // ---- Adding and editing -------------------------------------------------

    /** id null: add a new login (no unlock needed); otherwise edit that one. */
    private fun showEditor(id: String?) {
        val existing = id?.let { wanted -> SavedLogins.logins(context).firstOrNull { it.id == wanted } }
        if (id != null && existing == null) return refresh()

        val content = column()
        val siteField = field("Site, e.g. http://localhost:8000", InputType.TYPE_TEXT_VARIATION_URI)
        val userField = field("Username", 0)
        val passField = field("Password", InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
        if (existing != null) {
            siteField.setText(existing.siteUrl)
            userField.setText(existing.username)
            passField.setText(existing.password)
        } else {
            // A new login: hide what's typed, as a browser does.
            passField.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        content.addView(label("Site"))
        content.addView(siteField)
        content.addView(label("Username"))
        content.addView(userField)
        content.addView(label("Password"))
        content.addView(passField)

        val dialog = AlertDialog.Builder(context)
            .setTitle(if (existing == null) "Add login" else "Edit login")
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
            .setTitle("Clear all saved logins?")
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
        if (SystemClock.uptimeMillis() < unlockedUntil) {
            onUnlocked()
            return
        }
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        if (keyguard == null || !keyguard.isDeviceSecure) {
            askForScreenLock()
            return
        }
        val done: (Boolean) -> Unit = { ok ->
            unlockInProgress = false
            if (ok) {
                unlockedUntil = SystemClock.uptimeMillis() + 60_000L
                onUnlocked()
            }
        }
        unlockInProgress = true
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val builder = BiometricPrompt.Builder(context)
                    .setTitle("Unlock to continue")
                    .setDescription("Confirm it’s you to see or change saved passwords.")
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
                    "Unlock to continue", "Confirm it’s you to see or change saved passwords."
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
            .setMessage("To see or change saved passwords, first set a PIN, pattern, " +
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

    private fun value(text: String) = TextView(context).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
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
