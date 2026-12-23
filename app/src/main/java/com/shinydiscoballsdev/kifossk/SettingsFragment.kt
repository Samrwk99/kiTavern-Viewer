package com.shinydiscoballsdev.kifossk

import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.SwitchCompat
import androidx.fragment.app.Fragment

class SettingsFragment : Fragment() {

    private lateinit var editTextUrl: EditText
    private lateinit var switchScreenOn: SwitchCompat
    private lateinit var switchKeepAlive: SwitchCompat
    private lateinit var switchKeepPageAfterSwipe: SwitchCompat
    private lateinit var switchSleepWhenIdle: SwitchCompat
    private lateinit var switchShowNotification: SwitchCompat
    private lateinit var switchMultipleTabs: SwitchCompat
    private lateinit var switchCompactTabs: SwitchCompat
    private lateinit var switchAutoFocusChatInput: SwitchCompat
    private lateinit var spinnerOrientation: Spinner
    private lateinit var spinnerTheme: Spinner
    private lateinit var btnSave: Button
    private lateinit var btnReload: Button
    private lateinit var btnCloseApp: Button
    private lateinit var textExternalBrowserStatus: TextView
    private lateinit var btnChooseExternalBrowser: Button
    private lateinit var btnResetExternalBrowser: Button
    private lateinit var textBatteryStatus: TextView
    private lateinit var btnBatteryExemption: Button
    private lateinit var btnBatterySettings: Button

