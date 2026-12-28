plugins {
    id("com.android.application")
    kotlin("android")
}

val museGadgetSdkVersion = "v0.4.0"

android {
    namespace = "jp.maruclaude.charm"
    compileSdk = 35

    defaultConfig {
        applicationId = "jp.maruclaude.charm"
        minSdk = 33
        targetSdk = 35
        versionCode = 22
        versionName = "2.2"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("com.github.nuitsjp.muse-gadget-android:core:$museGadgetSdkVersion")
    implementation("com.github.nuitsjp.muse-gadget-android:media-rtc:$museGadgetSdkVersion")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.code.gson:gson:2.15.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
}
