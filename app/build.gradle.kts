import com.android.build.api.artifact.SingleArtifact
import io.takasoft.packaging.CheckFfmpegTask
import io.takasoft.packaging.TrimFfmpegTask
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val youtubedlAndroid = "0.18.1"

/**
 * The current time in whole seconds. As a value source it is read again at the start of every build,
 * so a saved configuration cache entry with an older time is never reused.
 */
abstract class BuildTimeSource : ValueSource<Long, ValueSourceParameters.None> {
    override fun obtain(): Long = Instant.now().epochSecond
}

/**
 * The release gate repeats the time of its last test build with `-Ptanuki.testBuildTime=<seconds>` when only the
 * device tests changed. A new time would be a new version, and Gradle would build the whole app again for it.
 * Every other build must get its own time, so this accepts nothing but the gate's own two tasks.
 */
fun repeatedTestBuildTime(now: Long): Long? {
    val value = providers.gradleProperty("tanuki.testBuildTime").orNull ?: return null
    val type = providers.gradleProperty("tanuki.testBuildType").orNull?.replaceFirstChar(Char::uppercase)
    val onlyDeviceTests = type in setOf("Debug", "Release") && !providers.gradleProperty("tanuki.release").isPresent &&
        gradle.startParameter.taskNames.toSet() == setOf("assemble$type", "assemble${type}AndroidTest")
    val time = value.toLongOrNull()
    if (!onlyDeviceTests || time == null || time > now) {
        throw GradleException("tanuki.testBuildTime is only for the release gate's device test builds. Build without it.")
    }
    return time
}

// Read once, so the version name, version code, and APK names of both ABIs always agree.
val buildTime: Instant = Instant.ofEpochSecond(
    providers.of(BuildTimeSource::class) {}.get().let { now -> repeatedTestBuildTime(now) ?: now })
fun utc(pattern: String): String =
    DateTimeFormatter.ofPattern(pattern, Locale.ROOT).withZone(ZoneOffset.UTC).format(buildTime)

/**
 * The version is the UTC build time, so nobody has to pick or raise a number. Release builds, made
 * with `-Ptanuki.release=true`, are named like `2026.12.28-0640`. Every other build is named like
 * `20261228T064012Z`, so a test APK can't be mistaken for a release.
 */
val appVersion = if (providers.gradleProperty("tanuki.release").orNull == "true") utc("uuuu.MM.dd-HHmm")
    else utc("uuuuMMdd'T'HHmmss'Z'")
val versionEpoch: Instant = Instant.parse("2020-01-01T00:00:00Z")

base {
    archivesName.set("tanuki-downloader-$appVersion")
}

/**
 * Optional release signing, read from environment variables first and then from a properties file
 * outside the repository (`tanuki-downloader.properties` in the project folder unless
 * TANUKI_SIGNING_PROPERTIES names another file, and that name is ignored by Git). A relative
 * `storeFile` is resolved next to that properties file. Without these settings every build still
 * works, and the release APK is simply left unsigned.
 */
val signingProperties = File(System.getenv("TANUKI_SIGNING_PROPERTIES")
    ?: rootProject.file("tanuki-downloader.properties").path)
val signing = Properties().apply { if (signingProperties.isFile) signingProperties.inputStream().use(::load) }
fun signingValue(key: String, environment: String): String? =
    System.getenv(environment)?.takeIf { it.isNotBlank() } ?: signing.getProperty(key)?.takeIf { it.isNotBlank() }
val releaseStoreFile = signingValue("storeFile", "TANUKI_STORE_FILE")?.let {
    File(it).takeIf(File::isAbsolute) ?: File(signingProperties.absoluteFile.parentFile, it)
}
val releaseStorePassword = signingValue("storePassword", "TANUKI_STORE_PASSWORD")
val releaseKeyAlias = signingValue("keyAlias", "TANUKI_KEY_ALIAS")
val releaseKeyPassword = signingValue("keyPassword", "TANUKI_KEY_PASSWORD")
val hasReleaseSigning = releaseStoreFile?.isFile == true && releaseStorePassword != null &&
    releaseKeyAlias != null && releaseKeyPassword != null
val releaseDeviceTests = findProperty("tanuki.testBuildType") == "release"

// The published FFmpeg package has files that nothing in the app uses, such as webcam support and
// headers. The build leaves them out and then checks the finished APKs. See buildSrc.
val publishedFfmpeg: Configuration by configurations.creating { isTransitive = false }
val publishedLibrary: Configuration by configurations.creating { isTransitive = false }
val trimFfmpeg = tasks.register<TrimFfmpegTask>("trimFfmpeg") {
    ffmpeg.from(publishedFfmpeg)
    library.from(publishedLibrary)
    trimmed.set(layout.buildDirectory.file("trimmed-ffmpeg/ffmpeg.aar"))
}

