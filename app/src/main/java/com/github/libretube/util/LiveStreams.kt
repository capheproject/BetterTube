package com.github.libretube.util

import android.content.Context
import com.github.libretube.R
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException

/**
 * Scheduled livestreams and premieres that haven't started yet: YouTube reports them as not
 * playable ("LIVE_STREAM_OFFLINE", e.g. "This live event will begin in 3 hours"), which used to
 * end up as an error. The player shows when it starts instead and keeps checking.
 */
object LiveStreams {
    /** How often to check whether a scheduled stream has started. */
    const val RECHECK_MS = 60_000L

    /** Stop checking after this long (the user can always open it again). */
    const val MAX_WAIT_MS = 3 * 60 * 60_000L

    private val UPCOMING_HINTS = listOf(
        "live_stream_offline", "will begin", "premiere", "scheduled", "starts in", "upcoming"
    )

    fun isUpcoming(error: Throwable): Boolean {
        if (error !is ContentNotAvailableException) return false
        val message = error.message.orEmpty().lowercase()
        return UPCOMING_HINTS.any { it in message }
    }

    /** "Scheduled: This live event will begin in 3 hours." (YouTube's own wording, if given). */
    fun upcomingMessage(context: Context, error: Throwable): String {
        val reason = error.message.orEmpty()
            .substringAfterLast(": ", missingDelimiterValue = "")
            .trim()
            .takeIf { it.isNotEmpty() && "live_stream_offline" !in it.lowercase() }
            ?.let { if (it.last() in ".!?") it else "$it." }
        return if (reason != null) context.getString(R.string.live_scheduled_reason, reason)
        else context.getString(R.string.live_scheduled)
    }
}
