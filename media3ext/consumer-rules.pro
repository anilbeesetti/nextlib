# This prevents the names of native methods from being obfuscated.
-keepclasseswithmembernames class * {
    native <methods>;
}
# Native code looks up this callback by name and JVM descriptor.
-keep,includedescriptorclasses class io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegAudioDecoder {
    private java.nio.ByteBuffer growOutputBuffer(androidx.media3.decoder.SimpleDecoderOutputBuffer, int);
}
-keep class androidx.media3.decoder.VideoDecoderOutputBuffer {
    *;
}
-keep class io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegVideoDecoderOutputBuffer {
    private void initFromFfmpeg(long, int, boolean, boolean);
}
-keepclassmembers class io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegProgressiveMediaExtractor {
    private int readInput(byte[], int);
    private long seekInput(long);
  private void onSample(int, long, long, int, byte[], byte[]);
    private void onTrack(int, java.lang.String, int, int, int, int, int, int, int, int, byte[], java.lang.String);
    private void onVideoFormat(int, int, float, int, int, int, int, int, byte[]);
    private void onTracksEnded(long, boolean);
    private void onFont(byte[]);
}
# Preserve existing factory settings when Nextlib takes over sidecar creation.
-keepclassmembers class androidx.media3.exoplayer.source.DefaultMediaSourceFactory {
    private androidx.media3.extractor.text.SubtitleParser$Factory subtitleParserFactory;
    private androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy loadErrorHandlingPolicy;
}
