plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.dagger.hilt.android")
    id("com.google.devtools.ksp")
    id("io.gitlab.arturbosch.detekt")
    kotlin("kapt")
}

import java.util.Properties

val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) load(file.inputStream())
}

/**
 * Where the copied release notes land, kept out of the source tree because it is a build
 * product: the file itself stays at the root of the repo, which is where it is written
 * and where the release workflow reads it from.
 */
val whatsNewAssetDir: Provider<Directory> = layout.buildDirectory.dir("generated/whatsnew/assets")

/** The notes, and the animations they can name, both written at the root of the repo. */
val whatsNewNotes: RegularFile = rootProject.layout.projectDirectory.file("WHATSNEW.md")
val whatsNewMedia: Directory = rootProject.layout.projectDirectory.dir("whatsnew")

/**
 * Puts the release notes, and only the animations they actually name, into the assets.
 *
 * Copying the whole media folder would carry every animation of every past release in the
 * APK forever, so the notes decide what ships. A tag naming a file that is not there
 * fails the build rather than leaving a gap nobody sees until after the release.
 */
val copyWhatsNew = tasks.register("copyWhatsNew") {
    description = "Copies WHATSNEW.md and the animations it names into the app's assets."
    val notes = whatsNewNotes
    val media = whatsNewMedia
    val output = whatsNewAssetDir
    inputs.file(notes)
    inputs.dir(media)
    outputs.dir(output)
    doLast {
        val markdown = notes.asFile.readText()
        // The whole output folder goes, not just its contents: a file left behind by an
        // earlier version of this task would otherwise stay in the assets forever.
        val root = output.get().asFile
        root.deleteRecursively()
        val target = root.resolve("whatsnew")
        target.mkdirs()
        target.resolve("notes.md").writeText(markdown)
        Regex("""<!--\s*animation:\s*(\S+)\s*-->""").findAll(markdown)
            .map { it.groupValues[1] }
            .distinct()
            .forEach { name ->
                val source = media.file(name).asFile
                require(source.isFile) {
                    "WHATSNEW.md names the animation '$name', which is not in ${media.asFile}"
                }
                source.copyTo(target.resolve(name), overwrite = true)
            }
    }
}

tasks.named("preBuild") { dependsOn(copyWhatsNew) }

