package com.auri.camera

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class CrashReportInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Before
    @After
    fun clear() = CrashReport.clear(context)

    @Test
    fun aCrashIsKeptUntilItWasSeen() {
        assertNull(CrashReport.pending(context))
        CrashReport.write(context, "main", IllegalStateException("lens cap on"))
        val report = CrashReport.pending(context)!!
        assertTrue(report, "lens cap on" in report && "aCrashIsKeptUntilItWasSeen" in report && BuildConfig.VERSION_NAME in report)
        CrashReport.clear(context)
        assertNull(CrashReport.pending(context))
    }

    @Test
    fun theHandlerHandsOverToAndroid() {
        val before = Thread.getDefaultUncaughtExceptionHandler()
        try {
            var passedOn: Throwable? = null
            Thread.setDefaultUncaughtExceptionHandler { _, e -> passedOn = e }
            CrashReport.install(context)
            val error = RuntimeException("boom")
            Thread { throw error }.apply { start(); join() }
            assertEquals(error, passedOn)
            assertTrue("boom" in CrashReport.pending(context)!!)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
    }

    @Test
    fun longReportsStillFitIntoALink() {
        val link = CrashReport.issueLink("2026-12-23 · Auri\njava.lang.Error: ü & # ?\n" + "\tat a.b.c(D.kt:1)\n".repeat(2000))
        assertTrue("${link.length}", link.length in 3000..6000)
        val uri = Uri.parse(link)
        assertEquals("Report: java.lang.Error: ü & # ?", uri.getQueryParameter("title"))
        assertTrue(uri.getQueryParameter("body")!!.endsWith("\n```"))
    }
}
