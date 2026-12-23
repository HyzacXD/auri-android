package com.auri.camera.update

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.auri.camera.BuildConfig
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/** The "new version" is the installed app's own file. */
@RunWith(AndroidJUnit4::class)
class UpdaterInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val own = File(context.applicationInfo.sourceDir)
    private val same = Release(BuildConfig.VERSION_CODE, "test", "")
    private val sum by lazy {
        val d = MessageDigest.getInstance("SHA-256")
        own.inputStream().use { s -> val b = ByteArray(65536); while (true) { val n = s.read(b); if (n < 0) break; d.update(b, 0, n) } }
        d.digest().joinToString("") { "%02x".format(it) }
    }

    @Before
    @After
    fun clean() = runBlocking { Updater.clear(context).join() }

    private fun load(release: Release = same, size: Long = own.length(), sha: String? = sum, open: () -> InputStream = own::inputStream): UpdateState = runBlocking {
        Updater.load(context, release, ReleaseApk("", size, sha), open)
        withTimeout(120_000) { Updater.state.first { it is UpdateState.Ready || it is UpdateState.Failed } }
    }

    private fun files() = Updater.folder(context).listFiles().orEmpty().map { it.name }

    @Test
    fun aGenuineFileReachesTheInstaller() {
        val ready = load() as UpdateState.Ready
        assertTrue(ready.fresh)
        assertEquals(own.length(), Updater.leftover.value)
        val intent = Updater.installer(context, ready.file)
        assertEquals(own.length(), context.contentResolver.openFileDescriptor(intent.data!!, "r")!!.use { it.statSize })
        assertNotNull("somebody opens it", context.packageManager.resolveActivity(intent, 0))
        // After the update the app starts again
        Updater.tidy(context)
        assertEquals(emptyList<String>(), files())
        assertEquals(0L, Updater.leftover.value)
    }

    @Test
    fun wrongFilesAreRefusedAndRemoved() {
        assertTrue("cut off", load(size = own.length() + 1) is UpdateState.Failed)
        assertTrue("too long", load(size = own.length() - 1) is UpdateState.Failed)
        assertTrue("other content", load(sha = "00".repeat(32)) is UpdateState.Failed)
        assertTrue("another version", load(same.copy(versionCode = same.versionCode + 1)) is UpdateState.Failed)
        val test = File(InstrumentationRegistry.getInstrumentation().context.applicationInfo.sourceDir)
        assertTrue("another app", load(size = test.length(), sha = null, open = test::inputStream) is UpdateState.Failed)
        assertTrue("not an app", load(size = 5, sha = null, open = { "hello".byteInputStream() }) is UpdateState.Failed)
        assertEquals(emptyList<String>(), files())
    }

    @Test
    fun cancellingLeavesNothing() = runBlocking {
        val endless = object : InputStream() {
            override fun read() = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int { Thread.sleep(5); return len }
        }
        Updater.load(context, same, ReleaseApk("", 1_000_000_000, null)) { endless }
        withTimeout(20_000) { Updater.state.first { it is UpdateState.Loading && it.done > 0 } }
        Updater.clear(context).join()
        assertEquals(UpdateState.Idle, Updater.state.value)
        assertEquals(emptyList<String>(), files())
    }

    @Test
    fun onlyAWaitingUpdateSurvivesTheStart() {
        val dir = Updater.folder(context).apply { mkdirs() }
        for (n in listOf("auri.part", "auri-5.apk", "auri-9.apk", "auri-12.apk", "auri-13.apk")) File(dir, n).writeText("x")
        File(dir, "auri-13.apk").setLastModified(System.currentTimeMillis() - 4L * 24 * 3600 * 1000)
        Updater.tidy(context, installed = 9)
        assertEquals(listOf("auri-12.apk"), files())
        assertEquals(1L, Updater.leftover.value)
    }
}
