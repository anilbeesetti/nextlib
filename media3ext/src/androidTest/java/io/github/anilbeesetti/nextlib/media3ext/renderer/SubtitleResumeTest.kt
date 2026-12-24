package io.github.anilbeesetti.nextlib.media3ext.renderer

import android.net.Uri
import android.os.SystemClock
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import androidx.media3.common.Format
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.test.platform.app.InstrumentationRegistry
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegMediaSourceFactory
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegSubtitleExtractorsFactory
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.NextRenderersFactory
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.SubtitleRenderingMode
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.withFfmpegSubtitles
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.withSeekableSubtitles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@UnstableApi
class SubtitleResumeTest {
    @Test fun positiveDelayDuringPlaybackClearsCueBeforeItsOldEnd() = withPlayer {
        startAt(10_000)
        awaitCue(SECOND, 10_000)
        val outputs = LinkedBlockingQueue<Boolean>()
        onMain {
            addListener(object : Player.Listener {
                override fun onCues(cueGroup: androidx.media3.common.text.CueGroup) {
                    outputs.offer(cueGroup.cues.isEmpty())
                }
            })
            play()
        }
        SystemClock.sleep(150)
        onMain { subtitleDelayMilliseconds = 3_000 }
        assertEquals("Moving subtitle time into a gap must promptly clear the visible cue", true,
            outputs.poll(500, TimeUnit.MILLISECONDS))
    }

    @Test fun reducingLargeDelayWhilePausedJumpsDirectlyToTheCurrentSidecarCue() {
        val context = InstrumentationRegistry.getInstrumentation().context
        val subtitle = java.io.File.createTempFile("dense-cues", ".srt", context.cacheDir)
        try {
            subtitle.writeText(buildString {
                for (index in 0 until 96) {
                    val second = (index / 4).toString().padStart(2, '0')
                    val start = (index % 4 * 250).toString().padStart(3, '0')
                    val end = (index % 4 * 250 + 249).toString().padStart(3, '0')
                    appendLine(index + 1)
                    appendLine("00:00:$second,$start --> 00:00:$second,$end")
                    appendLine("Cue $index")
                    appendLine()
                }
            })
            withPlayer(subtitleUri = Uri.fromFile(subtitle)) {
                startAt(18_000)
                awaitCue("Cue 72", 18_000)
                onMain { subtitleDelayMilliseconds = 24_000 }
                awaitCue("", 18_000)
                onMain { subtitleDelayMilliseconds = 0 }
                awaitCue("Cue 72", 18_000, timeoutMs = 500)
            }
        } finally {
            subtitle.delete()
        }
    }

    @Test fun resumeWithSlowSpeed() = withPlayer {
        startAt(18_000, speed = 0.5f)
        awaitCue(SECOND, 18_000)
    }

    @Test fun resumeWithPositiveDelay() = withPlayer {
        startAt(18_000, delay = 9_000)
        awaitCue(SECOND, 18_000)
    }

    @Test fun lowerSpeedAfterResume() = withPlayer {
        startAt(18_000)
        awaitCue(FINAL, 18_000)
        onMain { subtitleSpeed = 0.5f }
        awaitCue(SECOND, 18_000)
    }

    @Test fun increaseDelayAfterResume() = withPlayer {
        startAt(18_000)
        awaitCue(FINAL, 18_000)
        onMain { subtitleDelayMilliseconds = 9_000 }
        awaitCue(SECOND, 18_000)
    }

    @Test fun seekWhileDelayIsActive() = withPlayer {
        startAt(20_000, delay = 9_000)
        awaitCue(SECOND, 20_000)
        onMain { seekTo(13_000) }
        awaitCue(FIRST, 13_000)
        onMain { seekTo(23_000) }
        awaitCue("", 23_000)
    }

    @Test fun coldEmbeddedSrtGetsEarlierCueWithoutMovingVideo() =
        withPlayer(embeddedFile = "cold-basic.srt.mkv") {
            startAt(144_000)
            awaitCue("", 144_000)
            onMain { subtitleDelayMilliseconds = 142_000 }
            awaitCue(FIRST, 144_000)
            onMain { subtitleDelayMilliseconds = 135_000 }
            awaitCue(SECOND, 144_000)
        }

