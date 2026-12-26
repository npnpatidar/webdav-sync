import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// Release signing comes from environment variables (CI secrets) or an
// untracked keystore.properties at the repo root. The committed debug
// keystore is NEVER used for release builds.
val signingProperties = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.isFile) file.inputStream().use { load(it) }
}

fun signingValue(env: String, key: String): String? =
    System.getenv(env)?.takeIf { it.isNotBlank() }
        ?: signingProperties.getProperty(key)?.takeIf { it.isNotBlank() }

val releaseStorePath = signingValue("WEBDAV_RELEASE_STORE_FILE", "storeFile")
val releaseStorePassword = signingValue("WEBDAV_RELEASE_STORE_PASSWORD", "storePassword")
val releaseKeyAlias = signingValue("WEBDAV_RELEASE_KEY_ALIAS", "keyAlias")
val releaseKeyPassword = signingValue("WEBDAV_RELEASE_KEY_PASSWORD", "keyPassword")
val releaseSigningConfigured = releaseStorePath != null && releaseStorePassword != null &&
    releaseKeyAlias != null && releaseKeyPassword != null

android {
    namespace = "com.webdavsync"
    // 37 required by compose BOM 2026.09 (AAR metadata).
    compileSdk = 37
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "com.webdavsync"
        minSdk = 26
        targetSdk = 36
        // Keep in sync with the release tag (vX.Y.Z == versionName) — the CI
        // release workflow fails if they differ.
        versionCode = 3
        versionName = "0.2.0"
    }

    signingConfigs {
        // Fixed committed debug key (public "android" credentials) so local
        // and CI debug APKs share one signer and update in place. Debug
        // artifacts are for development ONLY — releases are signed with a
        // private key (see release workflow).
        getByName("debug") {
            storeFile = rootProject.file("apk-build/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
        if (releaseSigningConfigured) {
            create("release") {
                storeFile = rootProject.file(releaseStorePath!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            if (releaseSigningConfigured) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    lint {
        abortOnError = true
        warningsAsErrors = true
        checkReleaseBuilds = true
        // Advisory only (versions/target not bumped without device testing).
        disable += setOf(
            "AndroidGradlePluginVersion",
            "GradleDependency",
            "NewerVersionAvailable",
            "OldTargetApi",
        )
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.09.00")
    implementation(composeBom)

    // Align kotlin-stdlib with the Kotlin compiler version (2.2.10);
    // kotlinx-serialization-json 1.11.0 would otherwise pull stdlib 2.3.20.
    implementation(platform("org.jetbrains.kotlin:kotlin-bom:2.2.10"))

    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    // Core icon set only (~100 icons). Extended would add tens of MB to the
    // debug APK for a handful of glyphs.
    implementation("androidx.compose.material:material-icons-core")

    implementation("androidx.datastore:datastore-preferences:1.2.1")
    implementation("androidx.work:work-runtime-ktx:2.11.2")
    implementation("androidx.documentfile:documentfile:1.1.0")

    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation(platform("org.jetbrains.kotlin:kotlin-bom:2.2.10"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