androidComponents {
    onVariants { variant ->
        val name = variant.name.replaceFirstChar(Char::uppercase)
        val check = tasks.register<CheckFfmpegTask>("check${name}Ffmpeg") {
            apks.set(variant.artifacts.get(SingleArtifact.APK))
        }
        tasks.matching { it.name == "assemble$name" }.configureEach { dependsOn(check) }
    }
}

/** Each one needs a `values-<language>` folder. English is in `values`. The app and its tests have the same list. */
val languages = listOf("en", "ja", "es")

android {
    namespace = "io.takasoft.tanukidownloader"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.takasoft.tanukidownloader"
        // Android 10+ lets the app save into shared Download/, Movies/, and Music/ through
        // MediaStore without any storage permission.
        minSdk = 29
        targetSdk = 35
        // Seconds since 2020, so every later build installs over an earlier one.
        versionCode = Math.toIntExact(buildTime.epochSecond - versionEpoch.epochSecond)
        versionName = appVersion
        testInstrumentationRunner = "io.takasoft.tanukidownloader.EnglishTestRunner"
        // The languages of the app's own texts. The libraries have many more. With those, a phone set to French and
        // then Spanish would get English here, because Android would take the app for a French one.
        resourceConfigurations += languages
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            // R8 removes unused library code and then unused resources. Native Python, FFmpeg, and
            // QuickJS files are not touched.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            testProguardFiles("proguard-test-rules.pro")
            // The test APK uses some of the app's libraries directly, so a build for release device
            // tests keeps those too. Phone APKs never use this file.
            if (releaseDeviceTests) proguardFiles("proguard-release-tests.pro")
            // Null without signing settings, which leaves the release APK unsigned.
            signingConfig = signingConfigs.findByName("release")
        }
    }

    // Device tests normally run against debug. `-Ptanuki.testBuildType=release` runs them against the
    // shrunk release build instead (which then needs signing settings to install).
    testBuildType = if (releaseDeviceTests) "release" else "debug"

    // Lists the languages for Android 13 and newer, which let the user pick one just for this app.
    androidResources { generateLocaleConfig = true }

    lint {
        // Every text needs all languages, with the same placeholders. Lint can't see texts in Compose code, so
        // TranslationsTest looks for those.
        error += listOf("MissingTranslation", "ExtraTranslation", "MissingQuantity", "ImpliedQuantity", "UnusedQuantity",
            "StringFormatInvalid", "StringFormatMatches", "StringFormatCount", "HardcodedText", "SetTextI18n", "UnusedResources")
    }

    // Download lists that released versions saved. The unit tests and the device tests read the same files.
    sourceSets {
        for (tests in listOf("test", "androidTest")) getByName(tests).resources.srcDir("src/savedHistory")
    }

    // Lets the build that device tests run against reach the test's local fixture server over plain
    // HTTP on 127.0.0.1. Phone APKs never include it.
    sourceSets {
        val testedBuildType = if (releaseDeviceTests) "release" else "debug"
        getByName(testedBuildType) {
            manifest.srcFile("src/deviceTestSupport/AndroidManifest.xml")
            res.srcDir("src/deviceTestSupport/res")
        }
    }

    // The bundled Python, FFmpeg, and QuickJS binaries are large, so build one
    // APK per ABI: arm64-v8a for phones and x86_64 for the desktop emulator.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "x86_64")
            isUniversalApk = false
        }
    }

    packaging {
        // youtubedl-android executes its binaries from nativeLibraryDir, so they
        // must be extracted at install time (android:extractNativeLibs="true").
        jniLibs { useLegacyPackaging = true }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

// The unit tests read the texts and look for forgotten ones in the code, so they run again when only those change.
tasks.withType<Test>().configureEach { inputs.dir("src/main").withPathSensitivity(PathSensitivity.RELATIVE) }

dependencies {
    implementation("io.github.junkfood02.youtubedl-android:library:$youtubedlAndroid")
    // Everything the FFmpeg library itself depends on comes with the library above.
    implementation(files(trimFfmpeg.flatMap { it.trimmed }))
    publishedFfmpeg("io.github.junkfood02.youtubedl-android:ffmpeg:$youtubedlAndroid@aar")
    publishedLibrary("io.github.junkfood02.youtubedl-android:library:$youtubedlAndroid@aar")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.browser:browser:1.8.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.work:work-runtime:2.10.5")
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    testImplementation("junit:junit:4.13.2")
    // Android provides org.json on devices. JVM tests need a real copy.
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation(platform("androidx.compose:compose-bom:2024.12.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    // Declares the empty activity that Compose UI tests launch. It must be in the app under test, so
    // phone builds (release without `-Ptanuki.testBuildType=release`) never include it.
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    if (releaseDeviceTests) releaseImplementation("androidx.compose.ui:ui-test-manifest")
}
