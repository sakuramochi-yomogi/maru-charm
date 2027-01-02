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
        versionCode = 75
        versionName = "6.15"

        // 5.2: Vosk のネイティブライブラリは arm 系だけ入れる
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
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


    // 6.13: 同梱動画は圧縮しない (openFd不可・展開失敗の再発防止。
    // 展開側もストリームコピーにして二重に安全側へ倒す)
    androidResources {
        noCompress += "mp4"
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
    // 5.2 日本語ウェイクワード (Vosk)。JNA は vosk-android の依存で入る。
    // モデル本体は fetch-vosk-model.sh が assets/model-ja へ配置する
    // (Gitには入れない。.gitignore 対象)。
    implementation("com.alphacephei:vosk-android:0.3.75")
}

// 5.2: ビルド前に Vosk 日本語モデルを取得して assets へ配置する
val fetchVoskModel = tasks.register<Exec>("fetchVoskModel") {
    workingDir = rootProject.projectDir
    commandLine("bash", "fetch-vosk-model.sh")
}
tasks.named("preBuild") { dependsOn(fetchVoskModel) }
