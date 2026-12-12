import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

val keyProps = Properties().apply {
    val f = rootProject.file("key.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "ca.pillion"
    compileSdk = 37
    compileSdkMinor = 1

    defaultConfig {
        applicationId = "ca.pillion"
        minSdk = 31
        targetSdk = 36
        versionCode = 19
        versionName = "0.14.0"
    }

    signingConfigs {
        if (keyProps.containsKey("storeFile")) {
            create("release") {
                storeFile = file(keyProps.getProperty("storeFile"))
                storePassword = keyProps.getProperty("storePassword")
                keyAlias = keyProps.getProperty("keyAlias")
                keyPassword = keyProps.getProperty("keyPassword")
            }
        }
    }

    // github: the APK on GitHub releases (Android Auto as a media app).
    // play: Google Play (real Android Auto screens). Same app id, same key,
    // so either can replace the other.
    flavorDimensions += "store"
    productFlavors {
        create("github") {
            dimension = "store"
            // Plain http:// is allowed to a server on the home network.
            buildConfigField("boolean", "HTTPS_ONLY", "false")
        }
        create("play") {
            dimension = "store"
            // Google Play build: every connection is encrypted, even at home.
            buildConfigField("boolean", "HTTPS_ONLY", "true")
        }
    }

    buildTypes {
        debug {
            // Installs next to the real app; -PtestSuffix=.x for side-by-side experiments.
            applicationIdSuffix = (project.findProperty("testSuffix") as String?) ?: ".debug"
        }
        release {
            isMinifyEnabled = true
            // Phones only (the map library's x86 code is for PC emulators, debug builds).
            ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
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

    // Unit tests run on the PC: android.util.Log and friends do nothing there.
    testOptions { unitTests.isReturnDefaultValues = true }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

dependencies {
    implementation("androidx.car.app:app:1.7.0")
    implementation("androidx.car.app:app-projected:1.7.0")

    implementation(platform("androidx.compose:compose-bom:2026.11.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-process:2.11.1")
    implementation("androidx.core:core-ktx:1.19.1")

    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    // The car screens as a media app (Android Auto still shows sideloaded media apps).
    "githubImplementation"("androidx.media3:media3-session:1.11.1")
    "githubImplementation"("org.jetbrains.kotlinx:kotlinx-coroutines-guava:1.11.0")

    // Buddy groups: draw a group's join QR code, and scan one (Google's scanner:
    // no camera permission, the scanning screen is Play services').
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
    // The scanner brings an old Fragment; the Activity Result API needs 1.3+.
    implementation("androidx.fragment:fragment-ktx:1.8.9")
    // The buddy map: OpenStreetMap maps, no Google key or account.
    implementation("org.maplibre.gl:android-sdk:13.8.0")

    testImplementation("junit:junit:4.13.2")
}
