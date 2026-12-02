package com.nick.applepodcasts.webview

import android.content.Context
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.webkit.WebView

/**
 * Prevents Chromium from suspending the media pipeline when the Activity goes
 * into the background or the screen turns off, until playback is explicitly stopped.
 */
class BackgroundWebView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.webViewStyle
) : WebView(context, attrs, defStyleAttr) {

    var allowBackgroundSuspend: Boolean = false

    @Volatile
    var lastTouchElapsedMs: Long = 0L
        private set

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (ev?.actionMasked == MotionEvent.ACTION_DOWN ||
            ev?.actionMasked == MotionEvent.ACTION_UP
        ) {
            lastTouchElapsedMs = SystemClock.elapsedRealtime()
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        if (!allowBackgroundSuspend && visibility != View.VISIBLE) {
            super.onWindowVisibilityChanged(View.VISIBLE)
        } else {
            super.onWindowVisibilityChanged(visibility)
        }
    }
}
