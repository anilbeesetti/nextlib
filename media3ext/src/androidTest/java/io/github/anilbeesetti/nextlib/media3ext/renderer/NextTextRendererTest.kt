package io.github.anilbeesetti.nextlib.media3ext.renderer

import androidx.media3.common.C
import androidx.media3.common.Flags
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.Clock
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ForwardingTrackOutput
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.CueEncoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@UnstableApi
class NextTextRendererTest {
    @Test fun delayChangeMakesAnExistingCueImmediatelyDueForRefresh() {
        Flags.enableFlag(Flags.FLAG_TEXT_RENDERER_DURATION_TO_PROGRESS)
        try {
            withRenderer(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE,
                Sample(2_000, 5_000, "long cue"), Sample(8_000, 2_000, "next cue")) {
                assertCues(4_000, "long cue")
                assertTrue(renderer.getDurationToProgressUs(OFFSET_US + 4_000_000, 0) > 0)
                renderer.syncOffsetMilliseconds = 3_000
                assertEquals(0L, renderer.getDurationToProgressUs(OFFSET_US + 4_000_000, 0))
                assertCues(4_000)
                renderer.setPlaybackSpeed(1.25f, 1.25f)
                renderer.syncSpeedMultiplier = 2f
                assertCues(4_000, "long cue")
                val progressOnSubtitleClockUs = renderer.delegate.getDurationToProgressUs(OFFSET_US + 2_000_000, 0)
                assertTrue(progressOnSubtitleClockUs > 0)
                assertEquals(progressOnSubtitleClockUs / 2, renderer.getDurationToProgressUs(OFFSET_US + 4_000_000, 0))
            }
        } finally {
            Flags.resetForTesting()
        }
    }

    @Test fun combinedDelayAndSpeedRespectCueBoundaries() = withRenderer(
        Format.CUE_REPLACEMENT_BEHAVIOR_MERGE,
        Sample(1_000, 2_000, "first"), Sample(4_000, 2_000, "second"),
    ) {
        renderer.syncSpeedMultiplier = 0.5f
        renderer.syncOffsetMilliseconds = 1_000
        assertCues(0)
        assertCues(2_998)
        assertCues(3_000, "first")
        assertCues(6_998, "first")
        assertCues(7_000)
        renderer.syncSpeedMultiplier = 1.5f
        renderer.syncOffsetMilliseconds = -500
        assertCues(8_000)
        renderer.syncSpeedMultiplier = 0.5f
        renderer.syncOffsetMilliseconds = -500
        assertCues(8_000, "second")
        renderer.syncOffsetMilliseconds = 2_500
        assertCues(8_000, "first")
        assertCues(10_498)
        assertCues(10_500, "second")
        assertCues(14_500)
    }

    @Test fun rewindRestoresOverlappingCuesAndLeavesEndedCuesCleared() = withRenderer(
        Format.CUE_REPLACEMENT_BEHAVIOR_MERGE,
        Sample(1_000, 6_000, "first"), Sample(2_000, 4_000, "overlap"),
        Sample(8_000, 4_000, "later"),
    ) {
        assertCues(9_000, "later")
        renderer.syncOffsetMilliseconds = 6_000
        assertCues(9_000, "first", "overlap")
        assertCues(12_000, "first")
        assertCues(13_000)
        assertCues(14_000, "later")
    }

    @Test fun rewindHonorsReplacementAndExplicitClear() = withRenderer(
        Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE,
        Sample(1_000, C.TIME_UNSET, "first"), Sample(4_000, C.TIME_UNSET, "replacement"),
        Sample(8_000, C.TIME_UNSET, null),
    ) {
        assertCues(6_000, "replacement")
        assertCues(9_000)
        renderer.syncSpeedMultiplier = 0.5f
        assertCues(9_000, "replacement")
        renderer.syncSpeedMultiplier = 0.25f
        assertCues(9_000, "first")
        renderer.syncSpeedMultiplier = 1f
        assertCues(9_000)
    }

    @Test fun streamReplacementDoesNotReplayPreviousTrack() = withRenderer(
        Format.CUE_REPLACEMENT_BEHAVIOR_MERGE,
        Sample(1_000, 8_000, "old track"),
    ) {
        assertCues(5_000, "old track")
        val newStream = CueStream(format, listOf(Sample(1_000, 8_000, "new track")))
        renderer.replaceStream(arrayOf(format), newStream, OFFSET_US + 5_000_000, OFFSET_US,
            MediaSource.MediaPeriodId(timeline.getUidOfPeriod(0)))
        assertSame(newStream, renderer.stream)
        assertCues(5_000, "new track")
        renderer.syncOffsetMilliseconds = 3_000
        assertCues(5_000, "new track")
    }

