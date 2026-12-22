package io.github.anilbeesetti.nextlib.media3ext.renderer

import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.text.SubtitleDecoderFactory
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.text.TextRenderer

@UnstableApi
class NextTextRenderer(
    output: TextOutput,
    outputLooper: Looper?,
    decoderFactory: SubtitleDecoderFactory = SubtitleDecoderFactory.DEFAULT,
    val delegate: TextRenderer = TextRenderer(output, outputLooper, decoderFactory)
): Renderer by delegate, OffsetRenderer() {

    internal var embeddedDataSources: DataSource.Factory? = null

    private var streamOffsetUs = 0L
    private var lastPositionUs = C.TIME_UNSET
    private var cueStream: ReplayableCueStream? = null
    private var timeline = Timeline.EMPTY
    private val period = Timeline.Period()
    private var periodId: MediaSource.MediaPeriodId? = null
    private var periodDurationUs = C.TIME_UNSET
    private var renderedDelayMs = 0L
    private var renderedSubtitleSpeed = 1f

    override fun setTimeline(timeline: Timeline) {
        this.timeline = timeline
        updatePeriodDuration()
        delegate.setTimeline(timeline)
    }

    private fun updatePeriodDuration() {
        val index = periodId?.let { timeline.getIndexOfPeriod(it.periodUid) } ?: C.INDEX_UNSET
        periodDurationUs = if (index == C.INDEX_UNSET) C.TIME_UNSET else timeline.getPeriod(index, period).durationUs
    }

    override fun getDurationToProgressUs(positionUs: Long, elapsedRealtimeUs: Long): Long {
        if (hasPendingTimingChange()) return 0
        val subtitlePositionUs = getOffsetAdjustedPositionUs(positionUs - streamOffsetUs) + streamOffsetUs
        val durationUs = delegate.getDurationToProgressUs(subtitlePositionUs, elapsedRealtimeUs)
        return (durationUs / renderedSubtitleSpeed.toDouble()).toLong()
    }

    private fun hasPendingTimingChange(): Boolean =
        renderedDelayMs != syncOffsetMilliseconds || renderedSubtitleSpeed != syncSpeedMultiplier

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        val timingChanged = hasPendingTimingChange()
        renderedDelayMs = syncOffsetMilliseconds
        renderedSubtitleSpeed = syncSpeedMultiplier
        val mediaPositionUs = positionUs - streamOffsetUs
        val stream = cueStream
        val archiveLoaded = stream?.updateArchive(embeddedDataSources,
            syncOffsetMilliseconds != 0L || syncSpeedMultiplier != 1f) == true
        if (stream?.hasIndependentTimeline == true && periodDurationUs != C.TIME_UNSET &&
            mediaPositionUs >= periodDurationUs
        ) {
            // Let Media3 see EOS at the video end even when the adjusted subtitle clock lags.
            if (stream.endSidecar()) {
                val streamWasFinal = delegate.isCurrentStreamFinal
                delegate.resetPosition(positionUs, true)
                if (streamWasFinal) delegate.setCurrentStreamFinal()
            }
            if (delegate.isCurrentStreamFinal) delegate.setFinalStreamEndPositionUs(positionUs)
            delegate.render(positionUs, elapsedRealtimeUs)
            return
        }
        val adjustedPositionUs = getOffsetAdjustedPositionUs(mediaPositionUs)
        val movedBackward = lastPositionUs != C.TIME_UNSET && adjustedPositionUs < lastPositionUs
        if (stream != null && (movedBackward || timingChanged || archiveLoaded)) {
            stream.seekTo(adjustedPositionUs)
            val streamWasFinal = delegate.isCurrentStreamFinal
            // This reset moves only the subtitle clock, so keep the real sample cursor.
            delegate.resetPosition(adjustedPositionUs + streamOffsetUs, true)
            if (streamWasFinal) delegate.setCurrentStreamFinal()
        }
        lastPositionUs = adjustedPositionUs
        stream?.setRenderPosition(adjustedPositionUs)
        delegate.render(adjustedPositionUs + streamOffsetUs, elapsedRealtimeUs)
    }

    // ExoPlayer compares the renderer's stream with the period's original stream.
    override fun getStream(): SampleStream? = cueStream?.source ?: delegate.stream

    override fun enable(configuration: RendererConfiguration, formats: Array<Format>, stream: SampleStream,
        positionUs: Long, joining: Boolean, mayRenderStartOfStream: Boolean, startPositionUs: Long,
        offsetUs: Long, mediaPeriodId: MediaSource.MediaPeriodId) {
        streamOffsetUs = offsetUs
        periodId = mediaPeriodId
        updatePeriodDuration()
        lastPositionUs = C.TIME_UNSET
        val rendererStream = wrapCueStream(stream, formats)
        delegate.enable(configuration, formats, rendererStream, positionUs, joining, mayRenderStartOfStream,
            startPositionUs, offsetUs, mediaPeriodId)
    }

    override fun replaceStream(formats: Array<Format>, stream: SampleStream,
        startPositionUs: Long, offsetUs: Long, mediaPeriodId: MediaSource.MediaPeriodId) {
        streamOffsetUs = offsetUs
        periodId = mediaPeriodId
        updatePeriodDuration()
        lastPositionUs = C.TIME_UNSET
        delegate.replaceStream(formats, wrapCueStream(stream, formats), startPositionUs, offsetUs, mediaPeriodId)
    }

    private fun wrapCueStream(stream: SampleStream, formats: Array<Format>): SampleStream {
        cueStream = if (formats.firstOrNull()?.sampleMimeType == MimeTypes.APPLICATION_MEDIA3_CUES) {
            ReplayableCueStream(stream, formats.first())
        } else {
            null
        }
        return cueStream ?: stream
    }

    override fun resetPosition(positionUs: Long, sampleStreamIsResetToKeyFrame: Boolean) {
        cueStream?.clear()
        lastPositionUs = C.TIME_UNSET
        delegate.resetPosition(positionUs, sampleStreamIsResetToKeyFrame)
    }

    override fun disable() {
        delegate.disable()
        periodId = null
        periodDurationUs = C.TIME_UNSET
        cueStream = null
        lastPositionUs = C.TIME_UNSET
    }

    override fun release() {
        delegate.release()
        cueStream = null
    }
}

