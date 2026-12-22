package com.auri.camera.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class UpdatesTest {
    private val page = "https://github.com/HyzacXD/auri-android/releases/tag/v"
    private fun entry(code: Int, name: String, url: String = page + name) = """{"versionCode": $code, "versionName": "$name", "url": "$url"}"""
    private fun file(release: String, alpha: String) = """{"release": $release, "alpha": $alpha, "later": 1}"""

    @Test
    fun alphasAreOnlyForThoseWhoRunOne() {
        val text = file(entry(5, "1.0-beta1"), entry(9, "1.0-beta2-alpha3"))
        assertNull(Updates.newer(text, 5, "1.0-beta1"))
        assertEquals("1.0-beta2-alpha3", Updates.newer(text, 7, "1.0-beta2-alpha1")?.versionName)
        assertNull(Updates.newer(text, 9, "1.0-beta2-alpha3"))
    }

    @Test
    fun theFinishedVersionReplacesItsAlphas() {
        val text = file(entry(10, "1.0-beta2"), entry(9, "1.0-beta2-alpha3"))
        assertEquals("1.0-beta2", Updates.newer(text, 9, "1.0-beta2-alpha3")?.versionName)
        assertEquals("1.0-beta2", Updates.newer(text, 5, "1.0-beta1")?.versionName)
    }

    @Test
    fun nothingLeadsAwayFromTheRepository() {
        assertNull(Updates.newer(file(entry(10, "2", "https://example.com/auri.apk"), "null"), 5, "1"))
        assertNull(Updates.newer(file(entry(10, "2", "https://github.com/HyzacXD/auri-android-x/releases/"), "null"), 5, "1"))
    }

    @Test
    fun brokenFilesAreNoUpdate() {
        for (t in listOf("", "404: Not Found", "[]", "{}", """{"release": {"versionCode": "x"}}""")) assertNull(t, Updates.newer(t, 1, "1-alpha"))
    }

    @Test
    fun theFileInTheRepositoryIsReadable() {
        assertEquals(true, Updates.newer(File("../update.json").readText(), 1, "1-alpha") != null)
    }
}
