package io.github.anilbeesetti.nextlib.media3ext.ffdecoder

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Timeline
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ClippingMediaSource
import androidx.media3.exoplayer.source.ForwardingTimeline
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.NextlibSidecarLoading
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.IndexSeekMap
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import io.github.anilbeesetti.nextlib.media3ext.renderer.SidecarCueTimeline
import androidx.media3.extractor.text.ssa.SsaParser
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.lang.reflect.Field

/**
 * Keeps native subtitle packets intact and retains Media3 parsing for all other formats.
 * Pass the same [dataSourceFactory] used by this factory so ASS sidecars share authentication,
 * caching and URI support. Call this after configuring the [DefaultMediaSourceFactory].
 */
@UnstableApi
fun DefaultMediaSourceFactory.withFfmpegSubtitles(dataSourceFactory: DataSource.Factory): MediaSource.Factory =
    withFfmpegSubtitles(dataSourceFactory, DefaultFactorySidecarSettings.parser(this))

/** Uses [subtitleParserFactory] for formats that are decoded by Media3. */
@UnstableApi
fun DefaultMediaSourceFactory.withFfmpegSubtitles(
    dataSourceFactory: DataSource.Factory,
    subtitleParserFactory: SubtitleParser.Factory,
): MediaSource.Factory = withFfmpegSubtitles(dataSourceFactory, subtitleParserFactory, null)

/** [transformAssSidecar] can normalize a complete external ASS script before it is read by libass. */
@UnstableApi
fun DefaultMediaSourceFactory.withFfmpegSubtitles(
    dataSourceFactory: DataSource.Factory,
    subtitleParserFactory: SubtitleParser.Factory,
    transformAssSidecar: ((ByteArray) -> ByteArray)?,
): MediaSource.Factory = SidecarMediaSourceFactory(
    this, dataSourceFactory, useNativeAss = true, subtitleParserFactory, transformAssSidecar,
).setSubtitleParserFactory(subtitleParserFactory)

/** Uses Media3 styling and gives supported sidecars an independently seekable cue timeline. */
@UnstableApi
fun DefaultMediaSourceFactory.withSeekableSubtitles(dataSourceFactory: DataSource.Factory): MediaSource.Factory =
    SidecarMediaSourceFactory(this, dataSourceFactory, useNativeAss = false, DefaultFactorySidecarSettings.parser(this))

@UnstableApi
internal fun usesNativeSubtitles(mime: String?): Boolean = when (mime) {
    MimeTypes.TEXT_SSA -> FfmpegLibrary.isAvailable()
    MimeTypes.APPLICATION_PGS, MimeTypes.APPLICATION_VOBSUB, MimeTypes.APPLICATION_DVBSUBS -> FfmpegLibrary.supportsFormat(mime)
    else -> false
}