    private var savedLogins: SavedLoginsSection? = null
    // Android's own "confirm your PIN" screen, for viewing saved passwords on
    // older Android (newer Android uses its fingerprint/PIN prompt instead).
    private var unlockResult: ((Boolean) -> Unit)? = null
    private val unlockLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = unlockResult
        unlockResult = null
        callback?.invoke(result.resultCode == android.app.Activity.RESULT_OK)
    }

    private var startX = 0f
    private var startY = 0f
    private var isDragging = false
    private val swipeThreshold by lazy { resources.displayMetrics.widthPixels * 0.25f }

    var onDismiss: (() -> Unit)? = null
    var onReload: (() -> Unit)? = null
    var onCloseApp: (() -> Unit)? = null
    var onSettingsChanged: (() -> Unit)? = null

    // ---- Tabs (MainActivity owns them; this only shows the list) ----
    data class TabInfo(val id: Int, val title: String, val active: Boolean)
    var tabsProvider: (() -> List<TabInfo>)? = null
    var onSwitchTab: ((Int) -> Unit)? = null
    var onNewTab: (() -> Unit)? = null
    var onCloseTab: ((Int) -> Unit)? = null
    var onMultipleTabsChanged: ((Boolean) -> Unit)? = null
    private var tabsSection: View? = null
    private var tabsList: LinearLayout? = null
    private var rowTabs: View? = null
    private var textTabsSummary: TextView? = null
    private var tabsPageList: LinearLayout? = null
    private var newTabButtons: List<Button> = emptyList()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        // The main settings page, with the Saved Credentials and Tabs pages
        // over it (hidden until opened).
        val root = FrameLayout(inflater.context)
        root.addView(inflater.inflate(R.layout.fragment_settings, root, false))
        root.addView(inflater.inflate(R.layout.fragment_saved_credentials, root, false))
        root.addView(inflater.inflate(R.layout.fragment_tabs, root, false))
        return root
    }

    private var credentialsPage: View? = null
    private var tabsPage: View? = null

    // The sub-page currently open over the main settings page, if any.
    private fun openPage(): View? =
        listOfNotNull(credentialsPage, tabsPage).firstOrNull { it.visibility == View.VISIBLE }

    private fun isSubPageOpen(): Boolean = openPage() != null

    // Leaving a sub-page: Saved Credentials hides shown passwords and locks again.
    private fun onLeavePage(page: View) {
        if (page === credentialsPage) savedLogins?.onLeave()
    }

    private fun openSubPage(page: View) {
        if (isSubPageOpen()) return
        if (page === credentialsPage) savedLogins?.refresh()
        page.animate().cancel()
        page.visibility = View.VISIBLE
        page.translationX = (view?.width ?: page.width).toFloat()
        page.animate().translationX(0f).setDuration(200)
            .setInterpolator(DecelerateInterpolator()).start()
    }

    /** Back from a sub-page to the main settings page. False if none was open. */
    fun closeSubPage(): Boolean {
        val page = openPage() ?: return false
        onLeavePage(page)
        page.animate().cancel()
        page.animate().translationX(page.width.toFloat()).setDuration(200)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                page.visibility = View.GONE
                page.translationX = 0f
            }
            .start()
        return true
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        editTextUrl = view.findViewById(R.id.editTextUrl)
        switchScreenOn = view.findViewById(R.id.switchScreenOn)
        switchKeepAlive = view.findViewById(R.id.switchKeepAlive)
        switchKeepPageAfterSwipe = view.findViewById(R.id.switchKeepPageAfterSwipe)
        switchSleepWhenIdle = view.findViewById(R.id.switchSleepWhenIdle)
        // Test build only.
        view.findViewById<View>(R.id.buttonWakeLockLog).setOnClickListener { showWakeLockLog(it.context) }
        switchShowNotification = view.findViewById(R.id.switchShowNotification)
        switchMultipleTabs = view.findViewById(R.id.switchMultipleTabs)
        switchCompactTabs = view.findViewById(R.id.switchCompactTabs)
        switchAutoFocusChatInput = view.findViewById(R.id.switchAutoFocusChatInput)
        spinnerOrientation = view.findViewById(R.id.spinnerOrientation)
        spinnerTheme = view.findViewById(R.id.spinnerTheme)
        btnSave = view.findViewById(R.id.buttonSave)
        btnReload = view.findViewById(R.id.buttonReload)
        btnCloseApp = view.findViewById(R.id.buttonCloseApp)
        textExternalBrowserStatus = view.findViewById(R.id.textExternalBrowserStatus)
        btnChooseExternalBrowser = view.findViewById(R.id.buttonChooseExternalBrowser)
        btnResetExternalBrowser = view.findViewById(R.id.buttonResetExternalBrowser)
        textBatteryStatus = view.findViewById(R.id.textBatteryStatus)
        btnBatteryExemption = view.findViewById(R.id.buttonBatteryExemption)
        btnBatterySettings = view.findViewById(R.id.buttonBatterySettings)

        val ctx = requireContext()
        editTextUrl.setText(KioskPrefs.getUrl(ctx))
        switchScreenOn.isChecked = KioskPrefs.getScreenOn(ctx)
        switchKeepAlive.isChecked = KioskPrefs.getKeepAlive(ctx)
        switchKeepPageAfterSwipe.isChecked = KioskPrefs.getKeepPageAfterSwipe(ctx)
        switchKeepPageAfterSwipe.isEnabled = switchKeepAlive.isChecked
        switchSleepWhenIdle.isChecked = KioskPrefs.getSleepWhenIdle(ctx)
        switchSleepWhenIdle.isEnabled = switchKeepAlive.isChecked
        switchShowNotification.isChecked = KioskPrefs.getShowNotification(ctx)
        switchAutoFocusChatInput.isChecked = KioskPrefs.getAutoFocusChatInput(ctx)

        switchKeepAlive.setOnCheckedChangeListener { _, enabled ->
            KioskPrefs.setKeepAlive(ctx, enabled)
            // These need Keep Alive; their own settings are kept as they are.
            switchKeepPageAfterSwipe.isEnabled = enabled
            switchSleepWhenIdle.isEnabled = enabled
            if (enabled) {
                KeepAliveService.start(ctx)
            } else {
                // This is the setting-controlled stop path. MainActivity.onDestroy never stops it.
                KeepAliveService.stop(ctx)
            }
        }

        switchKeepPageAfterSwipe.setOnCheckedChangeListener { _, enabled ->
            KioskPrefs.setKeepPageAfterSwipe(ctx, enabled)
        }
        switchSleepWhenIdle.setOnCheckedChangeListener { _, enabled ->
            KioskPrefs.setSleepWhenIdle(ctx, enabled)
            WakeLockKeeper.onSettingChanged()
            // Has the open pages report their requests from now on.
            onSettingsChanged?.invoke()
        }

        switchMultipleTabs.isChecked = KioskPrefs.getMultipleTabs(ctx)
        switchCompactTabs.isChecked = KioskPrefs.getCompactTabsList(ctx)
        switchCompactTabs.isEnabled = switchMultipleTabs.isChecked
        switchMultipleTabs.setOnCheckedChangeListener { _, enabled ->
            KioskPrefs.setMultipleTabs(ctx, enabled)
            switchCompactTabs.isEnabled = enabled
            // Off: the other tabs close, only the one on screen stays.
            onMultipleTabsChanged?.invoke(enabled)
            refreshTabs()
        }
        switchCompactTabs.setOnCheckedChangeListener { _, compact ->
            KioskPrefs.setCompactTabsList(ctx, compact)
            refreshTabs()
        }

        switchShowNotification.setOnCheckedChangeListener { _, showDetails ->
            KioskPrefs.setShowNotification(ctx, showDetails)
            // Restarting a running service is not required; start() sends it an update command.
            // The FGS notification itself remains required by Android.
            if (KioskPrefs.getKeepAlive(ctx)) KeepAliveService.start(ctx)
        }

        ArrayAdapter.createFromResource(
            ctx,
            R.array.orientation_options,
            android.R.layout.simple_spinner_item
        ).also { adapter ->
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            spinnerOrientation.adapter = adapter
            val map = mapOf("landscape" to 0, "portrait" to 1, "auto" to 2)
            spinnerOrientation.setSelection(map[KioskPrefs.getOrientation(ctx)] ?: 2)
        }

        ArrayAdapter.createFromResource(
            ctx,
            R.array.theme_options,
            android.R.layout.simple_spinner_item
        ).also { adapter ->
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            spinnerTheme.adapter = adapter
            val map = mapOf("dark" to 0, "light" to 1)
            spinnerTheme.setSelection(map[KioskPrefs.getTheme(ctx)] ?: 0)
        }

        spinnerTheme.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: android.widget.AdapterView<*>?,
                selectedView: View?,
                position: Int,
                id: Long
            ) {
                val selectedTheme = mapOf(0 to "dark", 1 to "light")[position] ?: "dark"
                if (selectedTheme != KioskPrefs.getTheme(ctx)) {
                    // Save every field before Activity recreation; WebView state is restored by MainActivity.
                    saveSettings(notifyActivity = false)
                    // Full native theme resources still require Activity recreation.
                    // MainActivity retains and rebinds the live WebView across it.
                    activity?.recreate()
                }
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }

        btnSave.setOnClickListener {
            saveSettings()
            Toast.makeText(ctx, "Settings saved!", Toast.LENGTH_SHORT).show()
        }

        btnReload.setOnClickListener {
            saveSettings()
            onReload?.invoke()
            dismiss()
        }

        btnCloseApp.setOnClickListener {
            saveSettings()
            onCloseApp?.invoke()
        }

        fun updateExternalBrowserPreference() {
            textExternalBrowserStatus.text =
                "Current: ${ExternalBrowserLauncher.selectedBrowserDescription(ctx)}"
            btnResetExternalBrowser.isEnabled = KioskPrefs.getExternalBrowserPackage(ctx) != null
        }
        btnChooseExternalBrowser.setOnClickListener {
            activity?.let { ExternalBrowserLauncher.chooseInSettings(it) { updateExternalBrowserPreference() } }
        }
        btnResetExternalBrowser.setOnClickListener {
            KioskPrefs.setExternalBrowserPackage(ctx, null)
            updateExternalBrowserPreference()
        }
        updateExternalBrowserPreference()

        credentialsPage = view.findViewById(R.id.savedCredentialsPage)
        view.findViewById<View>(R.id.rowSavedCredentials).setOnClickListener {
            credentialsPage?.let(::openSubPage)
        }
        view.findViewById<View>(R.id.buttonCredentialsBack).setOnClickListener { closeSubPage() }

        tabsPage = view.findViewById(R.id.tabsPage)
        tabsSection = view.findViewById(R.id.tabsSection)
        tabsList = view.findViewById(R.id.tabsList)
        rowTabs = view.findViewById(R.id.rowTabs)
        textTabsSummary = view.findViewById(R.id.textTabsSummary)
        tabsPageList = view.findViewById(R.id.tabsPageList)
        newTabButtons = listOf(view.findViewById(R.id.buttonNewTab), view.findViewById(R.id.buttonNewTabPage))
        newTabButtons.forEach { it.setOnClickListener { onNewTab?.invoke() } }
        rowTabs?.setOnClickListener { tabsPage?.let(::openSubPage) }
        view.findViewById<View>(R.id.buttonTabsBack).setOnClickListener { closeSubPage() }

        savedLogins = SavedLoginsSection(ctx, view) { intent, onResult ->
            unlockResult = onResult
            try {
                unlockLauncher.launch(intent)
            } catch (_: Exception) {
                unlockResult = null
                onResult(false)
            }
        }

        btnBatteryExemption.setOnClickListener { requestBatteryExemption(ctx) }
        btnBatterySettings.setOnClickListener { openAppBatterySettings(ctx) }

        val background = if (KioskPrefs.getTheme(ctx) == "light") 0xFFF5F5F5.toInt() else 0xFF1A1A2E.toInt()
        view.setBackgroundColor(background)
        credentialsPage?.setBackgroundColor(background)
        tabsPage?.setBackgroundColor(background)
        updateBatteryStatus(ctx)
        refreshTabs()
    }

    // Test build only: what kept the phone awake.
    private fun showWakeLockLog(ctx: Context) {
        val log = WakeLockLog.text()
        val dialog = androidx.appcompat.app.AlertDialog.Builder(ctx)
            .setTitle("Wake lock log")
            .setMessage(log)
            .setPositiveButton("Copy") { _, _ ->
                (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                    .setPrimaryClip(android.content.ClipData.newPlainText("Wake lock log", log))
            }
            .setNeutralButton("Clear") { _, _ -> WakeLockLog.clear() }
            .setNegativeButton("Close", null)
            .show()
        dialog.findViewById<TextView>(android.R.id.message)?.textSize = 12f
    }

    /**
     * Shows the open tabs: at the top of settings, or (Compact tabs list) as a
     * "Tabs" row opening the Tabs page. Hidden while multiple tabs are off.
     * Called again by MainActivity whenever the tabs or their names change.
     */
    fun refreshTabs() {
        val ctx = context ?: return
        val list = tabsList ?: return
        val enabled = KioskPrefs.getMultipleTabs(ctx)
        val compact = KioskPrefs.getCompactTabsList(ctx)
        tabsSection?.visibility = if (enabled && !compact) View.VISIBLE else View.GONE
        rowTabs?.visibility = if (enabled && compact) View.VISIBLE else View.GONE
        // The Tabs page no longer applies: leave it at once.
        tabsPage?.let { page ->
            if ((!enabled || !compact) && page.visibility == View.VISIBLE) {
                page.animate().cancel()
                page.visibility = View.GONE
                page.translationX = 0f
            }
        }
        val tabs = if (enabled) tabsProvider?.invoke().orEmpty() else emptyList()
        for (target in listOfNotNull(list, tabsPageList)) {
            target.removeAllViews()
            for (tab in tabs) target.addView(tabRow(ctx, tab, closable = tabs.size > 1))
        }
        newTabButtons.forEach { it.isEnabled = tabs.size < MainActivity.MAX_TABS }
        val current = tabs.firstOrNull { it.active }?.title
        textTabsSummary?.text = if (current != null) "${tabs.size} open · $current" else "${tabs.size} open"
    }

    // One tab in the list: a dot and highlight on the tab on screen, its name,
    // and ✕ to close it (not on the last tab). Tapping it switches to it.
    private fun tabRow(ctx: Context, tab: TabInfo, closable: Boolean): View {
        val dp = resources.displayMetrics.density
        val accent = 0xFF6D4AFF.toInt()
        val light = KioskPrefs.getTheme(ctx) == "light"
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = (48 * dp).toInt()
            setPadding((12 * dp).toInt(), 0, (4 * dp).toInt(), 0)
            isClickable = true
            isFocusable = true
            background = if (tab.active) GradientDrawable().apply {
                cornerRadius = 6 * dp
                setColor(if (light) 0x1F6D4AFF else 0x2E6D4AFF)
            } else {
                TypedValue().let { value ->
                    ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, value, true)
                    androidx.core.content.ContextCompat.getDrawable(ctx, value.resourceId)
                }
            }
            contentDescription = if (tab.active) "${tab.title} (current tab)" else tab.title
            setOnClickListener { onSwitchTab?.invoke(tab.id) }
        }
        row.addView(View(ctx).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (tab.active) accent else 0)
            }
        }, LinearLayout.LayoutParams((8 * dp).toInt(), (8 * dp).toInt()).apply {
            marginEnd = (12 * dp).toInt()
        })
        row.addView(TextView(ctx).apply {
            text = tab.title
            textSize = 16f
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            if (tab.active) setTypeface(typeface, android.graphics.Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (closable) {
            row.addView(TextView(ctx).apply {
                text = "✕"
                textSize = 18f
                gravity = Gravity.CENTER
                contentDescription = "Close ${tab.title}"
                TypedValue().let { value ->
                    ctx.theme.resolveAttribute(android.R.attr.textColorSecondary, value, true)
                    setTextColor(androidx.core.content.ContextCompat.getColorStateList(ctx, value.resourceId))
                }
                TypedValue().let { value ->
                    ctx.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, value, true)
                    background = androidx.core.content.ContextCompat.getDrawable(ctx, value.resourceId)
                }
                isClickable = true
                setOnClickListener { onCloseTab?.invoke(tab.id) }
            }, LinearLayout.LayoutParams((48 * dp).toInt(), (48 * dp).toInt()))
        }
        return row
    }

    fun onBackPressed(): Boolean {
        saveSettings()
        dismiss()
        return true
    }

    fun handleTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.rawX
                startY = event.rawY
                isDragging = false
                val page = openPage()
                if (page != null) page.animate().cancel()
                else view?.animate()?.cancel()
            }

            MotionEvent.ACTION_MOVE -> {
                val deltaX = event.rawX - startX
                val deltaY = event.rawY - startY
                if (!isDragging && kotlin.math.abs(deltaX) > kotlin.math.abs(deltaY) && kotlin.math.abs(deltaX) > 20) {
                    isDragging = true
                }
                if (isDragging) {
                    // A sub-page open: it follows the finger rightwards only
                    // (swiping it away goes back to settings).
                    val page = openPage()
                    if (page != null) page.translationX = deltaX.coerceAtLeast(0f)
                    else view?.translationX = deltaX
                    return true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val subPage = openPage()
                if (isDragging && subPage != null) {
                    val page = subPage
                    val deltaX = event.rawX - startX
                    if (deltaX > swipeThreshold) {
                        onLeavePage(page)
                        page.animate().translationX(page.width.toFloat()).setDuration(200)
                            .setInterpolator(DecelerateInterpolator())
                            .withEndAction {
                                page.visibility = View.GONE
                                page.translationX = 0f
                            }
                            .start()
                    } else {
                        page.animate().translationX(0f).setDuration(150)
                            .setInterpolator(DecelerateInterpolator()).start()
                    }
                    isDragging = false
                    return true
                }
                if (isDragging) {
                    val deltaX = event.rawX - startX
                    val fragmentView = view ?: return false
                    if (kotlin.math.abs(deltaX) > swipeThreshold) {
                        val endX = if (deltaX > 0) fragmentView.width.toFloat() else -fragmentView.width.toFloat()
                        fragmentView.animate()
                            .translationX(endX)
                            .setDuration(200)
                            .setInterpolator(DecelerateInterpolator())
                            .withEndAction {
                                saveSettings()
                                dismiss()
                            }
                            .start()
                    } else {
                        fragmentView.animate()
                            .translationX(0f)
                            .setDuration(150)
                            .setInterpolator(DecelerateInterpolator())
                            .start()
                    }
                    isDragging = false
                    return true
                }
            }
        }
        return false
    }

    private fun requestBatteryExemption(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            Toast.makeText(context, "Android battery optimisation exemption is not applicable on this Android version.", Toast.LENGTH_LONG).show()
            return
        }

        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        if (powerManager.isIgnoringBatteryOptimizations(context.packageName)) {
            Toast.makeText(context, "Android battery optimisation is already unrestricted for this app.", Toast.LENGTH_LONG).show()
            updateBatteryStatus(context)
            return
        }

        // This system prompt is deliberately user-triggered from Settings rather than shown at launch.
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:${context.packageName}")
                }
            )
        } catch (e: Exception) {
            // Some ROMs omit/disable the direct-request screen. Fall back to Android's list.
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                openAppBatterySettings(context)
            }
        }
    }

    private fun openAppBatterySettings(context: Context) {
        try {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:${context.packageName}")
                }
            )
        } catch (_: Exception) {
            Toast.makeText(context, "Open this app's system settings and allow unrestricted background use.", Toast.LENGTH_LONG).show()
        }
    }

    private fun updateBatteryStatus(context: Context) {
        if (!::textBatteryStatus.isInitialized) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            textBatteryStatus.text = "Android Doze battery optimisation does not apply on this Android version."
            return
        }

        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        textBatteryStatus.text = if (powerManager.isIgnoringBatteryOptimizations(context.packageName)) {
            "Android battery optimisation: unrestricted. Manufacturer-specific background limits may still apply."
        } else {
            "Android battery optimisation: enabled. You can request an exemption below. Some manufacturers add separate background/autostart controls."
        }
    }

    private fun dismiss() {
        onDismiss?.invoke()
    }

    private fun saveSettings(notifyActivity: Boolean = true) {
        val ctx = context ?: return
        val previousKeepAlive = KioskPrefs.getKeepAlive(ctx)
        val desiredKeepAlive = switchKeepAlive.isChecked
        val orientationMap = mapOf(0 to "landscape", 1 to "portrait", 2 to "auto")
        val themeMap = mapOf(0 to "dark", 1 to "light")
        KioskPrefs.saveSettings(
            ctx,
            editTextUrl.text.toString(),
            switchScreenOn.isChecked,
            desiredKeepAlive,
            switchShowNotification.isChecked,
            switchAutoFocusChatInput.isChecked,
            orientationMap[spinnerOrientation.selectedItemPosition] ?: "auto",
            themeMap[spinnerTheme.selectedItemPosition] ?: "dark"
        )
        // The switch still takes effect immediately. Saving the other fields
        // must not cause an unnecessary restart of the service.
        if (desiredKeepAlive != previousKeepAlive) {
            if (desiredKeepAlive) KeepAliveService.start(ctx) else KeepAliveService.stop(ctx)
        }

        if (notifyActivity) onSettingsChanged?.invoke()
        updateBatteryStatus(ctx)
    }

    override fun onResume() {
        super.onResume()
        context?.let(::updateBatteryStatus)
        savedLogins?.refresh() // a login may have been saved meanwhile
    }

    override fun onPause() {
        saveSettings()
        // Leaving settings or the app: hide any shown password, lock again.
        savedLogins?.onLeave()
        super.onPause()
    }

    override fun onDestroyView() {
        savedLogins?.onLeave(force = true)
        savedLogins = null
        credentialsPage = null
        tabsPage = null
        tabsSection = null
        tabsList = null
        rowTabs = null
        textTabsSummary = null
        tabsPageList = null
        newTabButtons = emptyList()
        super.onDestroyView()
    }
}
