// Sim Chat: a fake messenger for the PC test rig. Posts chat notifications the way
// WhatsApp does (MessagingStyle + a reply button) and hands replies back to sim/hub.py.
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "ca.pillion.sim"
    compileSdk = 37
    compileSdkMinor = 1

    defaultConfig {
        applicationId = "ca.pillion.sim"
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.19.1")
    // The pretend head unit talks to Pillion's media service like Android Auto does.
    implementation("androidx.media3:media3-session:1.11.1")
}
