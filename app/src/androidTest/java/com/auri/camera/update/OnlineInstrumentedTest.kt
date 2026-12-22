package com.auri.camera.update

import android.content.pm.PackageManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** The app may go online for updates only; no library may use that for itself. */
@RunWith(AndroidJUnit4::class)
class OnlineInstrumentedTest {
    @Test
    fun noLibraryCanSendUsageStatistics() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val p = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SERVICES or PackageManager.GET_RECEIVERS)
        val senders = (p.services.orEmpty().map { it.name } + p.receivers.orEmpty().map { it.name }).filter { "datatransport" in it }
        assertEquals(emptyList<String>(), senders)
    }
}
