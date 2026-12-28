plugins {
    id("com.android.application")
    kotlin("android")
}

val museGadgetSdkVersion = "v0.4.0"

// 固定署名鍵: GitHub Actions の Secrets から復元した鍵を環境変数で受け取る。
// 未設定なら通常のデバッグ署名 (実行ごとに変わる) にフォールバックする。
val fixedKeystorePath = System.getenv("KEYSTORE_FILE")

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

    signingConfigs {
        if (!fixedKeystorePath.isNullOrBlank()) {
            create("fixed") {
                storeFile = file(fixedKeystorePath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            if (!fixedKeystorePath.isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("fixed")
            }
        }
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