android {
    namespace = "net.asksakis.massdroidv2"
    compileSdk = 36
    // The same NDK as :core. Without it AGP looks for its own default NDK, which is not
    // installed, and then neither strips the native libraries of the APK nor extracts
    // their symbols for Play (it reports them as already stripped). F-Droid builds with
    // this NDK too (`ndk:` in the fdroiddata metadata).
    ndkVersion = "27.3.13750724"

    defaultConfig {
        applicationId = "net.asksakis.massdroidv2"
        minSdk = 26
        targetSdk = 36
        versionCode = 52
        versionName = "2.46.0"

        // Only the ABIs :core builds its native code for. Without this filter, AndroidX libraries
        // add a lib/x86 folder without our native libraries, so the app would install on an x86
        // device and crash when Sendspin loads its output library.
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
    }

    signingConfigs {
        create("release") {
            val storeFilePath = localProperties.getProperty("RELEASE_STORE_FILE")
                ?: System.getenv("RELEASE_STORE_FILE")
            if (storeFilePath != null) {
                storeFile = file(storeFilePath)
                storePassword = localProperties.getProperty("RELEASE_STORE_PASSWORD")
                    ?: System.getenv("RELEASE_STORE_PASSWORD")
                keyAlias = localProperties.getProperty("RELEASE_KEY_ALIAS")
                    ?: System.getenv("RELEASE_KEY_ALIAS")
                keyPassword = localProperties.getProperty("RELEASE_KEY_PASSWORD")
                    ?: System.getenv("RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            // versionName above is the version this code is on the way to, so a debug build says
            // that it is not that release yet: 2.46.0-dev, and 2.46.0-dev.342 for a build of CI,
            // which passes its run number. AppVersion reads and orders these names.
            versionNameSuffix = providers.gradleProperty("massdroidDevBuild")
                .map { "-dev.$it" }
                .getOrElse("-dev")
            // No updater in any debug build, over the value of the flavor: a debug build has its
            // own package, so a release APK would install beside it and not update it.
            buildConfigField("boolean", "ENABLE_UPDATE_CHECK", "false")
        }
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Unsigned when no keystore is configured. F-Droid builds the fdroid flavor without
            // our key and compares the result with the published APK; a release signing config
            // with no storeFile failed the packaging step instead. findByName, because F-Droid
            // deletes the signingConfigs block above before it builds (remove_signing_keys).
            signingConfig = signingConfigs.findByName("release")?.takeIf { it.storeFile != null }
            // Reproducible-build: strip VCS info so the commit hash AGP embeds in
            // the manifest does not differ between build hosts. AGP 8.3+.
            vcsInfo.include = false
        }
        create("profile") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            isDebuggable = false
            matchingFallbacks += listOf("release")
        }
    }

    // F-Droid scanner flags the AGP-emitted "Dependency metadata" extra signing
    // block as non-free content. Disable for both APK and AAB.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    // Reproducible-build: disable AGP's auto-generated baseline profile; the
    // .prof/.profm ordering is non-deterministic across build hosts and its
    // checksum leaks into classes.dex via R8 (F-Droid Reproducible_Builds guide).
    tasks.whenTaskAdded {
        if (name.contains("ArtProfile")) {
            enabled = false
        }
    }

    // github = default (in-app updater polls GitHub Releases, installs via
    // REQUEST_INSTALL_PACKAGES). fdroid = updater compiled out + the install
    // permission stripped via src/fdroid/AndroidManifest.xml; F-Droid updates
    // through its own repository. play = the Google Play phone build: same
    // no-self-updater stance as fdroid (Play also forbids installing APKs from
    // outside Play), permission stripped via src/play/AndroidManifest.xml; it
    // keeps Android Auto (the projected :auto host is allowed on Play). github
    // is sideload-only and must NOT be uploaded to Play. automotive = Android
    // Automotive OS build, distributed as a signed AAB on the Play Console
    // automotive track; the AAOS manifest entries live in src/automotive/ so the
    // phone flavors stay clean. IS_AUTOMOTIVE drives the car-only behaviour
    // (Sendspin as the sole fixed player, no player selector, media-center only).
    flavorDimensions += "distribution"
    productFlavors {
        create("github") {
            dimension = "distribution"
            // IS_PLAY_STORE is true only for the Google Play builds (play, automotive): they get
            // no donation link and no direct battery-optimization exemption request.
            buildConfigField("boolean", "IS_PLAY_STORE", "false")
            buildConfigField("boolean", "ENABLE_UPDATE_CHECK", "true")
            buildConfigField("boolean", "IS_AUTOMOTIVE", "false")
        }
        create("fdroid") {
            dimension = "distribution"
            buildConfigField("boolean", "IS_PLAY_STORE", "false")
            buildConfigField("boolean", "ENABLE_UPDATE_CHECK", "false")
            buildConfigField("boolean", "IS_AUTOMOTIVE", "false")
        }
        create("play") {
            dimension = "distribution"
            buildConfigField("boolean", "IS_PLAY_STORE", "true")
            buildConfigField("boolean", "ENABLE_UPDATE_CHECK", "false")
            buildConfigField("boolean", "IS_AUTOMOTIVE", "false")
            // Full native symbols, so Play shows the function, file and line of a native
            // crash. Play does not read them from the AAB, so ~/work/play_store_tools
            // uploads them with the bundle. Only the Play flavors: the F-Droid build must stay
            // reproducible.
            ndk { debugSymbolLevel = "FULL" }
        }
        create("automotive") {
            dimension = "distribution"
            buildConfigField("boolean", "IS_PLAY_STORE", "true")
            buildConfigField("boolean", "ENABLE_UPDATE_CHECK", "false")
            buildConfigField("boolean", "IS_AUTOMOTIVE", "true")
            // Full native symbols, so Play shows the function, file and line of a native
            // crash. Play does not read them from the AAB, so ~/work/play_store_tools
            // uploads them with the bundle. Only the Play flavors: the F-Droid build must stay
            // reproducible.
            ndk { debugSymbolLevel = "FULL" }
        }
    }

    applicationVariants.all {
        val variant = this
        outputs.all {
            // variant.name includes the flavor (e.g. githubRelease / fdroidRelease)
            // so the two flavors do not collide on a single filename.
            (this as com.android.build.gradle.internal.api.BaseVariantOutputImpl).outputFileName =
                "massdroid-${variant.versionName}-${variant.name}.apk"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            // BouncyCastle (Sendspin Noise) ships an OSGi manifest another jar also has; Android never reads it.
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // The release notes ship with the app, so the What's New sheet after an update needs
    // no network and always matches the version actually installed.
    sourceSets.getByName("main").assets.srcDir(whatsNewAssetDir)
}

// Phone, Android TV and Android Automotive OS share one Google Play listing, so every bundle needs
// its own versionCode: the phone keeps N, automotive gets 1_000_000 + N and the TV play build gets
// 2_000_000 + N (atv/build.gradle.kts). The offset is applied here rather than written into the
// flavor, because F-Droid reads the version from this file with a regex and must keep seeing N.
val automotiveVersionOffset = 1_000_000

androidComponents {
    onVariants(selector().withFlavor("distribution" to "automotive")) { variant ->
        variant.outputs.forEach { output ->
            output.versionCode.set(output.versionCode.get() + automotiveVersionOffset)
        }
    }
}

dependencies {
    // Compose BOM
    val composeBom = platform("androidx.compose:compose-bom:2025.04.01")
    implementation(composeBom)

    // Compose
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("sh.calvin.reorderable:reorderable:3.0.0")

    // Navigation
    implementation("androidx.navigation:navigation-compose:2.8.9")

    // Lifecycle
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")

    // Hilt
    implementation("com.google.dagger:hilt-android:2.52")
    kapt("com.google.dagger:hilt-compiler:2.52")
    implementation("androidx.hilt:hilt-navigation-compose:1.2.0")

    // OkHttp
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // JSON
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-guava:1.9.0")

    // Image loading
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("io.coil-kt:coil-svg:2.7.0")
    implementation("com.caverock:androidsvg-aar:1.4")

    // Custom Tabs for OAuth flows (Home Assistant SSO)
    implementation("androidx.browser:browser:1.8.0")

    // Home screen widget (Compose-style RemoteViews)
    implementation("androidx.glance:glance-appwidget:1.1.1")
    implementation("androidx.glance:glance-material3:1.1.1")

    // Palette for dynamic colors
    implementation("androidx.palette:palette-ktx:1.0.0")

    // QR encoding for the Party join link; the encoder only, no camera and no Android parts
    implementation("com.google.zxing:core:3.5.4")

    // Media3
    implementation("androidx.media3:media3-session:1.8.1")
    implementation("androidx.media3:media3-exoplayer:1.8.1")
    implementation("androidx.media:media:1.7.1")

    // DataStore for settings
    implementation("androidx.datastore:datastore-preferences:1.1.1")

    // Room
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    // Core
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.core:core-splashscreen:1.0.1")

    // Debug
    debugImplementation("androidx.compose.ui:ui-tooling")

    // Modules
    implementation(project(":core"))
    implementation(project(":ui-shared"))
    implementation(project(":auto"))
    // AAOS glue is only linked into the automotive flavor.
    "automotiveImplementation"(project(":automotive"))
}

kapt {
    correctErrorTypes = true
}

detekt {
    config.setFrom("$rootDir/detekt.yml")
    buildUponDefaultConfig = true
    baseline = file("detekt-baseline.xml")
}
