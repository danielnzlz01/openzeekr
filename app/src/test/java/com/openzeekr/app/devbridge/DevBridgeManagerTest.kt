package com.openzeekr.app.devbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DevBridgeManagerTest {

    @Test
    fun scrubSensitiveLineRedactsBearerTokensGithubPatsAndPasswords() {
        val raw = listOf(
            "12:00:01 D/http  Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.secretpayload",
            "12:00:02 D/dev   token=github_pat_11ABCDEF1234567890_xyz",
            "12:00:03 D/auth  \"accessToken\":\"abc123def456\" \"refreshToken\":\"rrr999\"",
            "12:00:04 D/sunshade  scheduled CLOSE skipped inside covered trusted area 'Casa Suiza'",
        )
        val scrubbed = DevBridgeManager.scrubSensitiveLines(raw)
        assertEquals(4, scrubbed.size)
        assertFalse(scrubbed[0].contains("secretpayload"))
        assertTrue(scrubbed[0].contains("<REDACTED>"))
        assertFalse(scrubbed[1].contains("github_pat_"))
        assertTrue(scrubbed[1].contains("<REDACTED_GH_TOKEN>"))
        assertFalse(scrubbed[2].contains("abc123def456"))
        assertFalse(scrubbed[2].contains("rrr999"))
        assertTrue(scrubbed[3].contains("Casa Suiza"))
    }

    @Test
    fun buildBundleRepoPathUsesUtcBundlesDirectory() {
        val path = DevBridgeManager.buildBundleRepoPath(1_734_672_000_000L)
        assertTrue(path.startsWith("bundles/"))
        assertTrue(path.endsWith("_bundle.json"))
    }

    @Test
    fun buildGithubPutBodyContainsMessageAndContent() {
        val body = DevBridgeManager.buildGithubPutBody("debug: test", "eyJ0ZXN0IjoxfQ==")
        assertTrue(body.contains("\"message\":\"debug: test\""))
        assertTrue(body.contains("\"content\":\"eyJ0ZXN0IjoxfQ==\""))
    }

    @Test
    fun offlinePendingBundleQueueSavesOrdersAndMapsRepoPath() {
        val dir = java.nio.file.Files.createTempDirectory("devbridge-queue-test").toFile()
        try {
            val f2 = DevBridgeManager.saveBundleLocallyInDir(
                dir,
                "bundles/20261224_120002_bundle.json",
                "{\"n\":2}".toByteArray(),
            )
            val f1 = DevBridgeManager.saveBundleLocallyInDir(
                dir,
                "bundles/20261224_120001_bundle.json",
                "{\"n\":1}".toByteArray(),
            )
            val list = DevBridgeManager.listPendingBundlesInDir(dir)
            assertEquals(2, list.size)
            assertEquals(f1.name, list[0].name)
            assertEquals(f2.name, list[1].name)
            assertEquals("bundles/20261224_120001_bundle.json", DevBridgeManager.repoPathForLocalFile(list[0].name))

            assertTrue(DevBridgeManager.scrubSensitiveLine("X-Radxa-Key: oz-radxa-hud-v3").contains("<REDACTED>"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