    @Test fun coldEmbeddedPgsGetsEarlierBitmapWithoutMovingVideo() =
        withPlayer(embeddedFile = "cold-bitmap.sup.mkv") {
            startAt(144_000)
            awaitCue("", 144_000)
            onMain { subtitleDelayMilliseconds = 142_000 }
            awaitCue("bitmap", 144_000)
            onMain { subtitleDelayMilliseconds = 137_500 }
            awaitCue("", 144_000)
        }

    @Test fun embeddedSrtShowsEarlierCueWhenEnabledAfterSeek() = withPlayer(embeddedFile = "basic.srt.mkv") {
        setTextEnabled(false)
        startAt(0)
        awaitState(Player.STATE_READY)
        onMain { seekTo(18_000) }
        awaitCue("", 18_000)
        setTextEnabled(true)
        awaitCue(FINAL, 18_000)
        onMain { subtitleDelayMilliseconds = 16_000 }
        awaitCue(FIRST, 18_000)
        onMain { subtitleDelayMilliseconds = 9_000 }
        awaitCue(SECOND, 18_000, timeoutMs = 500)
        onMain { subtitleDelayMilliseconds = 0 }
        awaitCue(FINAL, 18_000, timeoutMs = 500)
    }

    @Test fun embeddedPgsShowsEarlierBitmapWhenEnabledAfterSeek() = withPlayer(embeddedFile = "bitmap.sup.mkv") {
        setTextEnabled(false)
        startAt(0)
        awaitState(Player.STATE_READY)
        onMain { seekTo(18_000) }
        awaitCue("", 18_000)
        setTextEnabled(true)
        onMain { subtitleDelayMilliseconds = 16_000 }
        awaitCue("bitmap", 18_000)
        onMain { subtitleDelayMilliseconds = 11_500 }
        awaitCue("", 18_000)
        onMain { subtitleDelayMilliseconds = 9_000 }
        awaitCue("bitmap", 18_000)
    }

    @Test fun ffmpegExtractionCanRewindSidecarAfterResume() = withPlayer(useFfmpegExtraction = true) {
        startAt(18_000)
        awaitCue(FINAL, 18_000)
        onMain { subtitleSpeed = 0.5f }
        awaitCue(SECOND, 18_000)
    }

    @Test fun missingUnselectedSidecarDoesNotBlockPlayback() = withPlayer(addMissingSidecar = true) {
        startAt(18_000, speed = 0.5f)
        awaitCue(SECOND, 18_000)
    }

    @Test fun resumeRestoresBothOverlappingWebVttCues() = withPlayer(useWebVtt = true) {
        startAt(18_000, speed = 0.25f)
        awaitCue("WebVTT green positioned\nbold & underlined, WebVTT overlapping cue", 18_000)
    }

    @Test fun delayedEmbeddedTextWithoutArchiveEndsWithVideo() = withPlayer(
        useFfmpegExtraction = true, embeddedFile = "basic.srt.mkv", clipEndMs = 3_000,
    ) {
        startAt(1_000, delay = 10_000)
        onMain { play() }
        awaitState(Player.STATE_ENDED)
        onMain { assertTrue(currentCues.cues.isEmpty()) }
    }

    @Test fun delayedEmbeddedPgsDoesNotBlockClippedItemTransition() = withPlayer(
        embeddedFile = "bitmap.sup.mkv", clipEndMs = 3_000,
    ) {
        startAt(1_000, delay = 1_000)
        onMain {
            addMediaItem(currentMediaItem!!)
            play()
        }
        awaitNextItem()
    }

    @Test fun slowSidecarDoesNotPreventClippedVideoFromEnding() = withPlayer(clipEndMs = 3_000) {
        startAt(1_000, speed = 0.5f, delay = 1_000)
        onMain { play() }
        awaitState(Player.STATE_ENDED)
        onMain { assertTrue(currentCues.cues.isEmpty()) }
    }

    @Test fun customSidecarParserStillSupportsTimingEdits() {
        for (useFfmpegExtraction in listOf(false, true)) {
            val parserCreated = AtomicBoolean()
            val parsers = DefaultSubtitleParserFactory()
            val custom = object : SubtitleParser.Factory by parsers {
                override fun create(format: Format): SubtitleParser {
                    parserCreated.set(true)
                    return parsers.create(format)
                }
            }
            withPlayer(useFfmpegExtraction = useFfmpegExtraction, sidecarParsers = custom) {
                startAt(18_000)
                awaitCue(FINAL, 18_000)
                assertTrue("Custom parser was not used (FFmpeg: $useFfmpegExtraction)", parserCreated.get())
                onMain { subtitleDelayMilliseconds = 9_000 }
                awaitCue(SECOND, 18_000)
            }
        }
    }