    @Test fun rewindAfterEndOfStreamRestoresCueAndCanEndAgain() = withRenderer(
        Format.CUE_REPLACEMENT_BEHAVIOR_MERGE,
        Sample(1_000, 2_000, "first"),
        signalEndOfStream = true,
    ) {
        renderer.setCurrentStreamFinal()
        assertCues(2_000, "first")
        assertCues(19_500)
        assertTrue(renderer.isEnded)
        renderer.syncOffsetMilliseconds = 17_500
        assertCues(19_500, "first")
        assertTrue(renderer.isCurrentStreamFinal)
        renderer.syncOffsetMilliseconds = 0
        assertCues(19_500)
        assertTrue(renderer.isEnded)
    }

    @Test fun replayHistoryEvictsOldSamplesAndSkipsOversizedPackets() {
        val format = Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES)
            .setCueReplacementBehavior(Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE).build()
        val mib = 1024 * 1024
        val source = CueStream(format, listOf(
            Sample(1_000, ByteArray(8 * mib)),
            Sample(2_000, ByteArray(8 * mib)),
            Sample(3_000, ByteArray(1)),
            Sample(4_000, ByteArray(16 * mib + 1)),
        ))
        val stream = ReplayableCueStream(source, format)
        val holder = FormatHolder()
        val buffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
        fun consume(expectedTimeUs: Long) {
            buffer.clear()
            assertEquals(C.RESULT_BUFFER_READ, stream.readData(holder, buffer, 0))
            assertEquals(expectedTimeUs, buffer.timeUs)
        }
        assertEquals(C.RESULT_FORMAT_READ, stream.readData(holder, buffer, 0))
        consume(1_000_000)
        consume(2_000_000)
        stream.seekTo(0)
        consume(1_000_000)
        consume(2_000_000)
        consume(3_000_000)
        stream.seekTo(0)
        consume(2_000_000)
        consume(3_000_000)
        consume(4_000_000)
        stream.seekTo(0)
        buffer.clear()
        assertEquals(C.RESULT_NOTHING_READ, stream.readData(holder, buffer, 0))
    }

    @Test fun archiveWaitsForUpstreamPrerollWithoutRepeatingItsCue() {
        val cue = Sample(1_000, 2_000, "one")
        val format = archivedSample(MimeTypes.APPLICATION_MEDIA3_CUES, cue).second
        val available = mutableListOf<Sample>()
        val stream = ReplayableCueStream(CueStream(format, available), format)
        stream.setRenderPosition(1_500_000)
        val holder = FormatHolder()
        val buffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
        assertEquals(C.RESULT_FORMAT_READ, stream.readData(holder, buffer, 0))
        assertEquals(C.RESULT_NOTHING_READ, stream.readData(holder, buffer, 0))
        available.add(cue)
        assertEquals(C.RESULT_BUFFER_READ, stream.readData(holder, buffer, 0))
        assertEquals(1_000_000L, buffer.timeUs)
        buffer.clear()
        assertEquals(C.RESULT_NOTHING_READ, stream.readData(holder, buffer, 0))
        available.add(Sample(4_000, 2_000, "later"))
        assertEquals(C.RESULT_BUFFER_READ, stream.readData(holder, buffer, 0))
        assertEquals(4_000_000L, buffer.timeUs)
    }

    @Test fun extractorSeekDoesNotReplayPgsDisplayAcrossAnUnreadClear() {
        val (archive, format) = archivedSample(MimeTypes.APPLICATION_PGS, Sample(1_000, byteArrayOf(42)))
        val track = format.customData as EmbeddedCueArchive.Track
        assertEquals(1, track.samplesBefore(Long.MAX_VALUE).size)
        archive.onExtractorSeek()
        assertTrue(track.samplesBefore(Long.MAX_VALUE).isEmpty())
    }

    @Test fun unselectedTracksCannotExhaustTheIndependentArchive() {
        val archive = EmbeddedCueArchive()
        lateinit var selectedFormat: Format
        val output = archive.wrap(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput = object : ForwardingTrackOutput(DiscardingTrackOutput()) {
                override fun format(format: Format) {
                    if (id == 2) selectedFormat = format
                }
            }
            override fun endTracks() = Unit
            override fun seekMap(seekMap: SeekMap) = Unit
        }, selectedTrackId = 2)
        val format = Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_PGS).build()
        val other = output.track(1, C.TRACK_TYPE_TEXT)
        other.format(format)
        val selected = output.track(2, C.TRACK_TYPE_TEXT)
        selected.format(format)

        val packet = byteArrayOf(42)
        selected.sampleData(ParsableByteArray(packet), packet.size)
        selected.sampleMetadata(1_000, C.BUFFER_FLAG_KEY_FRAME, packet.size, 0, null)
        repeat(4_096) { index ->
            other.sampleData(ParsableByteArray(packet), packet.size)
            other.sampleMetadata(index.toLong(), C.BUFFER_FLAG_KEY_FRAME, packet.size, 0, null)
        }

        assertSame(archive, archive.completeOrNull())
        val track = selectedFormat.customData as EmbeddedCueArchive.Track
        assertEquals(1_000L, track.samplesBefore(Long.MAX_VALUE).single().timeUs)
    }

    private fun archivedSample(mime: String, sample: Sample): Pair<EmbeddedCueArchive, Format> {
        lateinit var recordedFormat: Format
        val archive = EmbeddedCueArchive()
        val output = archive.wrap(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput = object : ForwardingTrackOutput(DiscardingTrackOutput()) {
                override fun format(format: Format) {
                    recordedFormat = format
                }
            }
            override fun endTracks() = Unit
            override fun seekMap(seekMap: SeekMap) = Unit
        })
        val track = output.track(0, C.TRACK_TYPE_TEXT)
        track.format(Format.Builder().setSampleMimeType(mime)
            .setCueReplacementBehavior(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE).build())
        track.sampleData(ParsableByteArray(sample.bytes), sample.bytes.size)
        track.sampleMetadata(sample.startMs * 1_000, C.BUFFER_FLAG_KEY_FRAME, sample.bytes.size, 0, null)
        return archive to recordedFormat
    }

    private fun withRenderer(
        behavior: Int,
        vararg samples: Sample,
        signalEndOfStream: Boolean = false,
        block: RendererFixture.() -> Unit,
    ) {
        val fixture = RendererFixture(behavior, samples.toList(), signalEndOfStream)
        try {
            fixture.block()
        } finally {
            fixture.renderer.stop()
            fixture.renderer.disable()
            fixture.renderer.release()
        }
    }

    private class RendererFixture(behavior: Int, samples: List<Sample>, signalEndOfStream: Boolean) {
        val format = Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES)
            .setCueReplacementBehavior(behavior).build()
        val timeline = SinglePeriodTimeline(20_000_000, true, false, false, null, MediaItem.EMPTY)
        private var visibleCues = emptyList<String>()
        val renderer = NextTextRenderer(object : TextOutput {
            override fun onCues(cueGroup: CueGroup) {
                visibleCues = cueGroup.cues.map { it.text.toString() }
            }
        }, null)

        init {
            val stream = CueStream(format, samples, signalEndOfStream)
            renderer.init(0, PlayerId.UNSET, Clock.DEFAULT)
            renderer.setTimeline(timeline)
            renderer.enable(RendererConfiguration.DEFAULT, arrayOf(format), stream, OFFSET_US,
                false, true, OFFSET_US, OFFSET_US, MediaSource.MediaPeriodId(timeline.getUidOfPeriod(0)))
            assertSame(stream, renderer.stream)
            renderer.start()
        }

        fun assertCues(positionMs: Long, vararg expected: String) {
            // Media3 reads one packet per render call.
            repeat(8) { renderer.render(OFFSET_US + positionMs * 1_000, 0) }
            assertEquals("Cues at video time ${positionMs}ms", expected.toList(), visibleCues)
        }
    }

    private data class Sample(val startMs: Long, val bytes: ByteArray) {
        constructor(startMs: Long, durationMs: Long, text: String?) : this(
            startMs,
            CueEncoder().encode(
                text?.let { listOf(Cue.Builder().setText(it).build()) }.orEmpty(),
                if (durationMs == C.TIME_UNSET) C.TIME_UNSET else durationMs * 1_000,
            ),
        )
    }

    private class CueStream(
        private val format: Format,
        private val samples: List<Sample>,
        private val signalEndOfStream: Boolean = false,
    ) : SampleStream {
        private var sentFormat = false
        private var index = 0

        override fun isReady() = true
        override fun maybeThrowError() = Unit
        override fun skipData(positionUs: Long) = 0

        override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
            if (!sentFormat || readFlags and SampleStream.FLAG_REQUIRE_FORMAT != 0) {
                holder.format = format
                sentFormat = true
                return C.RESULT_FORMAT_READ
            }
            val sample = samples.getOrNull(index)
            if (sample == null) {
                if (!signalEndOfStream) return C.RESULT_NOTHING_READ
                buffer.setFlags(C.BUFFER_FLAG_END_OF_STREAM)
                return C.RESULT_BUFFER_READ
            }
            buffer.timeUs = sample.startMs * 1_000
            buffer.setFlags(C.BUFFER_FLAG_KEY_FRAME)
            if (readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA == 0) {
                buffer.ensureSpaceForWrite(sample.bytes.size)
                checkNotNull(buffer.data).put(sample.bytes)
            }
            if (readFlags and SampleStream.FLAG_PEEK == 0) index++
            return C.RESULT_BUFFER_READ
        }
    }

    private companion object {
        const val OFFSET_US = 1_000_000_000_000L
    }
}
