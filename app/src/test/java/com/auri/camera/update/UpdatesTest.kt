package com.auri.camera.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class UpdatesTest {
    private val page = "https://github.com/HyzacXD/auri-android/releases/tag/v"
    private fun entry(code: Int, name: String, url: String = page + name) = """{"versionCode": $code, "versionName": "$name", "url": "$url"}"""
    private fun file(release: String, dev: String) = """{"release": $release, "dev": $dev, "later": 1}"""

    @Test
    fun mainOffersFinishedVersionsOnly() {
        val text = file(entry(5, "1.0.0"), entry(9, "1.1.0-beta1"))
        assertNull(Updates.newer(text, 5, UpdateChannel.MAIN))
        assertEquals("1.0.0", Updates.newer(text, 4, UpdateChannel.MAIN)?.versionName)
        assertEquals("1.1.0-beta1", Updates.newer(text, 5, UpdateChannel.DEV)?.versionName)
        assertNull(Updates.newer(text, 9, UpdateChannel.DEV))
    }

    @Test
    fun mainRefusesAnUnfinishedVersionInTheWrongPlace() {
        for (name in listOf("1.1.0-beta1", "1.1-alpha2", "1.1-rc1", "2.0 dev", "nightly"))
            assertNull(name, Updates.newer(file(entry(9, name), entry(9, name)), 5, UpdateChannel.MAIN))
        for (name in listOf("1.1.0", "1.1", "2")) assertEquals(name, Updates.newer(file(entry(9, name), "null"), 5, UpdateChannel.MAIN)?.versionName)
    }

    @Test
    fun theFinishedVersionReplacesItsBetas() {
        val text = file(entry(10, "1.1.0"), entry(9, "1.1.0-beta3"))
        for (c in UpdateChannel.entries) assertEquals("1.1.0", Updates.newer(text, 9, c)?.versionName)
    }

    @Test
    fun nothingLeadsAwayFromTheRepository() {
        assertNull(Updates.newer(file(entry(10, "2", "https://example.com/auri.apk"), "null"), 5, UpdateChannel.DEV))
        assertNull(Updates.newer(file(entry(10, "2", "https://github.com/HyzacXD/auri-android-x/releases/"), "null"), 5, UpdateChannel.DEV))
    }

    @Test
    fun brokenFilesAreNoUpdate() {
        for (t in listOf("", "404: Not Found", "[]", "{}", """{"release": {"versionCode": "x"}}""")) assertNull(t, Updates.newer(t, 1, UpdateChannel.DEV))
    }

    @Test
    fun theFileInTheRepositoryIsReadable() {
        assertEquals(true, Updates.newer(File("../update.json").readText(), 1, UpdateChannel.DEV) != null)
    }
}