@UnstableApi
private class SidecarMediaSourceFactory(
    val delegate: DefaultMediaSourceFactory,
    val dataSourceFactory: DataSource.Factory,
    val useNativeAss: Boolean,
    private var parsers: SubtitleParser.Factory,
    private val transformAssSidecar: ((ByteArray) -> ByteArray)? = null,
) : MediaSource.Factory by delegate {
    private var loadErrorPolicy = DefaultFactorySidecarSettings.loadErrorPolicy(delegate)

    override fun setDrmSessionManagerProvider(provider: DrmSessionManagerProvider): MediaSource.Factory = apply {
        delegate.setDrmSessionManagerProvider(provider)
    }

    override fun setLoadErrorHandlingPolicy(policy: LoadErrorHandlingPolicy): MediaSource.Factory = apply {
        loadErrorPolicy = policy
        delegate.setLoadErrorHandlingPolicy(policy)
    }

    override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory): MediaSource.Factory = apply {
        parsers = subtitleParserFactory
        delegate.setSubtitleParserFactory(if (useNativeAss) {
            object : SubtitleParser.Factory by subtitleParserFactory {
                override fun supportsFormat(format: Format): Boolean =
                    !usesNativeSubtitles(format.sampleMimeType) && subtitleParserFactory.supportsFormat(format)
            }
        } else {
            subtitleParserFactory
        })
    }

    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        val subtitles = mediaItem.localConfiguration?.subtitleConfigurations.orEmpty()
        val supported = subtitles.filter { subtitle ->
            isNativeAss(subtitle) || parsers.supportsFormat(subtitle.toFormat())
        }
        if (supported.isEmpty()) return delegate.createMediaSource(mediaItem)
        val primary = mediaItem.buildUpon().setSubtitleConfigurations(subtitles - supported.toSet())
            .setClippingConfiguration(MediaItem.ClippingConfiguration.UNSET).build()
        val sources = mutableListOf(delegate.createMediaSource(primary))
        for (subtitle in supported) {
            sources += createSidecarSource(
                subtitle, dataSourceFactory, isNativeAss(subtitle), loadErrorPolicy, parsers, transformAssSidecar,
            )
        }
        // Preserve the original sidecar configurations in the public player timeline.
        val merged = MergingMediaSource(*sources.toTypedArray())
        val source = if (mediaItem.clippingConfiguration == MediaItem.ClippingConfiguration.UNSET) merged else
            ClippingMediaSource.Builder(merged).setClippingConfiguration(mediaItem.clippingConfiguration).build()
        return source.withPublicMediaItem(mediaItem)
    }

    private fun isNativeAss(subtitle: MediaItem.SubtitleConfiguration): Boolean =
        useNativeAss && subtitle.mimeType == MimeTypes.TEXT_SSA && usesNativeSubtitles(subtitle.mimeType)
}

@UnstableApi
private object DefaultFactorySidecarSettings {
    // Media3 has setters but no getters for these settings. Preserve configurations
    // applied before wrapping, including in R8 builds (see consumer-rules.pro).
    private val parserField = findField("subtitleParserFactory")
    private val loadErrorPolicyField = findField("loadErrorHandlingPolicy")

    fun parser(factory: DefaultMediaSourceFactory): SubtitleParser.Factory =
        read(parserField, factory) as? SubtitleParser.Factory ?: DefaultSubtitleParserFactory()

    fun loadErrorPolicy(factory: DefaultMediaSourceFactory): LoadErrorHandlingPolicy? =
        read(loadErrorPolicyField, factory) as? LoadErrorHandlingPolicy

    private fun findField(name: String): Field? = try {
        DefaultMediaSourceFactory::class.java.getDeclaredField(name).apply { isAccessible = true }
    } catch (_: ReflectiveOperationException) {
        // On other Media3 versions callers can configure the returned wrapper directly.
        null
    } catch (_: SecurityException) {
        null
    }

    private fun read(field: Field?, factory: DefaultMediaSourceFactory): Any? = try {
        field?.get(factory)
    } catch (_: IllegalAccessException) {
        null
    }
}

@UnstableApi
private fun MediaItem.SubtitleConfiguration.toFormat(): Format =
    Format.Builder().setId(id).setSampleMimeType(mimeType).setLanguage(language)
        .setLabel(label).setSelectionFlags(selectionFlags).setRoleFlags(roleFlags)
        .setSubsampleOffsetUs(0).build()

@UnstableApi
internal fun createSidecarSource(
    subtitle: MediaItem.SubtitleConfiguration,
    dataSourceFactory: DataSource.Factory,
    useNativeAss: Boolean,
    loadErrorPolicy: LoadErrorHandlingPolicy? = null,
    parsers: SubtitleParser.Factory = DefaultSubtitleParserFactory(),
    transformAssSidecar: ((ByteArray) -> ByteArray)? = null,
): MediaSource {
    val format = subtitle.toFormat()
    val extractors = ExtractorsFactory {
        arrayOf(
            if (useNativeAss) AssFileExtractor(format, transformAssSidecar)
            else SidecarCueTimeline.extractor(parsers.create(format), format),
        )
    }
    val factory = ProgressiveMediaSource.Factory(dataSourceFactory, extractors)
    if (!useNativeAss) {
        val cueFormat = format.buildUpon()
            .setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES)
            .setCodecs(format.sampleMimeType)
            .setCueReplacementBehavior(parsers.getCueReplacementBehavior(format))
            .build()
        NextlibSidecarLoading.enable(factory, cueFormat)
    }
    loadErrorPolicy?.let { factory.setLoadErrorHandlingPolicy(it) }
    return factory.createMediaSource(MediaItem.fromUri(subtitle.uri))
}

