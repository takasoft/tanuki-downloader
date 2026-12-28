# R8 rules for the release build. Libraries with their own consumer rules (AndroidX, Compose,
# WorkManager, coroutines) need nothing here.

# youtubedl-android ships no consumer rules. Its Kotlin wrappers locate the bundled Python, FFmpeg,
# and QuickJS files by name, unpack them, and map yt-dlp's JSON onto Jackson-annotated classes.
-keep class com.yausername.** { *; }

# It unpacks Python and FFmpeg with Apache Commons Compress, whose ExtraFieldUtils creates every zip
# extra-field class with Class.newInstance(). Without this, first launch fails with
# "class ... is not a concrete class" and nothing can download.
-keep class * implements org.apache.commons.compress.archivers.zip.ZipExtraField { <init>(); }

# Jackson data binding finds constructors, serializers, and optional JDK modules by reflection.
-keep class com.fasterxml.jackson.** { *; }
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-dontwarn com.fasterxml.jackson.databind.**
-dontwarn java.beans.**

# The app's own code is small. Keeping it unobfuscated gives readable crash logs and lets the device
# tests run against the release build (`-Ptanuki.testBuildType=release`).
-keep class io.takasoft.tanukidownloader.** { *; }
