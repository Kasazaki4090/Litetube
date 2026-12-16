package com.hhst.youtubelite.core

import android.webkit.WebView
import java.util.concurrent.atomic.AtomicLong

class AndroidWebViewTimerClock(
    private val main: WebViewMainGate = AndroidWebViewMainGate(),
) : WebViewTimerClock {
    @Volatile
    private var view = java.lang.ref.WeakReference<WebView>(null)
    @Volatile
    private var desiredPaused = false
    private val revision = AtomicLong()

    override fun attach(host: Any) {
        val webView = host as? WebView ?: return
        view = java.lang.ref.WeakReference(webView)
        // Re-apply the latest desired timer state on the newly attached live WebView so
        // an earlier resumeTimers() dropped on a destroyed/null host cannot leave timers stuck paused.
        update(desiredPaused)
    }

    override fun detach(host: Any) {
        if (view.get() === host) {
            view = java.lang.ref.WeakReference(null)
        }
    }

    override fun pauseTimers() {
        desiredPaused = true
        update(paused = true)
    }

    override fun resumeTimers() {
        desiredPaused = false
        update(paused = false)
    }

    private fun update(paused: Boolean) {
        val requested = revision.incrementAndGet()
        main.post {
            if (requested != revision.get()) return@post
            val host = view.get() ?: return@post
            if (paused) host.pauseTimers() else host.resumeTimers()
        }
    }
}
