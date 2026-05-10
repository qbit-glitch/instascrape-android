import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

val releaseKeystorePropertiesFile = rootProject.file("keystore.properties")
val releaseKeystoreProperties = Properties().apply {
    if (releaseKeystorePropertiesFile.isFile) {
        releaseKeystorePropertiesFile.inputStream().use(::load)
    }
}
val targetSdkOverride = providers.gradleProperty("targetSdkOverride")
    .map { it.toInt() }
    .orElse(28)

fun Properties.requiredSigningProperty(name: String): String =
    getProperty(name)?.takeIf { it.isNotBlank() }
        ?: error("Missing '$name' in ${releaseKeystorePropertiesFile.absolutePath}")

android {
    namespace = "com.instaloader.mobile"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.instaloader.mobile"
        minSdk = 26
        // PRoot has to exec Python and helper binaries from the extracted rootfs under
        // filesDir. Android blocks app-data executable files for targetSdk >= 29.
        targetSdk = targetSdkOverride.get()
        versionCode = 1
        versionName = "0.1.0"

        ndk {
            // We only ship arm64; modern Android phones have been arm64 since ~2017.
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        if (releaseKeystorePropertiesFile.isFile) {
            create("release") {
                storeFile = rootProject.file(releaseKeystoreProperties.requiredSigningProperty("storeFile"))
                storePassword = releaseKeystoreProperties.requiredSigningProperty("storePassword")
                keyAlias = releaseKeystoreProperties.requiredSigningProperty("keyAlias")
                keyPassword = releaseKeystoreProperties.requiredSigningProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            if (releaseKeystorePropertiesFile.isFile) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions { jvmTarget = "17" }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    packaging {
        // Don't try to compress the proot ELF — it must remain executable on extraction.
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    lint {
        disable += "ExpiredTargetSdkVersion"
    }

    sourceSets["main"].kotlin.srcDirs("src/main/kotlin")
}

val bundleRootfs = providers.gradleProperty("bundleRootfs")
    .map { it.equals("true", ignoreCase = true) }
    .orElse(false)
val rootfsVersion = "v2"
val rootfsArchiveName = "rootfs-debian-bookworm-slim-aarch64-$rootfsVersion.tar.xz"
val bundledRootfsAssetsDir = layout.buildDirectory.dir("generated/assets/bundledRootfs")

/**
 * Copies the desktop scraper Python sources into the APK's assets/scraper/ directory
 * before each build. RootfsBootstrap reads them via ctx.assets.open(...).
 *
 * Edits to the project-root .py files are picked up automatically on the next build.
 */
val syncScraperPayload by tasks.registering(Sync::class) {
    from(rootProject.file("../scrape_posts.py"))
    from(rootProject.file("../ig_playwright.py"))
    into(layout.projectDirectory.dir("src/main/assets/scraper"))
}

val syncBundledRootfs by tasks.registering(Sync::class) {
    val rootfsArchive = rootProject.file("rootfs/out/$rootfsArchiveName")
    from(rootfsArchive) {
        into("rootfs")
    }
    into(bundledRootfsAssetsDir)
    doFirst {
        check(rootfsArchive.isFile) {
            "Missing bundled rootfs archive: ${rootfsArchive.absolutePath}"
        }
    }
}

if (bundleRootfs.get()) {
    android.sourceSets["main"].assets.srcDir(bundledRootfsAssetsDir)
}

tasks.named("preBuild").configure {
    dependsOn(syncScraperPayload)
    if (bundleRootfs.get()) dependsOn(syncBundledRootfs)
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.navigation:navigation-compose:2.8.5")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // tar.xz extraction for the rootfs tarball.
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("org.tukaani:xz:1.10")

    // Coil for image thumbnails in GalleryScreen.
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("io.coil-kt:coil-video:2.7.0")

    // Networking for resumable rootfs downloads.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // JSON for state.json formatting + progress event parsing.
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