    @Test fun sidecarWrappersHonorParserConfiguredBeforeOrAfterWrapping() {
        for (useNativeAss in listOf(false, true)) {
            for (configureBefore in listOf(false, true)) {
                val parserCreated = AtomicBoolean()
                val parsers = DefaultSubtitleParserFactory()
                val custom = object : SubtitleParser.Factory by parsers {
                    override fun create(format: Format): SubtitleParser {
                        parserCreated.set(true)
                        return parsers.create(format)
                    }
                }
                withPlayer(configureSidecars = { factory, sources ->
                    if (configureBefore) factory.setSubtitleParserFactory(custom)
                    val wrapper = if (useNativeAss) factory.withFfmpegSubtitles(sources)
                        else factory.withSeekableSubtitles(sources)
                    if (!configureBefore) assertSame(wrapper, wrapper.setSubtitleParserFactory(custom))
                    wrapper
                }) {
                    startAt(2_000)
                    awaitCue(FIRST, 2_000)
                    assertTrue(parserCreated.get())
                }
            }
        }
    }

    @Test fun ffmpegSidecarsHonorRetryPolicyConfiguredBeforeOrAfterWrapping() {
        val missing = Uri.parse("asset:///subtitles/missing.srt")
        for (configureBefore in listOf(false, true)) {
            val retryDecisions = LinkedBlockingQueue<Uri>()
            val policy = object : DefaultLoadErrorHandlingPolicy() {
                override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
                    retryDecisions.offer(loadErrorInfo.loadEventInfo.dataSpec.uri)
                    return C.TIME_UNSET
                }
            }
            withPlayer(subtitleUri = missing, configureSidecars = { factory, sources ->
                if (configureBefore) factory.setLoadErrorHandlingPolicy(policy)
                val wrapper = factory.withFfmpegSubtitles(sources)
                if (!configureBefore) assertSame(wrapper, wrapper.setLoadErrorHandlingPolicy(policy))
                wrapper
            }) {
                startAt(2_000)
                assertEquals(missing, retryDecisions.poll(5, TimeUnit.SECONDS))
            }
        }
    }

    private fun withPlayer(
        useFfmpegExtraction: Boolean = false,
        clipEndMs: Long? = null,
        addMissingSidecar: Boolean = false,
        useWebVtt: Boolean = false,
        subtitleUri: Uri? = null,
        embeddedFile: String? = null,
        sidecarParsers: SubtitleParser.Factory? = null,
        configureSidecars: ((DefaultMediaSourceFactory, DataSource.Factory) -> MediaSource.Factory)? = null,
        test: PlaybackFixture.() -> Unit,
    ) {
        val fixture = PlaybackFixture(
            useFfmpegExtraction, clipEndMs, addMissingSidecar, useWebVtt, subtitleUri, embeddedFile, sidecarParsers,
            configureSidecars,
        )
        try {
            fixture.test()
        } finally {
            fixture.onMain { release() }
        }
    }

    private class PlaybackFixture(
        private val useFfmpegExtraction: Boolean,
        clipEndMs: Long?,
        addMissingSidecar: Boolean,
        useWebVtt: Boolean,
        subtitleUri: Uri?,
        embeddedFile: String?,
        private val sidecarParsers: SubtitleParser.Factory?,
        configureSidecars: ((DefaultMediaSourceFactory, DataSource.Factory) -> MediaSource.Factory)?,
    ) {
        private val instrumentation = InstrumentationRegistry.getInstrumentation()
        private val context = instrumentation.context
        private val dataSources = DefaultDataSource.Factory(context)
        private val item = MediaItem.Builder()
            .setUri(when {
                embeddedFile != null -> "asset:///subtitles/$embeddedFile"
                useFfmpegExtraction -> "asset:///subtitles/video.webm"
                else -> "asset:///subtitles/video.mp4"
            })
            .setSubtitleConfigurations(buildList {
                if (embeddedFile != null) return@buildList
                val file = if (useWebVtt) "styled.vtt" else "basic.srt"
                add(MediaItem.SubtitleConfiguration.Builder(subtitleUri ?: Uri.parse("asset:///subtitles/$file"))
                    .setMimeType(if (useWebVtt) MimeTypes.TEXT_VTT else MimeTypes.APPLICATION_SUBRIP)
                    .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                    .build())
                if (addMissingSidecar) {
                    add(MediaItem.SubtitleConfiguration.Builder(Uri.parse("asset:///subtitles/missing.srt"))
                        .setMimeType(MimeTypes.APPLICATION_SUBRIP)
                        .setLanguage("fr")
                        .build())
                }
            })
            .apply {
                if (clipEndMs != null) {
                    setClippingConfiguration(MediaItem.ClippingConfiguration.Builder().setEndPositionMs(clipEndMs).build())
                }
            }.build()
        private lateinit var player: ExoPlayer

        init {
            instrumentation.runOnMainSync {
                val defaultFactory = DefaultMediaSourceFactory(context, FfmpegSubtitleExtractorsFactory())
                    .setDataSourceFactory(dataSources)
                val sourceFactory = if (configureSidecars != null) {
                    configureSidecars(defaultFactory, dataSources)
                } else if (sidecarParsers != null) {
                    defaultFactory.withFfmpegSubtitles(dataSources, sidecarParsers)
                } else if (clipEndMs != null || embeddedFile?.endsWith("bitmap.sup.mkv") == true) {
                    defaultFactory.withFfmpegSubtitles(dataSources)
                } else {
                    defaultFactory.withSeekableSubtitles(dataSources)
                }
                player = ExoPlayer.Builder(context)
                    .setMediaSourceFactory(sourceFactory)
                    .setRenderersFactory(NextRenderersFactory(context))
                    .build()
            }
        }

        fun onMain(action: ExoPlayer.() -> Unit) = instrumentation.runOnMainSync { player.action() }

        fun setTextEnabled(enabled: Boolean) = onMain {
            trackSelectionParameters = trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !enabled)
                .build()
        }

        fun startAt(positionMs: Long, speed: Float = 1f, delay: Long = 0) = onMain {
            subtitleSpeed = speed
            subtitleDelayMilliseconds = delay
            if (useFfmpegExtraction) {
                setMediaSource(
                    FfmpegMediaSourceFactory(dataSources).createMediaSource(
                        item, SubtitleRenderingMode.MEDIA3, sidecarParsers ?: DefaultSubtitleParserFactory(),
                    ),
                    positionMs,
                )
            } else {
                setMediaItem(item, positionMs)
            }
            prepare()
        }

        fun awaitCue(expected: String, positionMs: Long, timeoutMs: Long = 5_000) {
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            var observed = ""
            var ready = false
            do {
                onMain {
                    playerError?.let { throw AssertionError("Playback failed", it) }
                    ready = playbackState == Player.STATE_READY
                    observed = currentCues.cues.joinToString { if (it.bitmap != null) "bitmap" else it.text.toString() }
                    if (ready) assertEquals("Video position", positionMs, currentPosition)
                }
                if (ready && observed.startsWith(expected) && (expected.isNotEmpty() || observed.isEmpty())) return
                SystemClock.sleep(25)
            } while (SystemClock.elapsedRealtime() < deadline)
            throw AssertionError("Expected '$expected' at video time ${positionMs}ms, got '$observed', ready=$ready")
        }

        fun awaitNextItem() {
            val deadline = SystemClock.elapsedRealtime() + 5_000
            while (SystemClock.elapsedRealtime() < deadline) {
                var index = 0
                onMain {
                    playerError?.let { throw AssertionError("Playback failed", it) }
                    index = currentMediaItemIndex
                }
                if (index == 1) return
                SystemClock.sleep(25)
            }
            throw AssertionError("Subtitle renderer blocked transition to the second item")
        }

        fun awaitState(expected: Int) {
            val deadline = SystemClock.elapsedRealtime() + 6_000
            var state: Int
            do {
                state = Player.STATE_IDLE
                onMain {
                    playerError?.let { throw AssertionError("Playback failed", it) }
                    state = playbackState
                }
                if (state == expected) return
                SystemClock.sleep(25)
            } while (SystemClock.elapsedRealtime() < deadline)
            assertEquals("Playback state", expected, state)
        }
    }

    private companion object {
        const val FIRST = "SRT bold"
        const val SECOND = "SRT second cue"
        const val FINAL = "SRT final cue"
    }
}
