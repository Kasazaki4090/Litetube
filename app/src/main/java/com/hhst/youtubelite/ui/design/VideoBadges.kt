package com.hhst.youtubelite.ui.design

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.hhst.youtubelite.R

internal val MembersOnlyBadgeBg = Color(0xE60F7D2E)

/** Distinct corner pill for channel members-only videos so they never blend in with free videos. */
@Composable
internal fun BoxScope.MembersOnlyThumbnailBadge(
    membersOnly: Boolean,
    inset: Dp = 8.dp,
    line: Int = 16,
) {
    if (!membersOnly) return
    Box(
        Modifier.align(Alignment.TopStart).padding(inset).testTag("badge-members-only")
            .background(MembersOnlyBadgeBg, RoundedCornerShape(4.dp))
            .padding(horizontal = 5.dp, vertical = 1.dp),
        contentAlignment = Alignment.Center,
    ) {
        AppText(
            stringResource(R.string.badge_members_only),
            size = 11,
            line = line,
            weight = FontWeight.Medium,
            color = Color.White,
            maxLines = 1,
        )
    }
}

/**
 * Thumbnail bottom-end pill for Premiere, Live, or duration. Premieres render like Live
 * with a dedicated Premiere label instead of falling back to blank boxes or payment/premium badges.
 */
@Composable
internal fun BoxScope.ThumbnailStatusBadge(
    duration: String,
    live: Boolean,
    premiere: Boolean,
    inset: Dp = 8.dp,
    darkAlpha: Float = 0.75f,
    line: Int = 16,
    badgeTag: String? = null,
) {
    val label = when {
        premiere -> stringResource(R.string.badge_premiere)
        live -> duration.ifBlank { stringResource(R.string.player_live) }
        else -> duration
    }
    if (label.isBlank()) return
    val bg = if (live || premiere) DesignTokens.Red else Color.Black.copy(alpha = darkAlpha)
    Box(
        Modifier.align(Alignment.BottomEnd).padding(inset)
            .let { if (badgeTag != null) it.testTag(badgeTag) else it }
            .background(bg, RoundedCornerShape(4.dp))
            .padding(horizontal = 4.dp, vertical = 1.dp),
        contentAlignment = Alignment.Center,
    ) {
        AppText(label, size = 12, line = line, weight = FontWeight.Medium, color = Color.White, maxLines = 1)
    }
}
