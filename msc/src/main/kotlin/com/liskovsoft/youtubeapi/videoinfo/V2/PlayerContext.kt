package com.liskovsoft.youtubeapi.videoinfo.V2

import java.util.Locale

data class PlayerScript(val url: String, val source: String)
data class PlayerChallengeRequest(val script: PlayerScript, val signatures: Set<String>, val throttles: Set<String>)
interface PlayerSolver { fun solve(request: PlayerChallengeRequest): PlayerChallenge }
enum class TokenPurpose { PLAYER, MEDIA, SUBTITLE }
data class PlayerTokenRequest(val client: PlayerClient, val videoId: String, val context: RequestContext, val purpose: TokenPurpose)
data class PlayerToken @JvmOverloads constructor(
    val value: String,
    val expiresAtMs: Long,
    val livingRoomPoTokenId: String? = null,
    val visitorData: String? = null,
) { override fun toString() = "PlayerToken(expiresAtMs=$expiresAtMs)" }
interface PlayerTokenProvider { fun token(request: PlayerTokenRequest): PlayerToken? }

enum class PlayerAccessRestriction { PAYMENT_REQUIRED, MEMBERS_ONLY, UPCOMING_PREMIERE, LOGIN_REQUIRED }

internal fun playerAccessRestriction(
    status: String?,
    reason: String?,
    offerId: String? = null,
): PlayerAccessRestriction? {
    if (status == "OK" || status == null) return null
    if (status == "LIVE_STREAM_OFFLINE") return PlayerAccessRestriction.UPCOMING_PREMIERE
    if (offerId.equals("sponsors_only_video", ignoreCase = true)) {
        return PlayerAccessRestriction.MEMBERS_ONLY
    }
    val text = reason.orEmpty().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")
    // Channel members-only videos (separate from pay-per-view purchase/rental).
    val membersOnly = listOf(
        "join this channel to get access to members-only",
        "members-only content",
        "available to this channel's members",
        "成为此频道的会员",
        "成為這個頻道的會員",
        "加入此频道",
        "加入這個頻道",
        "频道会员专享",
        "頻道會員專屬",
        "会员专享内容",
        "会员专享的内容",
        "會員專屬內容",
        "このチャンネルのメンバーになって",
        "이 채널에 가입하여 회원 전용",
    ).any(text::contains)
    // Only explicit purchase/rental messages establish a paywall. Generic
    // UNPLAYABLE, sign-in, age and bot checks do not establish one.
    val paid = listOf("requires payment to watch", "purchase this video", "rent this video",
        "purchase or rent", "buy or rent", "需付费观看", "需要付费才能观看", "需付費觀看",
        "需要付費才能觀看", "购买此视频", "購買這部影片", "租借這部影片")
        .any(text::contains)
    return when {
        membersOnly -> PlayerAccessRestriction.MEMBERS_ONLY
        paid -> PlayerAccessRestriction.PAYMENT_REQUIRED
        status == "LOGIN_REQUIRED" -> PlayerAccessRestriction.LOGIN_REQUIRED
        else -> null
    }
}

private fun isSabrDegradedMuxedOnly(
    answer: PlayerAnswer,
    playback: Playback,
    preference: PlaybackPreference,
): Boolean {
    if (preference.audioOnly || answer.live || preference.maxHeight <= 360) return false
    val onlyMuxed = !playback.videoUrl.isNullOrBlank() &&
        playback.audioUrl.isNullOrBlank() &&
        playback.hlsUrl.isNullOrBlank() &&
        playback.dashUrl.isNullOrBlank()
    if (!onlyMuxed) return false
    val hasSabrAdaptive = !answer.sabrUrl.isNullOrBlank() || answer.sabrFormats.isNotEmpty()
    val maxMuxedHeight = answer.muxedFormats.maxOfOrNull { it.height ?: 0 } ?: 0
    return hasSabrAdaptive && maxMuxedHeight <= 360
}

data class PlayerLoadAttempt(val client: PlayerClient, val status: String?, val error: RequestError?, val elapsedMs: Long,
    val restriction: PlayerAccessRestriction? = null, val authenticated: Boolean = false)

