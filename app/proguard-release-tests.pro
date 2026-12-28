# Extra app rules, used only when building for device tests against the release build
# (`-Ptanuki.testBuildType=release`). The test APK does not package libraries that the app already
# has, so classes the tests or the androidx.test runner call directly must survive the app's R8 pass.
# Phone APKs are built without these rules.
-keep class kotlin.** { *; }
-keep class kotlinx.coroutines.** { *; }
-keep class androidx.tracing.** { *; }
-keep class androidx.concurrent.futures.** { *; }
-keep class com.google.common.util.concurrent.** { *; }
-keep class androidx.core.view.** { *; }
-keep class androidx.lifecycle.** { *; }
# Compose UI tests drive the app's own Compose runtime, UI, and Material classes.
-keep class androidx.compose.** { *; }
-keep class androidx.activity.** { *; }
