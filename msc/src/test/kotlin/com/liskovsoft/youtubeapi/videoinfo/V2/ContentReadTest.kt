package com.liskovsoft.youtubeapi.videoinfo.V2

import org.junit.Assert.*
import org.junit.Test

class ContentReadTest {
    @Test fun readsShortsContentImagesAndFallsBackOnlyWhenMissing() {
        val body = """{"contents":[{"shortsLockupViewModel":{"onTap":{"innertubeCommand":{"reelWatchEndpoint":{"videoId":"abcdefghijk"}}},"contentImage":{"thumbnailViewModel":{"image":{"sources":[{"url":"https://i.ytimg.com/vi/abcdefghijk/oar2.jpg"}]}}}}},{"shortsLockupViewModel":{"onTap":{"innertubeCommand":{"reelWatchEndpoint":{"videoId":"12345678901"}}}}}]}"""
        val items = searchPage(body).items
        assertEquals("https://i.ytimg.com/vi/abcdefghijk/oar2.jpg", items[0].thumbnail)
        assertEquals("https://i.ytimg.com/vi/12345678901/hqdefault.jpg", items[1].thumbnail)
    }
    @Test fun readsTileMetadataLinesAndDuration() {
        val body = """{"contents":[{"tileRenderer":{"onSelectCommand":{"watchEndpoint":{"videoId":"video"}},"header":{"tileHeaderRenderer":{"thumbnail":{"thumbnails":[{"url":"https://image"}]},"thumbnailOverlays":[{"thumbnailOverlayTimeStatusRenderer":{"text":{"simpleText":"3:42"}}}]}},"metadata":{"tileMetadataRenderer":{"title":{"simpleText":"A song"},"lines":[{"lineRenderer":{"items":[{"lineItemRenderer":{"text":{"runs":[{"text":"Artist","navigationEndpoint":{"browseEndpoint":{"browseId":"UCartist"}}}]}}}]}},{"lineRenderer":{"items":[{"lineItemRenderer":{"text":{"simpleText":"12M views"}}},{"lineItemRenderer":{"text":{"simpleText":"•"}}},{"lineItemRenderer":{"text":{"simpleText":"2 days ago"}}}]}}]}}}}]}"""
        val item = searchPage(body).items.single()
        assertEquals("A song", item.title)
        assertEquals("Artist", item.author)
        assertEquals("UCartist", item.channelId)
        assertEquals("12M views", item.viewCount)
        assertEquals("2 days ago", item.published)
        assertEquals("3:42", item.duration)
        assertEquals("https://image", item.thumbnail)
    }

    @Test fun readsModernLockupsAndKeepsTheirActions() {
        val body = """{"contents":[{"lockupViewModel":{"contentId":"v","metadata":{"lockupMetadataViewModel":{"title":{"content":"Modern"},"menuButton":{"buttonViewModel":{"title":"Hide","onTap":{"innertubeCommand":{"feedbackEndpoint":{"feedbackToken":"opaque"}}}}}}},"contentImage":{"thumbnailViewModel":{"image":{"sources":[{"url":"https://image"}]}}},"rendererContext":{"commandContext":{"onTap":{"innertubeCommand":{"watchEndpoint":{"videoId":"v","startTimeSeconds":12,"playerParams":"player"}}}}}}},{"shortsLockupViewModel":{"overlayMetadata":{"primaryText":{"content":"Short"}},"onTap":{"innertubeCommand":{"reelWatchEndpoint":{"videoId":"short"}}}}},{"tileRenderer":{"onSelectCommand":{"browseEndpoint":{"browseId":"UCchannel","params":"tab"}}}}]}"""
        val items = searchPage(body).items
        assertEquals(listOf("video", "short", "channel"), items.map { it.kind })
        assertEquals("Modern", items[0].title)
        assertEquals("https://image", items[0].thumbnail)
        assertEquals(12L, items[0].startSeconds)
        assertEquals("player", items[0].playerParams)
        val action = items[0].actions.single()
        assertEquals("feedbackEndpoint", action.endpoint.name)
        assertEquals("opaque", jsonObject(action.endpoint.payload)!!.text("feedbackToken"))
        assertEquals("tab", items[2].params)
    }

