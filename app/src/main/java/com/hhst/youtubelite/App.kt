package com.hhst.youtubelite

import android.app.Application
import android.webkit.WebSettings
import androidx.work.Configuration
import androidx.work.WorkManager
import com.hhst.youtubelite.core.Constants
import com.hhst.youtubelite.core.NetworkPreconnector
import com.hhst.youtubelite.di.appModule
import com.hhst.youtubelite.diagnostics.AppLog
import com.hhst.youtubelite.downloader.engine.DownloadNetworkRestore
import com.hhst.youtubelite.downloader.engine.DownloadStartupReconciler
import com.hhst.youtubelite.downloader.engine.KoinDownloadWorkerFactory
import com.hhst.youtubelite.downloader.engine.DownloadNotificationWatcher
import com.hhst.youtubelite.extension.ExtensionManager
import com.hhst.youtubelite.extension.PreferenceKeys
import com.hhst.youtubelite.extractor.EjsRuntimeProcess
import com.hhst.youtubelite.extractor.Promise
import com.hhst.youtubelite.player.datasource.CodecCapabilities
import com.hhst.youtubelite.player.datasource.PlayerDataSource
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import org.koin.android.ext.android.get
import org.koin.android.ext.koin.androidContext
import org.koin.android.ext.koin.androidLogger
import org.koin.core.context.startKoin
import org.koin.core.logger.Level

/** Lightweight process entry. Playback/download startup is explicitly opt-in. */
class App : Application(), Configuration.Provider {

    @Volatile var mediaRuntimeStarted = false
        private set

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setWorkerFactory(KoinDownloadWorkerFactory()).build()

    override fun onCreate() {
        super.onCreate()
        AppLog.initialize(this)
        if (EjsRuntimeProcess.initialize(this)) return
        com.hhst.youtubelite.core.YoutubeThumbnail.initialize(this)
        com.hhst.youtubelite.data.media.MediaSession.initialize(com.hhst.youtubelite.data.media.PreferencesAuthStore(this)) {
            get<ExtensionManager>()
                .isEnabled(PreferenceKeys.PRIVATE_BROWSING)
        }
        startKoin {
            androidLogger(Level.ERROR)
            androidContext(this@App)
            modules(appModule)
        }
        // Restore the cached genuine User-Agent off the main thread so cold start skips synchronous PackageManager IPC and SharedPreferences reads before frame 1.
        Promise.DEFAULT_SCOPE.launch {
            userAgentStamp()?.let { stamp ->
                getSharedPreferences("webview-runtime", MODE_PRIVATE).let { saved ->
                    if (saved.getString("stamp", null) == stamp) {
                        Constants.genuineUserAgent = saved.getString("user-agent", "").orEmpty()
                    }
                }
            }
        }
        Promise.DEFAULT_SCOPE.launch {
            NetworkPreconnector.preconnect(
                get<OkHttpClient>(),
                dataSaver = { get<ExtensionManager>().isEnabled(PreferenceKeys.DATA_SAVER) },
            )
        }
        // Home card warm-up still prepares the web fallback while browsing. A direct VOD
        // cold-open must not start an unused JS runtime alongside its first media requests.
        registerActivityLifecycleCallbacks(com.hhst.youtubelite.player.PlaybackLifecycle())
        // Publish the persisted appearance before the first activity composes.
        get<ExtensionManager>().let { prefs ->
            com.hhst.youtubelite.ui.theme.AppAppearance.update(prefs.themeMode())
        }
    }

    @Synchronized fun startMediaRuntime() {
        if (mediaRuntimeStarted) return
        mediaRuntimeStarted = true
        Promise.DEFAULT_SCOPE.launch {
            CodecCapabilities.warm()
            if (Constants.genuineUserAgent.isBlank()) {
                Constants.genuineUserAgent = runCatching { WebSettings.getDefaultUserAgent(this@App) }.getOrDefault("")
                if (Constants.genuineUserAgent.isNotBlank()) {
                    userAgentStamp()?.let { stamp ->
                        getSharedPreferences("webview-runtime", MODE_PRIVATE).edit()
                            .putString("stamp", stamp).putString("user-agent", Constants.genuineUserAgent).apply()
                    }
                }
            }
            com.hhst.youtubelite.core.PreferenceStore.app(this@App).let { kv ->
                if (!kv.getBool("youtube-engine-v1-migrated", false)) {
                    kv.keys().filter { it.startsWith("extractor:stream:") || it == "extractor:client_order" }
                        .forEach(kv::remove)
                    kv.putBool("youtube-engine-v1-migrated", true)
                }
            }
            WorkManager.getInstance(this@App)
            PlayerDataSource.precache(this@App)
        }
        Promise.DEFAULT_SCOPE.launch {
            get<DownloadStartupReconciler>().reconcile()
        }
        get<DownloadNotificationWatcher>().start()
        DownloadNetworkRestore.start(this)
    }

    private fun userAgentStamp(): String? = runCatching {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) return@runCatching null
        val provider = android.webkit.WebView.getCurrentWebViewPackage() ?: return@runCatching null
        "${provider.packageName}:${androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(provider)}:${android.os.Build.FINGERPRINT}"
    }.getOrNull()
}
