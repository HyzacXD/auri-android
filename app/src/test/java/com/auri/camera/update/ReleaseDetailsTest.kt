package com.auri.camera.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URL

class ReleaseDetailsTest {
    private val sum = "ab".repeat(32)
    private fun asset(name: String, url: String = "https://github.com/HyzacXD/auri-android/releases/download/v1/$name", digest: String = "\"sha256:$sum\"") =
        """{"name": "$name", "size": 5, "digest": $digest, "browser_download_url": "$url", "id": 1}"""

    private fun page(vararg assets: String) = """{"body": "Hi\r\n\r\n## New", "id": 3, "assets": [${assets.joinToString()}]}"""

    @Test
    fun everyKindOfPhoneGetsItsFile() {
        val both = page(asset("Auri-1-snapdragon.apk"), asset("notes.txt"), asset("Auri-1.apk"))
        assertTrue(ReleaseDetails.parse(both, false)!!.apk!!.url.endsWith("/Auri-1.apk"))
        assertTrue(ReleaseDetails.parse(both, true)!!.apk!!.url.endsWith("/Auri-1-snapdragon.apk"))
        assertNull("the universal file would lose Qualcomm's library", ReleaseDetails.parse(page(asset("Auri-1.apk")), true)!!.apk)
        assertEquals(ReleaseApk("https://github.com/HyzacXD/auri-android/releases/download/v1/Auri-1.apk", 5, sum), ReleaseDetails.parse(both, false)!!.apk)
    }

    @Test
    fun strangeAnswersAreRefused() {
        assertNull(ReleaseDetails.parse("nonsense", false))
        assertNull(ReleaseDetails.parse(page(asset("Auri-1.apk", "https://example.com/Auri-1.apk")), false)!!.apk)
        assertNull(ReleaseDetails.parse(page(asset("Auri-1.apk", digest = "null")), false)!!.apk!!.sha256)
        assertEquals("", ReleaseDetails.parse("""{"body": null}""", false)!!.notes)
        for (u in listOf("https://github.com/x", "https://release-assets.githubusercontent.com/x", "https://api.github.com/x")) assertTrue(u, Updates.allowed(URL(u)))
        for (u in listOf("http://github.com/x", "https://evilgithubusercontent.com/x", "https://github.com.example.com/x")) assertFalse(u, Updates.allowed(URL(u)))
    }

    @Test
    fun notesAreReadable() {
        val lines = NoteLine.parse("Test for **Dev**.\r\n\r\n## New\n- **Night** is `better`, see [here](https://x)\n")
        assertEquals(listOf(NoteLine.Kind.TEXT, NoteLine.Kind.HEADING, NoteLine.Kind.BULLET), lines.map { it.kind })
        assertEquals(listOf("Test for " to false, "Dev" to true, "." to false), lines[0].parts)
        assertEquals(listOf("Night" to true, " is better, see here" to false), lines[2].parts)
    }
}
