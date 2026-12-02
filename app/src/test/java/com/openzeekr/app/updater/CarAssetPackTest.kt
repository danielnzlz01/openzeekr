package com.openzeekr.app.updater

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class CarAssetPackTest {

    @Test
    fun safeResolveInside_blocksPathTraversal() {
        val base = createTempDir("oz-cars-base")
        try {
            assertNotNull(CarAssetPack.safeResolveInside(base, "hero3d/7x/manifest.json"))
            assertNull(CarAssetPack.safeResolveInside(base, "../outside.txt"))
            assertNull(CarAssetPack.safeResolveInside(base, "hero3d/../../etc/passwd"))
            assertNull(CarAssetPack.safeResolveInside(base, "hero3d\\7x\\manifest.json"))
            assertNull(CarAssetPack.safeResolveInside(base, ""))
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun extractCarsFromZip_extractsOnlyCarAssetsAndRejectsZipSlip() {
        val work = createTempDir("oz-cars-zip")
        try {
            val zipFile = File(work, "mock-openzeekr.apk")
            ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
                fun add(name: String, content: String) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(content.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                add("classes.dex", "dex-binary")
                add("AndroidManifest.xml", "manifest-binary")
                add("assets/cars/car_7x.webp", "webp-bytes")
                add("assets/cars/hero3d/7x/manifest.json", """{"canvas":[1000,600]}""")
                add("assets/cars/hero3d/7x/body_w.png", "png-bytes")
                add("assets/cars/hero3d/7gt/manifest.json", """{"canvas":[1000,600]}""")
                add("assets/cars/../../evil.txt", "should-not-escape")
            }

            val dest = File(work, "cars")
            val summary = CarAssetPack.extractCarsFromZip(zipFile, dest)
            assertEquals(4, summary.fileCount)
            assertEquals(listOf("7GT", "7X"), summary.models)
            assertTrue(File(dest, "car_7x.webp").isFile)
            assertTrue(File(dest, "hero3d/7x/manifest.json").isFile)
            assertTrue(File(dest, "hero3d/7x/body_w.png").isFile)
            assertFalse(File(dest, "classes.dex").exists())
            assertFalse(File(work, "evil.txt").exists())
        } finally {
            work.deleteRecursively()
        }
    }
}
