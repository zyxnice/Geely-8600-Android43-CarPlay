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

/** The Host's on-vehicle comparison switch for the main video output policy: a marker file, never consumed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class HostVideoOutputSwitchTest {
    private val host = Robolectric.buildActivity(CarPlayHostActivity::class.java).get()
    private val name = "video-newest-output-only.enabled"
    private val internal = File(host.filesDir, name)
    private val external = File(host.getExternalFilesDir(null)!!, name)

    @After fun tearDown() {
        internal.delete(); external.delete()
        for (executor in listOf("teardownExecutor", "airPlayCommandExecutor"))
            (host.javaClass.getDeclaredField(executor).apply { isAccessible = true }.get(host) as ExecutorService).shutdownNow()
    }

    private fun paced() = host.javaClass.getDeclaredMethod("pacedVideoOutput").apply { isAccessible = true }.invoke(host) as Boolean

    @Test fun thePredecessorPolicyIsOnUnlessAMarkerAsksForTheNewestPictureOnly() {
        assertTrue("default", paced())
        internal.writeText("")
        assertEquals(false, paced())
        assertEquals("the marker holds for every later session until it is removed", false, paced())
        assertTrue(internal.isFile)
        internal.delete()
        assertTrue(paced())
        external.parentFile!!.mkdirs(); external.writeText("")
        assertEquals("the app's external directory is reachable over ADB on this ROM", false, paced())
        external.delete()
        assertTrue(paced())
        assertEquals("the audio switch is a different file", true,
            host.javaClass.getDeclaredMethod("audibleAudioFeedback").apply { isAccessible = true }.invoke(host))
    }
}
