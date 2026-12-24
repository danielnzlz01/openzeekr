package com.openzeekr.app.updater

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class InAppUpdaterTest {

    @Test
    fun selectApkAsset_prefersReleaseApkAndPairsSha256() {
        val raw = """
            [
              {"name": "JarvisLauncher-dev-release.apk", "browser_download_url": "https://example.com/jarvis.apk", "size": 11000},
              {"name": "VoiceCompanion-Jarvis-dev-release.apk", "browser_download_url": "https://example.com/voice.apk", "size": 11000},
              {"name": "OpenZeekr-v0.3.1.2-wear.apk", "browser_download_url": "https://example.com/wear.apk", "size": 1000},
              {"name": "OpenZeekr-v0.3.1.2-debug.apk", "browser_download_url": "https://example.com/debug.apk", "size": 2000},
              {"name": "OpenZeekr-v0.3.1.2-release.apk", "browser_download_url": "https://example.com/release.apk", "size": 34567890},
              {"name": "OpenZeekr-v0.3.1.2-release.apk.sha256", "browser_download_url": "https://example.com/release.apk.sha256", "size": 96}
            ]
        """.trimIndent()
        val picked = InAppUpdater.selectApkAsset(Json.parseToJsonElement(raw).jsonArray)
        assertNotNull(picked)
        assertEquals("OpenZeekr-v0.3.1.2-release.apk", picked!!.name)
        assertEquals("https://example.com/release.apk", picked.downloadUrl)
        assertEquals(34567890L, picked.sizeBytes)
        assertEquals("https://example.com/release.apk.sha256", picked.sha256Url)
    }

    @Test
    fun selectApkAsset_returnsNullWhenOnlyWearOrNoApkPresent() {
        val raw = """
            [
              {"name": "OpenZeekr-wear.apk", "browser_download_url": "https://example.com/wear.apk", "size": 1000},
              {"name": "checksums.txt", "browser_download_url": "https://example.com/checksums.txt", "size": 100}
            ]
        """.trimIndent()
        assertNull(InAppUpdater.selectApkAsset(Json.parseToJsonElement(raw).jsonArray))
    }

    @Test
    fun parseSha256_extractsHexFromSha256sumOutput() {
        val digest = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90"
        assertEquals(digest, InAppUpdater.parseSha256("${digest.uppercase()}  OpenZeekr-v0.3.1.2-release.apk\n"))
        assertNull(InAppUpdater.parseSha256("not a checksum"))
        assertNull(InAppUpdater.parseSha256("deadbeef"))
    }

    @Test
    fun isValidApkMagic_checksZipHeaderBytes() {
        assertTrue(InAppUpdater.isValidApkMagic(byteArrayOf(0x50, 0x4B, 0x03, 0x04)))
        assertFalse(InAppUpdater.isValidApkMagic("<!DO".toByteArray()))
        assertFalse(InAppUpdater.isValidApkMagic(byteArrayOf(0x50, 0x4B)))
    }

    @Test
    fun computeSha256_matchesKnownDigest() {
        val tmp = File.createTempFile("oz-updater-test", ".bin")
        try {
            tmp.writeText("openzeekr")
            assertEquals(
                "f1cf048db450504a06d6c3e27a0ff8bc2bb7f2c9e7ec684f6002c6c3196c4c01".length,
                InAppUpdater.computeSha256(tmp).length,
            )
            val tmpHello = File.createTempFile("oz-updater-hello", ".bin")
            try {
                tmpHello.writeBytes("hello".toByteArray(Charsets.UTF_8))
                assertEquals(
                    "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824",
                    InAppUpdater.computeSha256(tmpHello),
                )
            } finally {
                tmpHello.delete()
            }
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun selectApkAsset_ignoresUnrelatedWearSha256Sidecar() {
        val raw = """
            [
              {"name": "OpenZeekr-v0.3.1.7-wear.apk", "browser_download_url": "https://example.com/wear.apk", "size": 1000},
              {"name": "OpenZeekr-v0.3.1.7-wear.apk.sha256", "browser_download_url": "https://example.com/wear.apk.sha256", "size": 96},
              {"name": "OpenZeekr-v0.3.1.7-release.apk", "browser_download_url": "https://example.com/release.apk", "size": 34567890}
            ]
        """.trimIndent()
        val picked = InAppUpdater.selectApkAsset(Json.parseToJsonElement(raw).jsonArray)
        assertNotNull(picked)
        assertEquals("OpenZeekr-v0.3.1.7-release.apk", picked!!.name)
        assertNull(picked.sha256Url)
    }
}