/**
 * Extension property to get or set the subtitle delay (offset) in milliseconds.
 *
 * This property provides convenient access to the subtitle renderer's sync offset,
 * allowing you to shift subtitle timing forward or backward to synchronize with video.
 *
 * ## Behavior
 *
 * - **Positive values**: Delay subtitles (appear later than original timing)
 * - **Negative values**: Advance subtitles (appear earlier than original timing)
 * - **Zero**: No offset (default, subtitles use original timing)
 *
 * ## Usage Examples
 *
 * ```kotlin
 * // Subtitles appear 2 seconds too early - delay them
 * player.subtitleDelayMilliseconds = 2000L
 *
 * // Subtitles appear 1.5 seconds too late - advance them
 * player.subtitleDelayMilliseconds = -1500L
 *
 * // Reset to original timing
 * player.subtitleDelayMilliseconds = 0L
 *
 * // Check current delay
 * val currentDelay = player.subtitleDelayMilliseconds
 * ```
 *
 * ## How It Works
 *
 * When you set a delay of +2000ms:
 * - At video position 5 seconds, the renderer looks for subtitles at 3 seconds
 * - Subtitles meant for the 3-second mark appear at 5 seconds
 * - Result: All subtitles are delayed by 2 seconds
 *
 * ## Notes
 *
 * - Returns `0L` if no text renderer is available
 * - Setting a value has no effect if no text renderer is available
 * - Changes take effect immediately on the next render cycle
 * - This adjustment is independent of [subtitleSpeed]
 *
 * @see subtitleSpeed For correcting gradual timing drift
 * @see OffsetRenderer.syncOffsetMilliseconds The underlying property being accessed
 */
@get:UnstableApi
@set:UnstableApi
var ExoPlayer.subtitleDelayMilliseconds: Long
    get() {
        val textRenderer = getOffsetRenderer(C.TRACK_TYPE_TEXT) ?: return 0L
        return textRenderer.syncOffsetMilliseconds
    }
    set(value) {
        updateSubtitleTiming {
            val changed = syncOffsetMilliseconds != value
            syncOffsetMilliseconds = value
            changed
        }
    }

