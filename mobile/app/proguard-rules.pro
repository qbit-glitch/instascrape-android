# Keep manifest entry points.
-keep class com.instaloader.mobile.InstaScrapeApp { *; }
-keep class com.instaloader.mobile.MainActivity { *; }
-keep class com.instaloader.mobile.service.ScrapeService { *; }

# Keep serializer/runtime libraries that are used through generated adapters.
-keepclassmembers class kotlinx.serialization.** { *; }
-keep class org.tukaani.xz.** { *; }
-keep class org.apache.commons.compress.** { *; }

# commons-compress references optional codecs and pack200 helpers that are not
# used by our tar.xz extractor path.
-dontwarn com.github.luben.zstd.**
-dontwarn org.brotli.dec.**
-dontwarn org.objectweb.asm.**
