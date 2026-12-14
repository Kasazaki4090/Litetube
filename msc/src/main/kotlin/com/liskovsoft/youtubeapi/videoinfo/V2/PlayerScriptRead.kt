package com.liskovsoft.youtubeapi.videoinfo.V2

import java.net.URI

interface PlayerScriptProvider {
    fun script(videoId: String, context: RequestContext, fresh: Boolean): ReadResult<PlayerScript>

    /** A revision known without I/O; null requires resolving the script before cache lookup. */
    fun cacheKey(videoId: String, context: RequestContext): String? = null
}

internal class PlayerScriptException(val error: RequestError) : Exception(error.code)

class JvmPlayerScripts(private val http: HttpClient = JvmHttpClient(), private val now: () -> Long = System::currentTimeMillis,
    maxEntries: Int = 8, private val ttlMs: Long = 30 * 60 * 1000) : PlayerScriptProvider {
    private val cache = TimedCache<String, PlayerScript>(maxEntries, now)
    private val urlCache = TimedCache<String, PlayerScript>(maxEntries, now)

    @Synchronized override fun script(videoId: String, context: RequestContext, fresh: Boolean): ReadResult<PlayerScript> {
        if (!videoIdAccepted(videoId)) return ReadResult(error = RequestError(RequestFailure.INVALID, "invalid_video_id"))
        val key = videoId + "\u0000" + context.scope()
        if (!fresh) cache.get(key)?.let { return ReadResult(it) }
        val pageUrl = urlWithParameter("https://www.youtube.com/embed/$videoId", "hl", context.language)
        val page = requestWithRetries(pageUrl)
        if (!page.ok) return ReadResult(error = page.error)
        val url = playerScriptUrl(page.value!!) ?: return ReadResult(error = RequestError(RequestFailure.PARSE, "missing_player_script"))
        val uri = try { URI(url) } catch (_: Exception) { null }
        if (uri?.scheme != "https" || uri.host != "www.youtube.com" || uri.port !in listOf(-1, 443))
            return ReadResult(error = RequestError(RequestFailure.PARSE, "invalid_player_script_url"))
        if (!fresh) urlCache.get(url)?.let { cached ->
            cache.put(key, cached, ttlMs)
            return ReadResult(cached)
        }
        val loaded = requestWithRetries(url)
        if (!loaded.ok) return ReadResult(error = loaded.error)
        if (loaded.value!!.isBlank()) return ReadResult(error = RequestError(RequestFailure.PARSE, "empty_player_script"))
        val script = PlayerScript(url, loaded.value)
        urlCache.put(url, script, ttlMs)
        cache.put(key, script, ttlMs)
        return ReadResult(script)
    }

    private fun requestWithRetries(url: String): ReadResult<String> {
        var last: ReadResult<String>? = null
        for (attempt in 1..3) {
            if (Thread.currentThread().isInterrupted) {
                return ReadResult(error = RequestError(RequestFailure.CANCELLED, "cancelled"))
            }
            val result = requestBody(HttpRequest("GET", url), http)
            if (result.ok && !result.value.isNullOrBlank()) return result
            last = result
            if (result.error?.kind == RequestFailure.CANCELLED) return result
        }
        return last ?: ReadResult(error = RequestError(RequestFailure.TRANSPORT, "script_load_failed"))
    }
}
