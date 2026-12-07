package com.github.libretube.services

import com.github.libretube.util.LiveStreams

import androidx.media3.exoplayer.dash.DashMediaSource

import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.MediaItem.SubtitleConfiguration
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleExtractor
import com.github.libretube.R
import com.github.libretube.api.MediaServiceRepository
import com.github.libretube.api.SubscriptionHelper
import com.github.libretube.api.obj.Segment
import com.github.libretube.api.obj.Streams
import com.github.libretube.constants.IntentData
import com.github.libretube.db.DatabaseHelper
import com.github.libretube.extensions.TAG
import com.github.libretube.extensions.parcelable
import com.github.libretube.extensions.setMetadata
import com.github.libretube.extensions.toastFromMainDispatcher
import com.github.libretube.extensions.toastFromMainThread
import com.github.libretube.extensions.updateParameters
import com.github.libretube.helpers.PlayerHelper
import com.github.libretube.helpers.PlayerHelper.getSubtitleRoleFlags
import com.github.libretube.helpers.ProxyHelper
import com.github.libretube.parcelable.PlayerData
import com.github.libretube.player.SabrMediaSource
import com.github.libretube.player.manifest.SabrManifest
import com.github.libretube.repo.UserDataRepositoryHelper
import com.github.libretube.util.DeArrowUtil
import com.github.libretube.util.PlayingQueue
import com.github.libretube.util.YoutubeHlsPlaylistParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Loads the selected videos audio in background mode with a notification area.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
open class OnlinePlayerService : AbstractPlayerService() {
    override val isOfflinePlayer: Boolean = false

    // PlaylistId/ChannelId for autoplay
    private var playlistId: String? = null
    private var channelId: String? = null
    private var startTimestampSeconds: Long? = null

    /**
     * The response that gets when called the Api.
     */
    private var streams: Streams? = null

    private val scope = CoroutineScope(Dispatchers.Main)

    /*
    Current job that's loading a new video (the value is null if no video is loading at the moment).
     */
    private var fetchVideoInfoJob: Job? = null

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_ENDED -> {
                    if (!isTransitioning) playNextVideo(relatedStreams = streams?.relatedStreams)
                }

                Player.STATE_IDLE -> {
                    // a playback error also leaves the player idle: keep the service (and the
                    // position) alive so that playback can be recovered instead of closing it
                    if (exoPlayer?.playerError == null) onDestroy()
                }

