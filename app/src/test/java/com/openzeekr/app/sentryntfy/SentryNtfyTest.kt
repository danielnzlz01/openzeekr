package com.openzeekr.app.sentryntfy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SentryNtfyTest {

    @Test fun parsesNtfyDeepLinkHttpsUrlAndBareTopic() {
        val (s1, t1) = SentryNtfyStore.parseTopicOrLink(
            "https://ntfy.sh",
            "ntfy://ntfy.example.com/zk7x_secret_topic_99?display=My+7X",
        )
        assertEquals("https://ntfy.example.com", s1)
        assertEquals("zk7x_secret_topic_99", t1)
        assertTrue(SentryNtfyStore.isValidTopic(t1))

        val (s2, t2) = SentryNtfyStore.parseTopicOrLink(
            "https://ntfy.sh",
            "https://push.myhome.net:8443/zeekr_alerts",
        )
        assertEquals("https://push.myhome.net:8443", s2)
        assertEquals("zeekr_alerts", t2)

        val (s3, t3) = SentryNtfyStore.parseTopicOrLink("https://ntfy.sh", "plain_topic-123")
        assertEquals("https://ntfy.sh", s3)
        assertEquals("plain_topic-123", t3)

        // Plaintext http:// server must be rejected
        assertEquals("", SentryNtfyStore.normalizeServer("http://insecure.example.com"))
    }

    @Test fun firstInBurstDownloadsFirstPhotoAndSuppressesFollowUpsWithinCooldown() {
        // First trigger at t=1000s -> auto-download YES
        assertTrue(
            SentryNtfyStore.shouldAutoDownloadPhoto(
                mode = PhotoDownloadMode.FIRST_IN_BURST,
                hasAttachment = true,
                eventTimeSec = 1_000L,
                lastAutoPhotoAtSec = 0L,
                burstCooldownMin = 10,
                isUnmeteredWifi = false,
            ),
        )

        // Second trigger 90s later (inside 10m = 600s window) -> suppressed (on-demand button only!)
        assertFalse(
            SentryNtfyStore.shouldAutoDownloadPhoto(
                mode = PhotoDownloadMode.FIRST_IN_BURST,
                hasAttachment = true,
                eventTimeSec = 1_090L,
                lastAutoPhotoAtSec = 1_000L,
                burstCooldownMin = 10,
                isUnmeteredWifi = true,
            ),
        )

        // New incident 11m later (t=1660s >= 1000+600) -> auto-download YES again
        assertTrue(
            SentryNtfyStore.shouldAutoDownloadPhoto(
                mode = PhotoDownloadMode.FIRST_IN_BURST,
                hasAttachment = true,
                eventTimeSec = 1_660L,
                lastAutoPhotoAtSec = 1_000L,
                burstCooldownMin = 10,
                isUnmeteredWifi = false,
            ),
        )
    }

    @Test fun onDemandAndWifiOnlyModesEnforceDataBudget() {
        // ON_DEMAND_ONLY never auto-downloads even on Wi-Fi with 0 prior photos
        assertFalse(
            SentryNtfyStore.shouldAutoDownloadPhoto(
                mode = PhotoDownloadMode.ON_DEMAND_ONLY,
                hasAttachment = true,
                eventTimeSec = 2_000L,
                lastAutoPhotoAtSec = 0L,
                burstCooldownMin = 10,
                isUnmeteredWifi = true,
            ),
        )

        // WIFI_ONLY blocks on cellular, allows on unmetered Wi-Fi (outside burst)
        assertFalse(
            SentryNtfyStore.shouldAutoDownloadPhoto(
                mode = PhotoDownloadMode.WIFI_ONLY,
                hasAttachment = true,
                eventTimeSec = 2_000L,
                lastAutoPhotoAtSec = 0L,
                burstCooldownMin = 10,
                isUnmeteredWifi = false,
            ),
        )
        assertTrue(
            SentryNtfyStore.shouldAutoDownloadPhoto(
                mode = PhotoDownloadMode.WIFI_ONLY,
                hasAttachment = true,
                eventTimeSec = 2_000L,
                lastAutoPhotoAtSec = 0L,
                burstCooldownMin = 10,
                isUnmeteredWifi = true,
            ),
        )
    }

    @Test fun parsesNtfyNdjsonMessagesAndIgnoresKeepaliveEvents() {
        val sample = listOf(
            """{"id":"open1","time":1700000000,"event":"open","topic":"secret"}""",
            """{"id":"msgA","time":1700000010,"event":"message","topic":"secret","title":"Sentry Alert",""" +
                """"message":"Motion near front-left","attachment":{"name":"sentry.jpg",""" +
                """"url":"https://ntfy.sh/file/msgA.jpg","size":84210}}""",
            """{"id":"ka1","time":1700000020,"event":"keepalive","topic":"secret"}""",
            """{"id":"msgB","time":1700000045,"event":"message","topic":"secret","title":"Sentry Alert","message":"Text-only fallback"}""",
        ).joinToString("\n")

        val parsed = SentryNtfyClient.parseNdjson(sample)
        assertEquals(2, parsed.size)
        assertEquals("msgA", parsed[0].id)
        assertEquals("https://ntfy.sh/file/msgA.jpg", parsed[0].attachmentUrl)
        assertEquals(84_210L, parsed[0].attachmentBytes)
        assertEquals("msgB", parsed[1].id)
        assertEquals(null, parsed[1].attachmentUrl)
    }
}
