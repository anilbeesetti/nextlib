-keepclasseswithmembernames class * {
    native <methods>;
}
# JNI_OnLoad resolves these callbacks even when only the thumbnail retriever is used.
-keep class io.github.anilbeesetti.nextlib.mediainfo.MediaInfoBuilder {
    private void onError();
    private void onMediaInfoFound(java.lang.String, long);
    private void onVideoStreamFound(int, java.lang.String, java.lang.String, java.lang.String, int, long, double, int, int, int, long);
    private void onAudioStreamFound(int, java.lang.String, java.lang.String, java.lang.String, int, long, java.lang.String, int, int, java.lang.String);
    private void onSubtitleStreamFound(int, java.lang.String, java.lang.String, java.lang.String, int);
    private void onChapterFound(int, java.lang.String, long, long);
}