@JvmOverloads
fun loadPlayer(videoId: String, context: RequestContext, http: HttpClient = JvmHttpClient(),
    script: PlayerScript? = null, solver: PlayerSolver? = null, tokens: PlayerTokenProvider? = null,
    queues: PlayerClientQueues = PlayerClientQueues(), excluded: Set<PlayerClient> = emptySet(),
    now: () -> Long = System::currentTimeMillis,
    preference: PlaybackPreference = PlaybackPreference(),
    onAttempt: ((PlayerLoadAttempt) -> Unit)? = null,
    deferred: Set<PlayerClient> = emptySet(),
    scriptLoader: (() -> PlayerScript?)? = null): ReadResult<PlayerLoad> {
    if (!videoIdAccepted(videoId)) return ReadResult(error = RequestError(RequestFailure.INVALID, "invalid_video_id"))
    var answer: PlayerAnswer? = null
    var lastError: RequestError? = null
    var verification: RequestError? = null
    var terminalRestriction = false
    var degradedFallback: Pair<PlayerClient, PlayerAnswer>? = null
    val signIn = if (context.signedIn) SignIn.SIGNED_IN else SignIn.SIGNED_OUT
    var tokenDeadline: Long? = null
    val activeScript by lazy { scriptLoader?.invoke() ?: script }
    fun tokenDetails(client: PlayerClient, purpose: TokenPurpose, identity: RequestContext): PlayerToken? {
        val value = tokens?.token(PlayerTokenRequest(client, videoId, identity, purpose))
            ?.takeIf { it.value.isNotBlank() && it.expiresAtMs > now() } ?: return null
        tokenDeadline = minOf(tokenDeadline ?: Long.MAX_VALUE, value.expiresAtMs)
        return value
    }
    fun token(client: PlayerClient, purpose: TokenPurpose, identity: RequestContext): String? =
        tokenDetails(client, purpose, identity)?.value
    val result = PlayerAttempt(queues).runCancellable(signIn, deferred, excluded,
        { lastError?.kind == RequestFailure.CANCELLED || terminalRestriction }) run@ { client ->
        if (Thread.currentThread().isInterrupted) {
            lastError = RequestError(RequestFailure.CANCELLED, "cancelled")
            return@run PlayerAnswer(true, null, null, false, false, false, false)
        }
        val started = now()
        var status: String? = null
        var restriction: PlayerAccessRestriction? = null
        var failure: RequestError? = null
        fun rejected(error: RequestError, answer: PlayerAnswer = PlayerAnswer(true, null, null, false, false, false, false)): PlayerAnswer {
            lastError = error
            failure = error
            if (error.kind == RequestFailure.VERIFICATION) verification = error
            return answer
        }
        tokenDeadline = null
        val identity = when (client) {
            PlayerClient.TV, PlayerClient.TV_TIZEN, PlayerClient.TV_DOWNGRADED -> context
            PlayerClient.WEB, PlayerClient.WEB_SAFARI, PlayerClient.WEB_EMBED ->
                context.copy(accountId = null, accessToken = null, onBehalfOfUser = null)
            else -> context.anonymous()
        }
        try {
            val requestScript = if (client == PlayerClient.VISIONOS || client == PlayerClient.ANDROID_VR) script else activeScript
            val playerToken = tokenDetails(client, TokenPurpose.PLAYER, identity)
            val effectiveVisitor = playerToken?.visitorData?.takeIf { it.isNotBlank() } ?: identity.visitor
            val effectiveIdentity = if (effectiveVisitor != identity.visitor) identity.copy(visitor = effectiveVisitor) else identity
            var query = contextualQuery(playerQuery(client, videoId, effectiveVisitor,
                requestScript?.let { signatureTimestamp(it.source) }), effectiveIdentity)
            val pot = playerToken?.value
            val livingRoomId = playerToken?.livingRoomPoTokenId?.takeIf { it.isNotBlank() }
            if (pot != null || livingRoomId != null) {
                val root = jsonObject(query.body)!!
                val updatedFields = LinkedHashMap<String, Json>(root.fields)
                if (pot != null) {
                    updatedFields["serviceIntegrityDimensions"] = Json.Obj(mapOf("poToken" to Json.Str(pot)))
                }
                if (livingRoomId != null) {
                    val ctxObj = root.obj("context")
                    val clientObj = ctxObj?.obj("client")
                    if (ctxObj != null && clientObj != null) {
                        val existingTvAppInfo = clientObj.obj("tvAppInfo")?.fields.orEmpty()
                        val updatedClient = Json.Obj(clientObj.fields + ("tvAppInfo" to Json.Obj(
                            existingTvAppInfo + ("livingRoomPoTokenId" to Json.Str(livingRoomId))
                        )))
                        updatedFields["context"] = Json.Obj(ctxObj.fields + ("client" to updatedClient))
                    }
                }
                query = query.copy(body = Json.Obj(updatedFields).encode())
            }
            val response = requestObject(query, http)
            if (!response.ok) {
                return@run rejected(response.error ?: RequestError(RequestFailure.PARSE, "empty_player_response"))
            }
            val receivedAt = now()
            var fetched = playerAnswer(response.value!!)
            status = fetched.status?.takeIf { it.matches(Regex("[A-Z_]{1,48}")) }
            if (isBotCheck(fetched.reason)) {
                return@run rejected(RequestError(RequestFailure.VERIFICATION, "playability_bot_check"), fetched)
            }
            restriction = playerAccessRestriction(status, fetched.reason, fetched.offerId)
            if (restriction == PlayerAccessRestriction.UPCOMING_PREMIERE ||
                (identity.signedIn && (restriction == PlayerAccessRestriction.MEMBERS_ONLY ||
                    restriction == PlayerAccessRestriction.PAYMENT_REQUIRED))) {
                terminalRestriction = true
                val code = status?.let { "playability_${it.lowercase(Locale.ROOT)}" } ?: "playability_unplayable"
                return@run rejected(RequestError(RequestFailure.UNSUPPORTED, code),
                    fetched.copy(hasDirectUrl = false, hasHls = false, hasMuxed = false,
                        hlsUrl = null, dashUrl = null, sabrUrl = null))
            }
            fetched = openBoundFormats(fetched, script, solver) { activeScript }
            // Tokens decorate usable URLs; they cannot create a missing source or
            // satisfy an unsupported format preference. Reject before costly minting.
            val selectedPlayback = selectPlayback(fetched, preference)
            if (!selectedPlayback.hasSource()) {
                val status = fetched.status?.takeIf { it != "OK" && it.matches(Regex("[A-Z_]{1,48}")) }
                return@run rejected(RequestError(RequestFailure.UNSUPPORTED,
                    status?.let { "playability_${it.lowercase(Locale.ROOT)}" } ?: "no_matching_format"),
                    fetched.copy(hasDirectUrl = false, hasHls = false, hasMuxed = false,
                        hlsUrl = null, dashUrl = null, sabrUrl = null))
            }
            val mediaPot = token(client, TokenPurpose.MEDIA, effectiveIdentity)
            if (mediaPot != null) {
                fun attach(formats: List<PlayerFormat>) = formats.map { it.copy(url = it.url?.let { url -> urlWithParameter(url, "pot", mediaPot) }) }
                fetched = fetched.copy(muxedFormats = attach(fetched.muxedFormats), adaptiveFormats = attach(fetched.adaptiveFormats),
                    muxedUrls = fetched.muxedUrls.map { urlWithParameter(it, "pot", mediaPot) },
                    adaptiveUrls = fetched.adaptiveUrls.map { urlWithParameter(it, "pot", mediaPot) },
                    hlsUrl = fetched.hlsUrl?.let { urlWithParameter(it, "pot", mediaPot) })
            }
            val subtitlePot = if (fetched.captions.any { !it.url.isNullOrBlank() })
                token(client, TokenPurpose.SUBTITLE, effectiveIdentity) else null
            if (subtitlePot != null) fetched = fetched.copy(captions = fetched.captions.map {
                it.copy(url = it.url?.let { url -> urlWithParameter(url, "pot", subtitlePot) })
            })
            val deadlines = listOfNotNull(tokenDeadline, fetched.expiresInSeconds?.let { receivedAt + it.coerceIn(0, 31536000) * 1000 })
            fetched = fetched.copy(expiresAtMs = if (deadlines.isEmpty()) null else deadlines.min(),
                mediaAvailableAtMs = if (fetched.mediaWaitMs > 0) receivedAt + fetched.mediaWaitMs else 0)
            if (fetched.expiresAtMs?.let { it <= now() } == true) {
                return@run rejected(RequestError(RequestFailure.UNSUPPORTED, "expired_player_source"),
                    PlayerAnswer(false, null, null, false, false, false, fetched.live))
            }
            // A SABR-rolled client that only leaves a 360p muxed stub (e.g. TV itag 18)
            // should not lock playback to 360p when a later client serves full HD adaptive.
            // Keep it as a last-resort fallback and keep walking the queue.
            if (isSabrDegradedMuxedOnly(fetched, selectedPlayback, preference)) {
                if (degradedFallback == null) degradedFallback = client to fetched
                return@run rejected(RequestError(RequestFailure.UNSUPPORTED, "sabr_muxed_only"),
                    fetched.copy(hasDirectUrl = false, hasHls = false, hasMuxed = false,
                        hlsUrl = null, dashUrl = null, sabrUrl = null))
            }
            answer = fetched
            fetched
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            rejected(RequestError(RequestFailure.CANCELLED, "cancelled"))
        } catch (failure: PlayerScriptException) {
            rejected(failure.error)
        } catch (error: Exception) {
            rejected(RequestError(RequestFailure.UNSUPPORTED, "challenge_failed", cause = error.javaClass.simpleName))
        } finally {
            onAttempt?.invoke(PlayerLoadAttempt(client, status, failure, (now() - started).coerceAtLeast(0), restriction, identity.signedIn))
        }
    }
    if (result.client == null) {
        if (lastError?.kind != RequestFailure.CANCELLED && !terminalRestriction) {
            degradedFallback?.let { (fallbackClient, fallbackAnswer) ->
                return ReadResult(PlayerLoad(result.form, fallbackClient, fallbackAnswer))
            }
        }
        return ReadResult(error = lastError?.takeIf { it.kind == RequestFailure.CANCELLED }
            ?: verification ?: lastError ?: RequestError(RequestFailure.UNSUPPORTED, "no_playable_source"))
    }
    return ReadResult(PlayerLoad(result.form, result.client, answer))
}
