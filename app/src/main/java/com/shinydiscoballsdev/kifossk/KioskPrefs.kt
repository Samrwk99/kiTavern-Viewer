package com.shinydiscoballsdev.kifossk

import android.content.Context
import android.content.SharedPreferences

/** Centralised, application-context-backed preferences. */
object KioskPrefs {
    private const val PREFS_NAME = "sillytavern_prefs"
    private const val DEFAULT_URL = "http://localhost:8000"

    @Volatile
    private var prefsInstance: SharedPreferences? = null

    fun getInstance(context: Context): SharedPreferences {
        return prefsInstance ?: synchronized(this) {
            prefsInstance ?: context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .also { prefsInstance = it }
        }
    }

    fun getUrl(context: Context): String {
        val saved = getInstance(context).getString("web_url", null)
        return UrlValidator.sanitizeOrDefault(saved, DEFAULT_URL)
    }

    fun setUrl(context: Context, url: String) {
        getInstance(context).edit().putString("web_url", url.trim()).apply()
    }

    fun isFirstRun(context: Context): Boolean =
        getInstance(context).getBoolean("first_run", true)

    fun setFirstRun(context: Context, value: Boolean) {
        getInstance(context).edit().putBoolean("first_run", value).apply()
    }

    fun getOrientation(context: Context): String =
        getInstance(context).getString("orientation", "auto")
            ?.takeIf { it in setOf("landscape", "portrait", "auto") } ?: "auto"

    fun setOrientation(context: Context, orientation: String) {
        val safe = orientation.takeIf { it in setOf("landscape", "portrait", "auto") } ?: "auto"
        getInstance(context).edit().putString("orientation", safe).apply()
    }

    fun getScreenOn(context: Context): Boolean =
        getInstance(context).getBoolean("screen_on", false)

    fun setScreenOn(context: Context, value: Boolean) {
        getInstance(context).edit().putBoolean("screen_on", value).apply()
    }

    fun getTheme(context: Context): String =
        getInstance(context).getString("app_theme", "dark")
            ?.takeIf { it == "dark" || it == "light" } ?: "dark"

    fun setTheme(context: Context, theme: String) {
        val safe = theme.takeIf { it == "dark" || it == "light" } ?: "dark"
        getInstance(context).edit().putString("app_theme", safe).apply()
    }

    /** null = ask for a browser for each external link. */
    fun getExternalBrowserPackage(context: Context): String? =
        getInstance(context).getString("external_browser_package", null)
            ?.takeIf { it.isNotBlank() }

    fun setExternalBrowserPackage(context: Context, packageName: String?) {
        val editor = getInstance(context).edit()
        if (packageName.isNullOrBlank()) editor.remove("external_browser_package")
        else editor.putString("external_browser_package", packageName)
        editor.apply()
    }

    /** Focus the chat box automatically (default on). */
    fun getAutoFocusChatInput(context: Context): Boolean =
        getInstance(context).getBoolean("auto_focus_chat_input", true)

    /** Store a settings snapshot with one apply() instead of several disk writes. */
    fun saveSettings(
        context: Context,
        url: String,
        screenOn: Boolean,
        keepAlive: Boolean,
        showNotification: Boolean,
        autoFocusChatInput: Boolean,
        orientation: String,
        theme: String
    ) {
        val prefs = getInstance(context)
        val safeOrientation = orientation.takeIf { it in setOf("landscape", "portrait", "auto") } ?: "auto"
        val safeTheme = theme.takeIf { it == "dark" || it == "light" } ?: "dark"
        val editor = prefs.edit()
        var changed = false

        fun putString(key: String, value: String) {
            if (prefs.getString(key, null) != value) {
                editor.putString(key, value)
                changed = true
            }
        }
        fun putBoolean(key: String, value: Boolean, default: Boolean) {
            if (prefs.getBoolean(key, default) != value) {
                editor.putBoolean(key, value)
                changed = true
            }
        }
        putString("web_url", url.trim())
        putBoolean("screen_on", screenOn, false)
        putBoolean("keep_alive", keepAlive, true)
        putBoolean("show_notification", showNotification, true)
        putBoolean("auto_focus_chat_input", autoFocusChatInput, true)
        putString("orientation", safeOrientation)
        putString("app_theme", safeTheme)
        if (changed) editor.apply()
    }

    /** Keep Alive: keep the foreground service running (default on). */
    fun getKeepAlive(context: Context): Boolean =
        getInstance(context).getBoolean("keep_alive", true)

    fun setKeepAlive(context: Context, value: Boolean) {
        getInstance(context).edit().putBoolean("keep_alive", value).apply()
    }

    /**
     * Keep page after swiping away: swiping the app away parks the live page
     * instead of destroying it (default on). Only applies while Keep Alive is on.
     */
    fun getKeepPageAfterSwipe(context: Context): Boolean =
        getInstance(context).getBoolean("keep_page_after_swipe", true)

    fun setKeepPageAfterSwipe(context: Context, value: Boolean) {
        getInstance(context).edit().putBoolean("keep_page_after_swipe", value).apply()
    }

    /**
     * Let phone sleep when idle: hold the wake lock only while a page is
     * waiting for something, not all the time Keep Alive is on (default off).
     */
    fun getSleepWhenIdle(context: Context): Boolean =
        getInstance(context).getBoolean("sleep_when_idle", false)

    fun setSleepWhenIdle(context: Context, value: Boolean) {
        getInstance(context).edit().putBoolean("sleep_when_idle", value).apply()
    }

    /** Enable multiple tabs (default off: one page, no tabs list). */
    fun getMultipleTabs(context: Context): Boolean =
        getInstance(context).getBoolean("multiple_tabs", false)

    fun setMultipleTabs(context: Context, value: Boolean) {
        getInstance(context).edit().putBoolean("multiple_tabs", value).apply()
    }

    /**
     * Compact tabs list: a "Tabs" row in settings opening a page with the list,
     * instead of the list at the top of settings (default off).
     */
    fun getCompactTabsList(context: Context): Boolean =
        getInstance(context).getBoolean("compact_tabs_list", false)

    fun setCompactTabsList(context: Context, value: Boolean) {
        getInstance(context).edit().putBoolean("compact_tabs_list", value).apply()
    }

    /** Whether the ongoing notification has descriptive text; it can't remove the notification itself. */
    fun getShowNotification(context: Context): Boolean =
        getInstance(context).getBoolean("show_notification", true)

    fun setShowNotification(context: Context, value: Boolean) {
        getInstance(context).edit().putBoolean("show_notification", value).apply()
    }

    /** Saved Credentials: offer to save a login after logging in (default on). */
    fun getSaveSignInInfo(context: Context): Boolean =
        getInstance(context).getBoolean("save_sign_in_info", true)

    fun setSaveSignInInfo(context: Context, value: Boolean) {
        getInstance(context).edit().putBoolean("save_sign_in_info", value).apply()
    }

    /** Saved Credentials: log in with a saved login automatically (default on). */
    fun getAutoSignIn(context: Context): Boolean =
        getInstance(context).getBoolean("auto_sign_in", true)

    fun setAutoSignIn(context: Context, value: Boolean) {
        getInstance(context).edit().putBoolean("auto_sign_in", value).apply()
    }
}