                Player.STATE_BUFFERING -> {}
                Player.STATE_READY -> {
                    // save video to watch history when the video starts playing or is being resumed
                    // waiting for the player to be ready since the video can't be claimed to be watched
                    // while it did not yet start actually, but did buffer only so far
                    if (PlayerHelper.watchHistoryEnabled) {
                        val watchHistoryEntry = streams?.toStreamItem(videoId)
                            ?.toWatchHistoryEntry(exoPlayer?.currentPosition) ?: return

                        scope.launch(Dispatchers.IO) {
                            runCatching {
                                UserDataRepositoryHelper.userDataRepository.addToWatchHistory(watchHistoryEntry)
                            }
                        }
                    }
                }
            }
        }
    }

    override suspend fun onServiceCreated(args: Bundle) {
        val playerData = args.parcelable<PlayerData>(IntentData.playerData)
        if (playerData == null) {
            stopSelf()
            return
        }
        isAudioOnlyPlayer = args.getBoolean(IntentData.audioOnly)

        // get the intent arguments
        videoId = playerData.videoId!!
        playlistId = playerData.playlistId
        channelId = playerData.channelId
        startTimestampSeconds = playerData.timestamp

        if (!playerData.keepQueue) PlayingQueue.clear()

        exoPlayer?.addListener(playerListener)
        trackSelector?.updateParameters {
            setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, isAudioOnlyPlayer)
        }
    }

    override suspend fun startPlayback() {
        super.startPlayback()

        val timestampMs = startTimestampSeconds?.times(1000) ?: 0L
        startTimestampSeconds = null

        // stop any previous task for loading video info
        fetchVideoInfoJob?.cancelAndJoin()

        // start loading the video info while keeping a reference to the job
        // so that it can be canceled once a different video is loaded
        fetchVideoInfoJob = scope.launch {
            var waitedForStartMs = 0L
            while (true) {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        MediaServiceRepository.instance.getStreams(videoId).let {
                            DeArrowUtil.deArrowStreams(it, videoId)
                        }
                    }
                }
                val error = result.exceptionOrNull()
                if (error == null) {
                    streams = result.getOrNull()
                    break
                }
                Log.e(TAG(), error.stackTraceToString())
                // a scheduled livestream or premiere that hasn't started yet: say when it starts
                // and keep checking, so it plays as soon as it goes live
                if (LiveStreams.isUpcoming(error) && waitedForStartMs < LiveStreams.MAX_WAIT_MS) {
                    if (waitedForStartMs == 0L) {
                        toastFromMainDispatcher(LiveStreams.upcomingMessage(this@OnlinePlayerService, error))
                    }
                    delay(LiveStreams.RECHECK_MS)
                    waitedForStartMs += LiveStreams.RECHECK_MS
                    continue
                }
                toastFromMainDispatcher(error.localizedMessage.orEmpty())
                return@launch
            }
            if (streams == null) return@launch

            streams?.toStreamItem(videoId)?.let {
                // save the current stream to the queue
                PlayingQueue.updateCurrent(it)

                if (!PlayingQueue.hasNext()) {
                    PlayingQueue.updateQueue(it, playlistId, channelId)
                }

                // update feed item with newer information, e.g. more up-to-date views
                SubscriptionHelper.submitFeedItemChange(it.toFeedItem())
            }

            launch {
                val segments = getSponsorBlockSegments()
                withContext(Dispatchers.Main) { setSponsorBlockSegments(segments) }
            }

            withContext(Dispatchers.Main) {
                setStreamSource()
                configurePlayer(timestampMs)
            }
        }

        fetchVideoInfoJob?.join()
        fetchVideoInfoJob = null
    }

    private fun configurePlayer(seekToPositionMs: Long) {
        // seek to the previous position if available (a livestream starts at the live edge)
        if (streams?.isLive == true) {
            // nothing to restore
        } else if (seekToPositionMs != 0L) {
            exoPlayer?.seekTo(seekToPositionMs)
        } else if (watchPositionsEnabled) {
            scope.launch(Dispatchers.IO) {
                UserDataRepositoryHelper.userDataRepository.getFromWatchHistory(videoId)?.metadata?.positionMillis?.let {
                    if (!DatabaseHelper.isVideoWatched(it, streams?.duration)) {
                        withContext(Dispatchers.Main) { exoPlayer?.seekTo(it) }
                    }
                }
            }
        }

        exoPlayer?.apply {
            // automatically start playback when using the audio player
            playWhenReady = PlayerHelper.playAutomatically || isAudioOnlyPlayer
            prepare()
        }
    }

    private suspend fun getSponsorBlockSegments(): List<Segment> {
        return runCatching {
            MediaServiceRepository.instance.getSegments(
                videoId,
                sponsorBlockConfig.keys.toList(),
                listOf("skip", "mute", "full", "poi", "chapter")
            ).segments
        }.getOrElse { emptyList() }
    }

    /** Times of recent playback errors, to limit automatic retries. */
    private val recentErrorTimes = ArrayDeque<Long>()
    private var recoveryJob: Job? = null

    override fun onPlaybackError(error: PlaybackException): Boolean {
        val now = SystemClock.elapsedRealtime()
        while (recentErrorTimes.isNotEmpty() && now - recentErrorTimes.first() > ERROR_WINDOW_MS) {
            recentErrorTimes.removeFirst()
        }
        recentErrorTimes.addLast(now)
        if (recentErrorTimes.size > MAX_AUTO_RETRIES) return false

        Log.w(TAG(), "playback error (${error.errorCodeName}), retry ${recentErrorTimes.size}", error)
        recoverPlayback(delayMs = RETRY_DELAY_MS * recentErrorTimes.size)
        return true
    }

    override fun retryPlayback() {
        recentErrorTimes.clear()
        recoverPlayback(delayMs = 0)
    }

    /**
     * Reloads the current video at the position it stopped at. Stream URLs expire and SABR
     * sessions can break, so fresh stream info is fetched before playback is prepared again.
     */
    private fun recoverPlayback(delayMs: Long) {
        val failedVideoId = videoId
        val positionMs = exoPlayer?.currentPosition ?: 0L

        recoveryJob?.cancel()
        recoveryJob = scope.launch {
            delay(delayMs)
            val freshStreams = withContext(Dispatchers.IO) {
                runCatching {
                    MediaServiceRepository.instance.getStreams(failedVideoId).let {
                        DeArrowUtil.deArrowStreams(it, failedVideoId)
                    }
                }.getOrNull()
            }
            // the user moved on to another video in the meantime
            if (videoId != failedVideoId) return@launch
            if (freshStreams != null) streams = freshStreams

            setStreamSource()
            exoPlayer?.apply {
                // a livestream picks up at the live edge (an old position may have left the window)
                if (streams?.isLive == true) seekToDefaultPosition() else seekTo(positionMs)
                playWhenReady = true
                prepare()
            }
        }
    }

    override fun navigateVideo(videoId: String) {
        this.streams = null
        recoveryJob?.cancel()
        recentErrorTimes.clear()

        super.navigateVideo(videoId)
    }

    /**
     * Sets the [MediaItem] with the [streams] into the [exoPlayer]
     */
    private fun setStreamSource() {
        val streams = streams ?: return

        when {
            // LIVE: HLS first, then YouTube's live DASH manifest (SABR and the generated DASH
            // manifest don't support livestreams; before, a livestream without an HLS link failed)
            streams.isLive && (streams.hls != null || !streams.dash.isNullOrBlank()) -> {
                val mediaSource = if (streams.hls != null) {
                    HlsMediaSource.Factory(DefaultDataSource.Factory(this))
                        .setPlaylistParserFactory(YoutubeHlsPlaylistParser.Factory())
                        .createMediaSource(
                            createMediaItem(streams.hls.toUri(), MimeTypes.APPLICATION_M3U8, streams)
                        )
                } else {
                    DashMediaSource.Factory(DefaultDataSource.Factory(this))
                        .createMediaSource(
                            createMediaItem(streams.dash!!.toUri(), MimeTypes.APPLICATION_MPD, streams)
                        )
                }
                exoPlayer?.setMediaSource(mediaSource)
                return
            }
            // SABR
            // skip SABR for livestreams, as the player impl has no support for it
            !streams.isLive && streams.serverAbrStreamingUrl != null && streams.videoPlaybackUstreamerConfig != null -> {
                val sabrMediaSourceFactory = SabrMediaSource.Factory(
                    SabrManifest(videoId, streams)
                )
                val mediaItem = createMediaItem(
                    streams.serverAbrStreamingUrl.toUri(),
                    "application/vnd.yt-ump",
                    streams
                )
                val mediaSource = sabrMediaSourceFactory.createMediaSource(mediaItem)
                val mediaSources = listOf<MediaSource>(mediaSource) + streams.subtitles.map {
                    val format = Format.Builder()
                        .setSampleMimeType(it.mimeType)
                        .setLanguage(it.code)
                        .setRoleFlags(getSubtitleRoleFlags(it))
                        .build()
                    val subtitleParserFactory = DefaultSubtitleParserFactory()
                    val extractorsFactory = ExtractorsFactory {
                        arrayOf(
                            SubtitleExtractor(
                                subtitleParserFactory.create(format), format
                            )
                        )
                    }
                    val progressiveMediaSourceFactory = ProgressiveMediaSource.Factory(
                        DefaultDataSource.Factory(this), extractorsFactory
                    ).setLoadOnlySelectedTracks(true)
                    try {
                        // `enableLazyLoadingWithSingleTrack` is private
                        val method =
                            ProgressiveMediaSource.Factory::class.java.getDeclaredMethod(
                                "enableLazyLoadingWithSingleTrack",
                                Int::class.java,
                                Format::class.java
                            )
                        method.isAccessible = true
                        method.invoke(
                            progressiveMediaSourceFactory, SubtitleExtractor.TRACK_ID,
                            format
                                .buildUpon()
                                .setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES)
                                .setCodecs(format.sampleMimeType)
                                .setCueReplacementBehavior(
                                    subtitleParserFactory.getCueReplacementBehavior(
                                        format
                                    )
                                )
                                .build()
                        )
                    } catch (e: Exception) {
                        Log.w(
                            this::class.simpleName,
                            "failed to set subtitle lazy-loading: ${e.stackTrace}"
                        )
                    }
                    progressiveMediaSourceFactory.createMediaSource(MediaItem.fromUri(it.url!!))
                }.toList()

                exoPlayer?.setMediaSource(MergingMediaSource(*mediaSources.toTypedArray()))
                return
            }
            // DASH (livestreams are handled above)
            !streams.isLive && streams.videoStreams.any { it.url?.startsWith("sabr://") != true } -> {
                val dashUri = PlayerHelper.createDashSource(
                    streams.copy(videoStreams = streams.videoStreams.filter {
                        it.url?.startsWith("sabr://") != true
                    }),
                    this
                )

                val mediaItem = createMediaItem(dashUri, MimeTypes.APPLICATION_MPD, streams)
                exoPlayer?.setMediaItem(mediaItem)
            }
            // HLS as last fallback
            streams.hls != null -> {
                val hlsMediaSourceFactory = HlsMediaSource.Factory(DefaultDataSource.Factory(this))
                    .setPlaylistParserFactory(YoutubeHlsPlaylistParser.Factory())

                val mediaItem = createMediaItem(
                    streams.hls.toUri(),
                    MimeTypes.APPLICATION_M3U8,
                    streams
                )
                val mediaSource = hlsMediaSourceFactory.createMediaSource(mediaItem)

                exoPlayer?.setMediaSource(mediaSource)
                return
            }
            // NO STREAM FOUND
            else -> {
                toastFromMainThread(R.string.unknown_error)
                return
            }
        }
    }

    private fun getSubtitleConfigs(): List<SubtitleConfiguration> = streams?.subtitles?.map {
        val roleFlags = getSubtitleRoleFlags(it)
        SubtitleConfiguration.Builder(it.url!!.toUri())
            .setRoleFlags(roleFlags)
            .setLanguage(it.code)
            .setMimeType(it.mimeType).build()
    }.orEmpty()

    private fun createMediaItem(uri: Uri, mimeType: String, streams: Streams) =
        MediaItem.Builder()
            .setUri(uri)
            .setMimeType(mimeType)
            .setSubtitleConfigurations(getSubtitleConfigs())
            .setMetadata(streams, videoId)
            .build()

    companion object {
        private const val MAX_AUTO_RETRIES = 3
        private const val ERROR_WINDOW_MS = 2 * 60 * 1000L
        private const val RETRY_DELAY_MS = 1000L
    }
}
