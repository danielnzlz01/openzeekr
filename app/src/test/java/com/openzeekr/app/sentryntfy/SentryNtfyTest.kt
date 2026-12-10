package com.openzeekr.app.sentryntfy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SentryNtfyTest {

    @Test fun parsesNtfyDeepLinkHttpsUrlBareTopicAndCommandTopic() {
        val (s1, t1) = SentryNtfyStore.parseTopicOrLink(
            "https://ntfy.sh",
            "ntfy://ntfy.example.com/zk7x_secret_topic_99?display=My+7X",
        )
        assertEquals("https://ntfy.example.com", s1)
        assertEquals("zk7x_secret_topic_99", t1)
        assertTrue(SentryNtfyStore.isValidTopic(t1))
        assertEquals("zk7x_secret_topic_99-cmd", SentryNtfyClient.commandTopic(t1))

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

    @Test fun alwaysDownloadsEveryAlertPhotoUntilConfigurableDailyCapReached() {
        val cap25Mb = 25
        val mb = 1024L * 1024L

        // Every alert photo downloads while under 25 MB daily cap (even back-to-back!)
        assertTrue(
            SentryNtfyStore.shouldAutoDownloadPhoto(
                mode = PhotoDownloadMode.ALWAYS_WITHIN_CAP,
                hasAttachment = true,
                attachmentBytes = 95_000L,
                todayDownloadedBytes = 10L * mb,
                dailyCapMb = cap25Mb,
                isUnmeteredWifi = false,
            ),
        )

        // Once today's usage hits the 25 MB cap -> follow-ups become tap-to-load
        assertFalse(
            SentryNtfyStore.shouldAutoDownloadPhoto(
                mode = PhotoDownloadMode.ALWAYS_WITHIN_CAP,
                hasAttachment = true,
                attachmentBytes = 95_000L,
                todayDownloadedBytes = 25L * mb,
                dailyCapMb = cap25Mb,
                isUnmeteredWifi = true,
            ),
        )

        // Unlimited cap (0) always allows auto-download
        assertTrue(
            SentryNtfyStore.shouldAutoDownloadPhoto(
                mode = PhotoDownloadMode.ALWAYS_WITHIN_CAP,
                hasAttachment = true,
                attachmentBytes = 500_000L,
                todayDownloadedBytes = 200L * mb,
                dailyCapMb = 0,
                isUnmeteredWifi = false,
            ),
        )
    }

    @Test fun burstEvaluationHandlesWindLeavesMuteActionsAndAlarmBypass() {
        val t0 = 1_733_000_000L

        // 1st alert after quiet period -> Loud, no burst
        val first = SentryNtfyStore.evaluateAlertBurst(
            eventTimeSec = t0,
            isAlarm = false,
            priorAlertTimesDesc = emptyList(),
        )
        assertFalse(first.isBurstFollowUp)
        assertTrue(first.shouldAlertLoudly)
        assertFalse(first.showMuteActions)

        // 5 alerts within 14 min (consecutive gaps <= 10 min) -> Silent update, ×5 in 14 min, >=4 in 30m -> mute actions ON!
        val priors = listOf(t0 + 660L, t0 + 480L, t0 + 240L, t0)
        val fifth = SentryNtfyStore.evaluateAlertBurst(
            eventTimeSec = t0 + 840L, // 14 min from t0
            isAlarm = false,
            priorAlertTimesDesc = priors,
            quietWindowMin = 10,
        )
        assertTrue(fifth.isBurstFollowUp)
        assertEquals(5, fifth.countInBurst)
        assertEquals(14, fifth.spanMinutes)
        assertFalse(fifth.shouldAlertLoudly)
        assertTrue(fifth.showMuteActions)

        // ALARM (break-in / tamper) ALWAYS alerts loudly even while muted until back!
        val alarmWhileMuted = SentryNtfyStore.evaluateAlertBurst(
            eventTimeSec = t0 + 900L,
            isAlarm = true,
            priorAlertTimesDesc = priors + (t0 + 840L),
            mutedUntilBack = true,
        )
        assertTrue(alarmWhileMuted.shouldAlertLoudly)
        assertFalse(alarmWhileMuted.showMuteActions)
    }

    @Test fun parsesNtfyNdjsonMessagesTagsAndManualReplies() {
        val sample = listOf(
            """{"id":"open1","time":1700000000,"event":"open","topic":"secret"}""",
            """{"id":"msgA","time":1700000010,"event":"message","topic":"secret","title":"Sentry Alert",""" +
                """"tags":["car","warning","alarm"],"message":"Break-in detected","attachment":{"name":"sentry.jpg",""" +
                """"url":"https://ntfy.sh/file/msgA.jpg","size":84210}}""",
            """{"id":"ka1","time":1700000020,"event":"keepalive","topic":"secret"}""",
            """{"id":"snap1","time":1700000045,"event":"message","topic":"secret","title":"Live snapshot",""" +
                """"tags":["car","camera","manual","req_r_123","view_front","q_high"],"message":"ok"}""",
        ).joinToString("\n")

        val parsed = SentryNtfyClient.parseNdjson(sample)
        assertEquals(2, parsed.size)
        assertEquals("msgA", parsed[0].id)
        assertTrue(parsed[0].isAlarm)
        assertFalse(parsed[0].isManualReply)
        assertEquals("https://ntfy.sh/file/msgA.jpg", parsed[0].attachmentUrl)

        assertEquals("snap1", parsed[1].id)
        assertTrue(parsed[1].isManualReply)
        assertEquals("r_123", parsed[1].requestIdTag)
        assertEquals(SnapshotView.FRONT, parsed[1].viewTag)
        assertEquals(SnapshotQuality.HIGH, parsed[1].qualityTag)
    }

    @Test fun pruneOrphanPhotosKeepsReferencedAndFreshInFlightFilesAndDeletesStaleOrphans() {
        val dir = kotlin.io.path.createTempDirectory("sentry_prune_test").toFile()
        try {
            val nowMs = 1_760_000_000_000L
            val keptFile = java.io.File(dir, "snap_keep.jpg").apply {
                writeBytes(byteArrayOf(1, 2, 3))
                setLastModified(nowMs - 300_000L) // 5 min old, referenced
            }
            val freshInFlight = java.io.File(dir, "snap_inflight.jpg").apply {
                writeBytes(byteArrayOf(4, 5, 6))
                setLastModified(nowMs - 5_000L) // 5 s old, not yet in events
            }
            val staleOrphan = java.io.File(dir, "snap_old_orphan.jpg").apply {
                writeBytes(byteArrayOf(7, 8, 9))
                setLastModified(nowMs - 120_000L) // 2 min old, not referenced
            }

            val events = listOf(
                SentryNtfyEvent(
                    id = "keep",
                    timeSec = nowMs / 1000L,
                    title = "Live snapshot",
                    message = "ok",
                    localFileName = keptFile.name,
                ),
            )
            SentryNtfyStore.pruneOrphanPhotosIn(dir, events, nowMs)

            assertTrue("Referenced snapshot must remain on disk", keptFile.exists())
            assertTrue("Fresh in-flight download within 60 s grace window must not be pruned", freshInFlight.exists())
            assertFalse("Stale unreferenced orphan must be pruned", staleOrphan.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun photoZoomMathClampsPanAndTogglesDoubleTapScale() {
        // At 1x zoom, pan is always snapped to origin
        assertEquals(0f to 0f, SentryPhotoZoomMath.clampPan(150f, -200f, 1f, 1000f, 800f))

        // At 3x zoom on 1000x800 viewport: maxX = 1000*(3-1)/2 = 1000, maxY = 800*(3-1)/2 = 800
        assertEquals(1000f to -800f, SentryPhotoZoomMath.clampPan(2500f, -1500f, 3f, 1000f, 800f))
        assertEquals(120f to -90f, SentryPhotoZoomMath.clampPan(120f, -90f, 3f, 1000f, 800f))

        // Double-tap toggles 1x <-> 2.75x
        assertEquals(SentryPhotoZoomMath.DOUBLE_TAP_SCALE, SentryPhotoZoomMath.nextDoubleTapScale(1f), 0.001f)
        assertEquals(SentryPhotoZoomMath.MIN_SCALE, SentryPhotoZoomMath.nextDoubleTapScale(2.75f), 0.001f)
    }

    @Test fun sentryDeepLinkPreservesEventAcrossTabSwitchAndConsumesOnce() {
        SentryDeepLink.resetForTest()
        val tok = SentryDeepLink.postForTest("ev_42")
        val initial = SentryDeepLink.pending.value
        assertNotNull(initial)
        assertTrue(initial!!.openSecurityTab)
        assertEquals("ev_42", initial.eventId)

        // Switching to Tab.SECURITY clears openSecurityTab while keeping eventId for SentryNtfySection
        SentryDeepLink.markSecurityTabOpened(tok)
        val afterTab = SentryDeepLink.pending.value
        assertNotNull(afterTab)
        assertFalse(afterTab!!.openSecurityTab)
        assertEquals("ev_42", afterTab.eventId)

        // Wrong token is ignored; matching token clears pending state cleanly
        SentryDeepLink.consumeEvent(tok + 999L)
        assertNotNull(SentryDeepLink.pending.value)
        SentryDeepLink.consumeEvent(tok)
        assertNull(SentryDeepLink.pending.value)

        // Tab-only request (no eventId) clears immediately on markSecurityTabOpened
        val tok2 = SentryDeepLink.postForTest(null)
        SentryDeepLink.markSecurityTabOpened(tok2)
        assertNull(SentryDeepLink.pending.value)
    }

    @Test fun parsesNoPhotoAndDarkRecOffTagsAndRoundTripsIsNoPhotoDomJson() {
        val sample = """{"id":"evNoPhoto","time":1765000200,"event":"message","topic":"secret","title":"Sentry Alert",""" +
            """"tags":["car","warning","no_photo","dark_rec_off"],"message":"Motion detected (text-only)"}"""
        val parsed = SentryNtfyClient.parseNdjson(sample)
        assertEquals(1, parsed.size)
        assertTrue(parsed[0].isNoPhotoAlert)
        assertTrue(parsed[0].isDarkRecOff)
        assertNull(parsed[0].attachmentUrl)

        val ev = SentryNtfyEvent(
            id = parsed[0].id,
            timeSec = parsed[0].timeSec,
            title = parsed[0].title,
            message = parsed[0].message,
            isNoPhoto = parsed[0].isNoPhotoAlert,
        )
        val decoded = SentryNtfyStore.decodeEventsDom(SentryNtfyStore.encodeEventsDom(listOf(ev)))
        assertEquals(1, decoded.size)
        assertTrue(decoded[0].isNoPhoto)
        assertFalse(decoded[0].hasRemotePhoto)
    }

    @Test fun classifiesNetworkErrorsSeparatelyFromCarNoReplyTimeout() {
        // Explicit DNS / connection / SSL / early IO drop -> NetworkError (NEVER "Head unit asleep")
        val dnsErr = SentryNtfyClient.classifyStreamFailure(
            java.net.UnknownHostException("Unable to resolve host"),
            elapsedMs = 400L,
            maxWaitMs = 55_000L,
        )
        assertNotNull(dnsErr)

        val earlyIoDrop = SentryNtfyClient.classifyStreamFailure(
            java.net.SocketTimeoutException("Read timed out"),
            elapsedMs = 12_000L,
            maxWaitMs = 55_000L,
        )
        assertNotNull(earlyIoDrop)

        // Full 55 s stream timeout -> null networkError -> TimedOutCarNoReply
        val fullWait = SentryNtfyClient.classifyStreamFailure(
            java.io.InterruptedIOException("timeout"),
            elapsedMs = 54_800L,
            maxWaitMs = 55_000L,
        )
        assertNull(fullWait)

        assertTrue(
            SentryNtfyClient.toSnapshotReplyOutcome(
                SentryNtfyClient.StreamReplyResult(networkError = "Unable to resolve host"),
            ) is SentryNtfyClient.SnapshotReplyOutcome.NetworkError,
        )
        assertTrue(
            SentryNtfyClient.toSnapshotReplyOutcome(
                SentryNtfyClient.StreamReplyResult(rateLimited = true),
            ).let { it is SentryNtfyClient.SnapshotReplyOutcome.NetworkError && it.rateLimited },
        )
        assertEquals(
            SentryNtfyClient.SnapshotReplyOutcome.TimedOutCarNoReply,
            SentryNtfyClient.toSnapshotReplyOutcome(SentryNtfyClient.StreamReplyResult()),
        )
    }

    @Test fun resolveManualTimeoutStatusNeverClaimsAsleepWhenSentryKnownArmed() {
        val nowMs = 1_765_000_000_000L
        val armedStatus = com.openzeekr.app.carbridge.CarLiveStatus(
            carTsSec = nowMs / 1000L,
            receivedAtMs = nowMs - 60_000L,
            sentry = 2,
            screenOn = false,
            recording = true,
        )
        val resArmed = SentryNtfyWorker.resolveManualTimeoutStatus(
            liveStatus = armedStatus,
            view = SnapshotView.ALL,
            quality = SnapshotQuality.STANDARD,
            sentryArmedTimeoutMsg = "Car is armed but did not reply in time",
            nowMs = nowMs,
        )
        assertTrue(resArmed is ManualSnapshotStatus.Error)

        // When Sentry is off (0) or status is null -> TimeoutHeadUnitAsleep is allowed
        val disarmedStatus = armedStatus.copy(sentry = 0)
        val resDisarmed = SentryNtfyWorker.resolveManualTimeoutStatus(
            liveStatus = disarmedStatus,
            view = SnapshotView.ALL,
            quality = SnapshotQuality.STANDARD,
            sentryArmedTimeoutMsg = "Car is armed but did not reply in time",
            nowMs = nowMs,
        )
        assertTrue(resDisarmed is ManualSnapshotStatus.TimeoutHeadUnitAsleep)
    }

    @Test fun selectBatchRetryIdsRetriesAllFailedUpToFive() {
        val failed = listOf("e1", "e2", "e3", "e4", "e5", "e6", "e7", "e6")
        val selected = SentryNtfyWorker.selectBatchRetryIds(failed)
        // Retains the 5 latest unique IDs in chronological order
        assertEquals(listOf("e3", "e4", "e5", "e7", "e6"), selected)
    }
}

