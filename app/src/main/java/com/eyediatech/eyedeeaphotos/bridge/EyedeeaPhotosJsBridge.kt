package com.eyediatech.eyedeeaphotos.bridge

import android.webkit.JavascriptInterface
import com.eyediatech.eyedeeaphotos.sync.OfflineSyncCoordinator

class EyedeeaPhotosJsBridge(
    private val syncCoordinator: OfflineSyncCoordinator,
    private val onOpenNativeUpload: ((String?) -> Boolean)? = null,
    private val onClearSession: (() -> Unit)? = null,
    private val onAiChatStateChanged: ((Boolean) -> Unit)? = null,
    private val onContentCanScrollUp: ((Boolean) -> Unit)? = null
) {
    @JavascriptInterface
    fun requestOfflineSync(jsonPayload: String?): Boolean {
        return syncCoordinator.onSyncRequested(jsonPayload)
    }

    /**
     * Opens the native Android photo picker / upload queue.
     * Optional JSON: {"albumPath":"curated/..."} for curated destination; omit/null for raw.
     */
    @JavascriptInterface
    fun openNativeUpload(jsonPayload: String?): Boolean {
        val handler = onOpenNativeUpload ?: return false
        return try {
            handler(jsonPayload)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Clears the native session on web logout.
     */
    @JavascriptInterface
    fun clearSession() {
        onClearSession?.invoke()
    }

    /**
     * Notifies the app whether the AI chat is currently visible on the screen.
     */
    @JavascriptInterface
    fun setAiChatState(isOpen: Boolean) {
        onAiChatStateChanged?.invoke(isOpen)
    }

    /**
     * Reports whether the page or an inner scroller can still scroll up.
     * SwipeRefreshLayout uses this because WebView.scrollY stays 0 when the
     * library scrolls inside overflow panes.
     */
    @JavascriptInterface
    fun setContentCanScrollUp(canScrollUp: Boolean) {
        onContentCanScrollUp?.invoke(canScrollUp)
    }
}