    @Test fun keepsMixedGroupOrderWithoutRepeatingNestedContainers() {
        val body = """{"contents":[{"richShelfRenderer":{"title":"First","contents":[{"videoRenderer":{"videoId":"a"}}]}},{"shelfRenderer":{"title":"Second","contents":[{"videoRenderer":{"videoId":"b"}}]}},{"itemSectionRenderer":{"contents":[{"shelfRenderer":{"title":"Third","contents":[{"videoRenderer":{"videoId":"c"}}]}}]}}]}"""
        assertEquals(listOf("First", "Second", "Third"), searchPage(body).groups.map { it.title })
    }

    @Test fun keepsPlaylistIdentityWhenALockupAlsoHasAFirstVideo() {
        val body = """{"lockupViewModel":{"contentId":"PLlist","contentType":"LOCKUP_CONTENT_TYPE_PLAYLIST","rendererContext":{"commandContext":{"onTap":{"innertubeCommand":{"watchEndpoint":{"videoId":"first","playlistId":"PLlist"}}}}}}}"""
        val item = searchPage(body).items.single()
        assertEquals("playlist", item.kind)
        assertEquals("PLlist", item.id)
        assertEquals("PLlist", item.playlistId)
    }

    @Test fun readsMembersOnlyAndPremiereBadgesWithoutConflation() {
        val body = """{"contents":[
            {"videoRenderer":{"videoId":"mem1","title":{"simpleText":"Members Video"},"badges":[{"metadataBadgeRenderer":{"style":"BADGE_STYLE_TYPE_MEMBERS_ONLY","label":"Members only"}}],"lengthText":{"simpleText":"12:34"}}},
            {"lockupViewModel":{"contentId":"mem2","metadata":{"lockupMetadataViewModel":{"title":{"content":"Lockup Members"},"metadata":{"contentMetadataViewModel":{"metadataRows":[{"metadataParts":[{"badgeViewModel":{"badgeStyle":"BADGE_MEMBERS_ONLY","badgeText":"仅限会员"}}]}]}}}},"rendererContext":{"commandContext":{"onTap":{"innertubeCommand":{"watchEndpoint":{"videoId":"mem2"}}}}}}},
            {"videoRenderer":{"videoId":"pre1","title":{"simpleText":"Upcoming Premiere"},"upcomingEventData":{"startTime":"1800000000"},"thumbnailOverlays":[{"thumbnailOverlayTimeStatusRenderer":{"style":"UPCOMING","text":{"simpleText":"UPCOMING"}}}],"badges":[{"metadataBadgeRenderer":{"style":"BADGE_STYLE_TYPE_LIVE_NOW","label":"PREMIERE"}}]}},
            {"videoRenderer":{"videoId":"pre2","title":{"simpleText":"Members Premiere"},"upcomingEventData":{"startTime":"1800000000"},"badges":[{"metadataBadgeRenderer":{"icon":{"iconType":"SPONSORSHIP_STAR"},"label":"仅限频道会员"}},{"metadataBadgeRenderer":{"label":"首播"}}]}},
            {"videoRenderer":{"videoId":"live1","title":{"simpleText":"Active Live"},"thumbnailOverlays":[{"thumbnailOverlayTimeStatusRenderer":{"style":"LIVE","text":{"simpleText":"LIVE"}}}]}}
        ]}"""
        val items = searchPage(body).items.associateBy { it.id }

        val mem1 = items.getValue("mem1")
        assertTrue(mem1.membersOnly)
        assertFalse(mem1.premiere)
        assertFalse(mem1.live)

        val mem2 = items.getValue("mem2")
        assertTrue(mem2.membersOnly)
        assertFalse(mem2.premiere)
        assertFalse(mem2.live)

        val pre1 = items.getValue("pre1")
        assertTrue(pre1.premiere)
        assertFalse(pre1.live)
        assertFalse(pre1.membersOnly)

        val pre2 = items.getValue("pre2")
        assertTrue(pre2.premiere)
        assertTrue(pre2.membersOnly)
        assertFalse(pre2.live)

        val live1 = items.getValue("live1")
        assertTrue(live1.live)
        assertFalse(live1.premiere)
        assertFalse(live1.membersOnly)
    }
}
