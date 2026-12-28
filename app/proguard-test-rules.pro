# R8 rules for the device test APK when the tests run against the release build
# (`-Ptanuki.testBuildType=release`). They never change the app APK.

# androidx.test references annotation-only classes that are not packaged.
-dontwarn com.google.errorprone.annotations.**

# The runner finds tests and rules by reflection.
-keep class io.takasoft.tanukidownloader.** { *; }
-keep class androidx.test.** { *; }
-keep class org.junit.** { *; }
-keep class junit.** { *; }