/**
 * Extension property to get or set the subtitle speed multiplier.
 *
 * This property provides convenient access to the subtitle renderer's sync speed multiplier,
 * allowing you to adjust how fast subtitles progress relative to video playback. This is
 * particularly useful for correcting gradual timing drift that accumulates over the duration
 * of a video.
 *
 * ## Behavior
 *
 * - **1.0**: Normal speed, no adjustment (default)
 * - **> 1.0**: Subtitles progress faster than video (catch up over time)
 * - **< 1.0**: Subtitles progress slower than video (fall behind over time)
 * - **Range**: Automatically clamped to [0.1, 10.0] by the underlying renderer
 *
 * ## Usage Examples
 *
 * ```kotlin
 * // Subtitles sync at start but are 10 seconds late by end of 60-min video
 * // Speed them up by ~0.3% to catch up gradually
 * player.subtitleSpeed = 1.003f
 *
 * // Subtitles sync at start but drift 5 seconds early by end
 * // Slow them down by 5%
 * player.subtitleSpeed = 0.95f
 *
 * // Reset to normal speed
 * player.subtitleSpeed = 1.0f
 *
 * // Check current speed
 * val currentSpeed = player.subtitleSpeed
 * ```
 *
 * ## How It Works
 *
 * When you set speed to 1.1 (10% faster):
 * - At video position 10 seconds, the renderer looks for subtitles at 11 seconds
 * - Subtitles meant for the 11-second mark appear at 10 seconds
 * - Over time, subtitles gradually catch up to correct drift
 *
 * ## Common Use Cases
 *
 * ### Framerate Mismatch
 * Subtitle files created for different framerates (23.976 fps vs 25 fps) will drift:
 * ```kotlin
 * // Subtitles for 23.976fps playing on 25fps video
 * player.subtitleSpeed = 25.0f / 23.976f  // ≈ 1.043
 * ```
 *
 * ### PAL Speedup
 * Content converted from 24fps to 25fps PAL:
 * ```kotlin
 * player.subtitleSpeed = 25.0f / 24.0f  // ≈ 1.042
 * ```
 *
 * ### Calculating Required Speed
 * If subtitles are X seconds off after Y minutes of video:
 * ```kotlin
 * val driftSeconds = 10.0  // 10 seconds off
 * val videoDurationSeconds = 3600.0  // 60 minutes
 * val requiredSpeed = 1.0f + (driftSeconds / videoDurationSeconds)
 * // If late: use positive, if early: use 1.0 - (drift/duration)
 * player.subtitleSpeed = requiredSpeed
 * ```
 *
 * ## Notes
 *
 * - Returns `1.0f` if no text renderer is available
 * - Setting a value has no effect if no text renderer is available
 * - Changes take effect immediately on the next render cycle
 * - This adjustment is independent of [subtitleDelayMilliseconds]
 * - Delay shifts the video position before the speed multiplier maps it to subtitle time
 *
 * ## Combining with Delay
 *
 * For complex synchronization issues, you can use both:
 * ```kotlin
 * // Subtitles start 2s early AND drift 5s more by the end
 * player.subtitleDelayMilliseconds = 2000L  // Fix initial offset
 * player.subtitleSpeed = 1.002f             // Fix gradual drift
 * ```
 *
 * @see subtitleDelayMilliseconds For fixed time offset adjustments
 * @see OffsetRenderer.syncSpeedMultiplier The underlying property being accessed
 */
@get:UnstableApi
@set:UnstableApi
var ExoPlayer.subtitleSpeed: Float
    get() {
        val textRenderer = getOffsetRenderer(C.TRACK_TYPE_TEXT) ?: return 1.0f
        return textRenderer.syncSpeedMultiplier
    }
    set(value) {
        updateSubtitleTiming {
            val previous = syncSpeedMultiplier
            syncSpeedMultiplier = value
            previous != syncSpeedMultiplier
        }
    }

@UnstableApi
private inline fun ExoPlayer.updateSubtitleTiming(update: OffsetRenderer.() -> Boolean) {
    var changed = false
    for (index in 0 until rendererCount) {
        if (getRendererType(index) != C.TRACK_TYPE_TEXT) continue
        val renderer = getRenderer(index) as? OffsetRenderer ?: continue
        changed = renderer.update() || changed
    }
    if (changed) {
        // Delivering a message on the playback looper schedules an immediate render pass.
        createMessage { _, _ -> }.send()
    }
}
