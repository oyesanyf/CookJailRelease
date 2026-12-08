# Keep Jsoup and OkHttp reflection internals intact for release builds
-keeppackagenames org.jsoup.nodes
-keep class org.jsoup.** { *; }
-dontwarn org.jsoup.**

-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Keep Kotlin coroutines metadata
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-keepclassmembers class kotlinx.coroutines.** {
    volatile <fields>;
}

# Keep WorkManager worker constructor
-keep class org.chicago.cookjailrelease.worker.** { *; }
