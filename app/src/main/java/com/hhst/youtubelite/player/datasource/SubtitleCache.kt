@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.hhst.youtubelite.player.datasource

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * Bounded, session-scoped in-memory cache for sidecar subtitle documents.
 *
 * Media3's [androidx.media3.extractor.text.SubtitleExtractor] re-opens its
 * [DataSource] from byte 0 on seeks and track OFF->ON toggles. Caching
 * completed non-empty caption payloads avoids redundant `/api/timedtext`
 * requests that trigger YouTube HTTP 429 rate limits.
 */
internal class SubtitleCache(private val now: () -> Long = System::currentTimeMillis) {
    private class Entry(val bytes: ByteArray, val until: Long)

    private val entries = LinkedHashMap<String, Entry>(16, 0.75f, true)
    private val lock = Any()

    fun factory(
        scope: String,
        expires: Long,
        current: () -> Boolean,
        upstream: DataSource.Factory,
    ): DataSource.Factory = DataSource.Factory {
        object : DataSource {
            private var source: DataSource? = null
            private val listeners = mutableListOf<TransferListener>()
            private var capture: ByteArrayOutputStream? = null
            private var expectedLength = C.LENGTH_UNSET.toLong()
            private var key = ""
            private var complete = false

            override fun addTransferListener(listener: TransferListener) {
                listeners += listener
            }

            override fun open(dataSpec: DataSpec): Long {
                if (!current()) throw IOException("MEDIA_SESSION_CHANGED")
                if (expires <= now()) throw IOException("MEDIA_URL_EXPIRED")
                key = cacheKey(scope, dataSpec.uri.toString())
                val whole = dataSpec.position == 0L && dataSpec.length == C.LENGTH_UNSET.toLong()
                val hit = synchronized(lock) {
                    entries.entries.removeAll { it.value.until <= now() }
                    entries[key]?.bytes
                }
                val delegate = if (hit == null) upstream.createDataSource() else ByteArrayDataSource(hit)
                source = delegate
                listeners.forEach(delegate::addTransferListener)
                expectedLength = C.LENGTH_UNSET.toLong()
                complete = false
                capture = null
                val length = delegate.open(dataSpec)
                if (hit == null && whole) {
                    expectedLength = length
                    if (length == C.LENGTH_UNSET.toLong() || (length in 1..MAX_DOCUMENT_BYTES.toLong())) {
                        capture = ByteArrayOutputStream()
                    }
                }
                return length
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (!current()) throw IOException("MEDIA_SESSION_CHANGED")
                val count = requireNotNull(source).read(buffer, offset, length)
                capture?.let { bytes ->
                    if (count > 0) {
                        if (bytes.size() + count <= MAX_DOCUMENT_BYTES) {
                            bytes.write(buffer, offset, count)
                            // SubtitleExtractor stops reading once bytesRead == input.getLength()
                            // without issuing an extra EOF read when Content-Length is known.
                            if (expectedLength > 0 && bytes.size().toLong() == expectedLength) {
                                commit(bytes)
                            }
                        } else {
                            capture = null
                        }
                    } else if (count == C.RESULT_END_OF_INPUT) {
                        commit(bytes)
                    }
                }
                return count
            }

            private fun commit(bytes: ByteArrayOutputStream) {
                if (complete) return
                complete = true
                capture = null
                val document = bytes.toByteArray().takeIf { current() && it.isNotEmpty() } ?: return
                val nowMs = now()
                val until = computeUntil(nowMs, expires)
                if (until <= nowMs) return
                synchronized(lock) {
                    entries[key] = Entry(document, until)
                    var total = entries.values.sumOf { it.bytes.size }
                    while (total > MAX_CACHE_BYTES && entries.isNotEmpty()) {
                        total -= entries.remove(entries.keys.first())!!.bytes.size
                    }
                }
            }

            override fun getUri(): Uri? = source?.uri

            override fun getResponseHeaders(): Map<String, List<String>> = source?.responseHeaders.orEmpty()

            override fun close() {
                try {
                    source?.close()
                } finally {
                    source = null
                    capture = null
                    expectedLength = C.LENGTH_UNSET.toLong()
                    complete = false
                }
            }
        }
    }

    companion object {
        const val MAX_DOCUMENT_BYTES = 1024 * 1024
        const val MAX_CACHE_BYTES = 2 * 1024 * 1024
        internal const val TTL_MS = 30 * 60_000L
        private const val EXPIRY_MARGIN_MS = 30_000L

        /**
         * Account- and network-route-scoped cache namespace.
         *
         * Reloads (`extractFresh`) rotate `session.key` via `nativeRecovery`,
         * which must not force a redundant `/api/timedtext` fetch when the
         * account and network route are unchanged.
         */
        internal fun scopeFor(session: com.hhst.youtubelite.extractor.YoutubeWebSession?): String {
            if (session == null) return "default"
            return "${session.account.name}:${session.accountIndex}:${session.delegatedId.orEmpty()}:${session.dataSyncId.orEmpty()}:${session.networkGeneration}"
        }

        internal fun computeUntil(nowMs: Long, expiresAtMs: Long): Long {
            val capped = if (expiresAtMs == Long.MAX_VALUE) Long.MAX_VALUE else expiresAtMs - EXPIRY_MARGIN_MS
            return minOf(nowMs + TTL_MS, capped)
        }

        /**
         * `/api/timedtext` rotates `expire`/`signature`/`ei`/`opi`/`pot` on every
         * extraction. Key on stable caption identity so retries, seeks, and CC
         * toggles reuse cached caption bytes without re-hitting YouTube.
         */
        internal fun cacheKey(scope: String, rawUrl: String): String {
            val beforeFragment = rawUrl.substringBefore('#')
            val pathPart = beforeFragment.substringBefore('?')
            val query = beforeFragment.substringAfter('?', "")
            if (pathPart.contains("/api/timedtext") && query.isNotEmpty()) {
                val params = LinkedHashMap<String, String>()
                for (part in query.split('&')) {
                    val eq = part.indexOf('=')
                    if (eq <= 0) continue
                    params[part.substring(0, eq)] = part.substring(eq + 1)
                }
                val v = params["v"]?.takeIf { it.isNotBlank() }
                if (v != null) {
                    val lang = params["lang"].orEmpty()
                    val kind = params["kind"].orEmpty()
                    val name = params["name"].orEmpty()
                    val tlang = params["tlang"].orEmpty()
                    val fmt = params["fmt"].orEmpty()
                    return "$scope:timedtext:v=$v&lang=$lang&kind=$kind&name=$name&tlang=$tlang&fmt=$fmt"
                }
            }
            return "$scope:$rawUrl"
        }
    }
}
