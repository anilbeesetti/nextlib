package androidx.media3.exoplayer.source;

import androidx.media3.common.Format;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.text.SubtitleExtractor;

/** Uses Media3's single-track preparation path for Nextlib's subtitle extractor. */
@UnstableApi
public final class NextlibSidecarLoading {
    private NextlibSidecarLoading() {}

    public static void enable(ProgressiveMediaSource.Factory factory, Format trackFormat) {
        // DefaultMediaSourceFactory uses this package-private Media3 API for its own sidecars.
        factory.enableLazyLoadingWithSingleTrack(SubtitleExtractor.TRACK_ID, trackFormat)
                .setLoadOnlySelectedTracks(true);
    }
}