/** One seekable sample containing the script; libass owns its event timeline. */
@UnstableApi
internal class AssFileExtractor(
    private val format: Format,
    private val transformScript: ((ByteArray) -> ByteArray)? = null,
) : Extractor {
    private lateinit var track: TrackOutput
    private lateinit var output: ExtractorOutput
    private val script = ByteArrayOutputStream()
    private val buffer = ByteArray(8192)
    override fun sniff(input: ExtractorInput) = true
    override fun init(output: ExtractorOutput) {
        this.output = output
        track = output.track(0, C.TRACK_TYPE_TEXT)
        track.format(format)
        output.endTracks()
        output.seekMap(IndexSeekMap(longArrayOf(0), longArrayOf(0), C.TIME_UNSET))
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        if (input.length > MAX_SCRIPT_BYTES) throw IOException("ASS script exceeds 16 MiB")
        val count = input.read(buffer, 0, minOf(buffer.size, MAX_SCRIPT_BYTES + 1 - script.size()))
        if (count == C.RESULT_END_OF_INPUT) {
            // Without an explicit duration ProgressiveMediaPeriod treats this single sample as
            // 10 ms long, and won't reload it when a subtitle track is re-enabled after that.
            // Reuse Media3 to read event times from the same script sent to libass.
            val original = script.toByteArray()
            val bytes = transformScript?.invoke(original) ?: original
            if (bytes.size > MAX_SCRIPT_BYTES) throw IOException("ASS script exceeds 16 MiB")
            val subtitle = SsaParser().parseToLegacySubtitle(bytes, 0, bytes.size)
            val duration = if (subtitle.eventTimeCount == 0) 0 else subtitle.getEventTime(subtitle.eventTimeCount - 1)
            output.seekMap(IndexSeekMap(longArrayOf(0), longArrayOf(0), duration))
            track.sampleData(ParsableByteArray(bytes), bytes.size)
            track.sampleMetadata(0, C.BUFFER_FLAG_KEY_FRAME, bytes.size, 0, null)
            return Extractor.RESULT_END_OF_INPUT
        }
        if (script.size() + count > MAX_SCRIPT_BYTES) throw IOException("ASS script exceeds 16 MiB")
        script.write(buffer, 0, count)
        return Extractor.RESULT_CONTINUE
    }

    override fun seek(position: Long, timeUs: Long) {
        script.reset()
    }
    override fun release() = Unit

    companion object { private const val MAX_SCRIPT_BYTES = 16 * 1024 * 1024 }
}

@UnstableApi
internal fun MediaSource.withPublicMediaItem(mediaItem: MediaItem): MediaSource {
    return object : WrappingMediaSource(this) {
            private var currentItem = mediaItem
            private var childTimeline: Timeline? = null
            override fun getMediaItem() = currentItem
            override fun canUpdateMediaItem(updated: MediaItem): Boolean =
                updated.localConfiguration == currentItem.localConfiguration &&
                    updated.clippingConfiguration == currentItem.clippingConfiguration &&
                    updated.liveConfiguration == currentItem.liveConfiguration

            override fun updateMediaItem(updated: MediaItem) {
                // Metadata-only updates must not recreate periods (NextPlayer updates track metadata).
                currentItem = updated
                childTimeline?.let { onChildSourceInfoRefreshed(it) }
            }

            override fun onChildSourceInfoRefreshed(timeline: Timeline) {
                childTimeline = timeline
                val item = currentItem
                refreshSourceInfo(object : ForwardingTimeline(timeline) {
                    override fun getWindow(index: Int, window: Timeline.Window, projectionUs: Long): Timeline.Window =
                        super.getWindow(index, window, projectionUs).apply { this.mediaItem = item }
                })
            }
        }
}
