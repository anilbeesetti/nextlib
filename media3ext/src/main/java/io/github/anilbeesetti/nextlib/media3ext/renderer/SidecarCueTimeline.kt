package io.github.anilbeesetti.nextlib.media3ext.renderer

import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.SubtitleExtractor
import androidx.media3.extractor.text.SubtitleParser
import java.util.function.Consumer

/** The complete cue list of one loaded sidecar, independent of the media period's sample cursor. */
@UnstableApi
internal class SidecarCueTimeline {
    @Volatile
    var cues: List<CuesWithTiming>? = null
        private set

    fun wrap(parser: SubtitleParser): SubtitleParser = object : SubtitleParser by parser {
        override fun parse(
            data: ByteArray,
            offset: Int,
            length: Int,
            outputOptions: SubtitleParser.OutputOptions,
            output: Consumer<CuesWithTiming>,
        ) {
            // SubtitleExtractor takes care of filtering its own output at the source seek point.
            val parsed = mutableListOf<CuesWithTiming>()
            parser.parse(data, offset, length, SubtitleParser.OutputOptions.allCues()) { parsed.add(it) }
            val snapshot = parsed.sortedBy { it.startTimeUs }
            cues = snapshot
            snapshot.forEach(output::accept)
        }

        override fun reset() {
            cues = null
            parser.reset()
        }
    }

    companion object {
        fun extractor(parser: SubtitleParser, format: Format): SubtitleExtractor {
            val timeline = SidecarCueTimeline()
            return SubtitleExtractor(timeline.wrap(parser), format.buildUpon().setCustomData(timeline).build())
        }
    }
}
