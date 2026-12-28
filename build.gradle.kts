// Top-level build file. 手動ビルド(build-manual.sh)が正で、こちらは参照用。
// ただし GitHub Actions の Gradle ビルドにはプラグインの版宣言が必要。
plugins {
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.1.10" apply false
}
