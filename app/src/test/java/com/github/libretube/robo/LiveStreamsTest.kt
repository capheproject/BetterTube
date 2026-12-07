package com.github.libretube.robo

import androidx.test.core.app.ApplicationProvider
import com.github.libretube.util.LiveStreams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.PrivateContentException

// scheduled livestreams are recognised and explained instead of failing
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class LiveStreamsTest {
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test fun recognisesScheduledStreams() {
        val upcoming = ContentNotAvailableException("Got error LIVE_STREAM_OFFLINE: This live event will begin in 3 hours")
        assertTrue(LiveStreams.isUpcoming(upcoming))
        assertTrue(LiveStreams.isUpcoming(ContentNotAvailableException("Got error UNPLAYABLE: Premieres in 2 days")))
        assertFalse(LiveStreams.isUpcoming(PrivateContentException("This video is private")))
        assertFalse(LiveStreams.isUpcoming(ContentNotAvailableException("Video unavailable")))
        assertFalse(LiveStreams.isUpcoming(IllegalStateException("will begin")))
    }

    @Test fun explainsWhenItStarts() {
        val upcoming = ContentNotAvailableException("Got error LIVE_STREAM_OFFLINE: This live event will begin in 3 hours")
        assertEquals(
            "Scheduled: This live event will begin in 3 hours. It will play as soon as it goes live.",
            LiveStreams.upcomingMessage(context, upcoming)
        )
        assertEquals(
            "This stream hasn’t started yet. It will play as soon as it goes live.",
            LiveStreams.upcomingMessage(context, ContentNotAvailableException("LIVE_STREAM_OFFLINE"))
        )
    }
}
