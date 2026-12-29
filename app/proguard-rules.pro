# Keep Kotlin metadata, reflection, and serialization runtime
-keepattributes Signature,*Annotation*,EnclosingMethod,InnerClasses,Exceptions,SourceFile,LineNumberTable
-keep class kotlin.** { *; }
-keep class kotlin.jvm.internal.** { *; }
-keep class kotlin.Metadata { *; }
-keepclassmembers class * {
    @kotlinx.serialization.Serializable <fields>;
}
-keepclassmembers class * {
    @com.fasterxml.jackson.annotation.JsonProperty <fields>;
    @com.fasterxml.jackson.annotation.JsonProperty <methods>;
}

# Keep entire CloudStream plugin host contract & dynamic extension APIs intact for .cs3 runtime DEX loading
-keep class com.lagradost.** { *; }
-keep interface com.lagradost.** { *; }
-keep enum com.lagradost.** { *; }
-keep class com.lagradost.cloudstream3.** { *; }
-keep class com.fasterxml.jackson.** { *; }
-keep class com.nicehttp.** { *; }
-keep class org.jsoup.** { *; }
-keep class org.mozilla.javascript.** { *; }
-keep class org.schabi.newpipe.** { *; }
-keep class com.google.gson.** { *; }
-keep class okhttp3.** { *; }
-keep class okio.** { *; }
-keep class me.xdrop.fuzzywuzzy.** { *; }
-keep class kotlin.coroutines.** { *; }
-keep class kotlinx.coroutines.** { *; }

# Keep Kinomi app/provider/player entrypoints and JNI callbacks
-keep class wot.kinomi.** { *; }
-keep class is.xyz.mpv.** { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
-keepclassmembers class wot.kinomi.player.ffmpeg.FfmpegRemuxer$ProgressCallback {
    public *;
}
-keep class com.frostwire.jlibtorrent.** { *; }

-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn javax.annotation.**
-dontwarn java.lang.invoke.**
-dontwarn sun.misc.Unsafe

-keep class kotlin.jvm.functions.** { *; }
-keep class com.fasterxml.jackson.module.kotlin.** { *; }
-keep class android.webkit.** { *; }
-dontwarn java.beans.**
-dontwarn javax.script.**
-dontwarn jdk.dynalink.**
