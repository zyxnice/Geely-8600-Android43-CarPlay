package com.shilapi.xcertplay

import java.io.File
import java.util.concurrent.ExecutorService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The Host's on-vehicle comparison switch for wireless AAC feedback: a marker file, never consumed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class HostAudioFeedbackSwitchTest {
    private val host = Robolectric.buildActivity(CarPlayHostActivity::class.java).get()
    private val name = "audio-raw-head-feedback.enabled"
    private val internal = File(host.filesDir, name)
    private val external = File(host.getExternalFilesDir(null)!!, name)

    @After fun tearDown() {
        internal.delete(); external.delete()
        for (executor in listOf("teardownExecutor", "airPlayCommandExecutor"))
            (host.javaClass.getDeclaredField(executor).apply { isAccessible = true }.get(host) as ExecutorService).shutdownNow()
    }

    private fun audible() = host.javaClass.getDeclaredMethod("audibleAudioFeedback").apply { isAccessible = true }.invoke(host) as Boolean

    @Test fun theAudiblePositionIsReportedUnlessAMarkerAsksForTheRawHead() {
        assertTrue("default", audible())
        internal.writeText("")
        assertEquals(false, audible())
        assertEquals("the marker holds for every later session until it is removed", false, audible())
        assertTrue(internal.isFile)
        internal.delete()
        assertTrue(audible())
        external.parentFile!!.mkdirs(); external.writeText("")
        assertEquals("the app's external directory is reachable over ADB on this ROM", false, audible())
        external.delete()
        assertTrue(audible())
    }
}
