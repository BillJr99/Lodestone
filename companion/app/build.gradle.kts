// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// The app's version follows the repository's: versionName is LODESTONE_VERSION (the environment variable, else the
// file at the repository root), and versionCode comes from companion/VERSION-CODE, which tools/lodestone/release.sh
// bump raises with every release, so each build installs over the last. companion-build.sh refuses a code that is not
// higher than the last released APK's.
val repoRoot = rootProject.projectDir.parentFile
val appVersionName: String = (System.getenv("LODESTONE_VERSION")?.takeIf { it.isNotBlank() }
    ?: File(repoRoot, "LODESTONE_VERSION").takeIf { it.exists() }?.readText()
    ?: "0.0.0").trim()
val appVersionCode: Int = (System.getenv("LODESTONE_COMPANION_VERSION_CODE")?.takeIf { it.isNotBlank() }
    ?: File(rootProject.projectDir, "VERSION-CODE").readText()).trim().toInt()

android {
    namespace = "dev.lodestone.companion"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.lodestone.companion"
        minSdk = 26
        targetSdk = 34
        versionCode = appVersionCode
        versionName = appVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "UPDATE_REPO", "\"BillJr99/Lodestone\"")
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                it.systemProperty("robolectric.logging", "stdout")
                // Offline runs set ROBOLECTRIC_REPO to a file: Maven repo that already holds android-all.
                val roboRepo = System.getenv("ROBOLECTRIC_REPO") ?: "https://repo.maven.apache.org/maven2"
                it.systemProperty("robolectric.dependency.repo.url", roboRepo)
                // Where the screenshot test writes its PNGs (the repository's docs folder when it is there).
                val shots = System.getenv("LODESTONE_SCREENSHOT_DIR")?.takeIf { it.isNotBlank() }
                    ?: File(repoRoot, "docs/lodestone/screenshots/companion").path
                it.systemProperty("lodestone.screenshots.dir", shots)
                it.maxHeapSize = "2g"
            }
        }
    }

    // The release signing key lives OUTSIDE the source, in a folder that holds lodestone-companion.jks and
    // signing.properties (storePassword, keyAlias, keyPassword). Its folder is LODESTONE_KEYSTORE_DIR when set
    // (companion-build.sh mounts the owner's folder there, read-only), else keystore/ at the repository root (CI
    // writes it there from the repository's secrets). Git ignores both files.
    val keyDir = System.getenv("LODESTONE_KEYSTORE_DIR")?.takeIf { it.isNotBlank() }?.let { File(it) }
        ?: File(repoRoot, "keystore")
    val signing = Properties().apply {
        val f = File(keyDir, "signing.properties")
        if (f.exists()) f.inputStream().use { load(it) }
    }
    // Without the key the release APK is built unsigned, and the build says so.
    val hasKey = File(keyDir, "lodestone-companion.jks").exists() && signing.getProperty("storePassword") != null
    signingConfigs {
        create("companion") {
            storeFile = File(keyDir, "lodestone-companion.jks")
            storePassword = signing.getProperty("storePassword")
            keyAlias = signing.getProperty("keyAlias")
            keyPassword = signing.getProperty("keyPassword")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (hasKey) signingConfigs.getByName("companion") else null
        }
    }
    if (!hasKey) {
        logger.warn("LODESTONE-COMPANION: no signing key in $keyDir: the release APK will be UNSIGNED")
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
    packaging {
        resources {
            excludes += setOf("META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/INDEX.LIST", "META-INF/*.kotlin_module")
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.09.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.6")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation(composeBom)
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("androidx.test.ext:junit:1.2.1")
    testImplementation("org.robolectric:robolectric:4.13")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
    testImplementation("org.json:json:20240303")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
