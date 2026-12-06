package com.shinydiscoballsdev.kifossk

import android.content.Context
import android.graphics.Rect
import android.os.SystemClock
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.webkit.WebView
import org.json.JSONArray

/**
 * Adds Find on page to Chromium's *existing* text-selection ActionMode.
 *
 * Delegates every native callback, including the floating toolbar's content
 * rectangle, so Copy/Paste/Select All and the native selection handles remain
 * entirely under WebView's control. Does not replace Chromium's toolbar.
 */
internal class FindOnPageWebView(context: Context) : WebView(context) {

    var onFindOnPageRequested: ((String) -> Unit)? = null

    private companion object {
        // App-owned ID: independent of Chromium's internal action IDs.
        const val FIND_ACTION_ID = 0x6b695f66
        const val GET_SELECTION_JS =
            "(function(){var s=window.getSelection();return s?s.toString():'';})()"
    }

    // Chromium's floating Copy/Paste toolbar, while it exists.
    private var selectionMode: ActionMode? = null
    private var menuHeld = false
    private var lastHideAt = 0L

    /**
     * Keeps the selection toolbar out of the way while the app drives a drag
     * Chromium can't see as one (hold-and-drag: the app moves the selection
     * for it), then brings it back when the finger lifts. Chromium already
     * does this itself for drags of its own markers.
     */
    fun holdSelectionMenu(hold: Boolean) {
        val mode = selectionMode
        if (hold) {
            menuHeld = true
            val now = SystemClock.uptimeMillis()
            // hide() lasts a few seconds at most: renew it while the drag goes on.
            if (mode != null && now - lastHideAt > 400) {
                lastHideAt = now
                hideFloating(mode, 2_500L)
            }
        } else if (menuHeld) {
            menuHeld = false
            lastHideAt = 0L
            if (mode != null) hideFloating(mode, 0L) // 0 = show again now
        }
    }

    private fun hideFloating(mode: ActionMode, duration: Long) {
        if (mode.type != ActionMode.TYPE_FLOATING) return
        try { mode.hide(duration) } catch (_: RuntimeException) { }
    }

    private fun wrap(callback: ActionMode.Callback): ActionMode.Callback =
        if (callback is FindActionModeCallback) callback else FindActionModeCallback(callback)

    override fun startActionMode(callback: ActionMode.Callback): ActionMode? =
        super.startActionMode(wrap(callback))

    override fun startActionMode(callback: ActionMode.Callback, type: Int): ActionMode? =
        super.startActionMode(wrap(callback), type)

    private inner class FindActionModeCallback(
        private val original: ActionMode.Callback
    ) : ActionMode.Callback2() {

        private fun addFindItem(menu: Menu): Boolean {
            if (menu.findItem(FIND_ACTION_ID) != null) return false
            menu.add(Menu.NONE, FIND_ACTION_ID, Menu.NONE, "Find on page")
                .setShowAsActionFlags(MenuItem.SHOW_AS_ACTION_IF_ROOM)
            return true
        }

        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            if (!original.onCreateActionMode(mode, menu)) return false
            addFindItem(menu)
            selectionMode = mode
            // Started in the middle of a hold-and-drag: keep it hidden too.
            if (menuHeld) {
                lastHideAt = SystemClock.uptimeMillis()
                post { if (menuHeld && selectionMode === mode) hideFloating(mode, 2_500L) }
            }
            return true
        }

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
            val changed = original.onPrepareActionMode(mode, menu)
            keepHidden(mode)
            // Some Chromium versions rebuild the menu during invalidation.
            return addFindItem(menu) || changed
        }

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            if (item.itemId != FIND_ACTION_ID) {
                return original.onActionItemClicked(mode, item)
            }

            // Capture before finishing ActionMode: closing Chromium's selection
            // toolbar can clear window.getSelection().
            evaluateJavascript(GET_SELECTION_JS) { encoded ->
                val selectedText = try {
                    JSONArray("[${encoded ?: "null"}]").optString(0, "")
                } catch (_: Exception) {
                    ""
                }
                mode.finish()
                onFindOnPageRequested?.invoke(selectedText)
            }
            return true
        }

        override fun onDestroyActionMode(mode: ActionMode) {
            if (selectionMode === mode) selectionMode = null
            original.onDestroyActionMode(mode)
        }

        override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
            if (original is ActionMode.Callback2) {
                original.onGetContentRect(mode, view, outRect)
            } else {
                super.onGetContentRect(mode, view, outRect)
            }
            // Asked where to put the toolbar, i.e. it's about to be shown or
            // moved: during a hold-and-drag, hide it before it's drawn. (Hiding
            // only after onCreateActionMode, a frame later, let a toolbar that
            // Chromium kept re-creating flash on screen at the start of a drag.)
            keepHidden(mode)
        }

        private fun keepHidden(mode: ActionMode) {
            if (!menuHeld) return
            lastHideAt = SystemClock.uptimeMillis()
            hideFloating(mode, 2_500L)
        }
    }
}
