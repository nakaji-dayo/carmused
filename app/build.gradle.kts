import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 署名鍵: プロジェクト直下の keystore.properties があればそれを使い、
// 無ければデフォルト署名にフォールバックする（公開リポジトリで他者がビルドしても壊れない）。
// keystore.properties は .gitignore で公開対象から除外されている。
val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties()
val hasKeystoreProperties = keystorePropertiesFile.exists()
if (hasKeystoreProperties) {
    keystorePropertiesFile.inputStream().use { keystoreProperties.load(it) }
}

android {
    signingConfigs {
        if (hasKeystoreProperties) {
            create("carmused") {
                storeFile = rootProject.file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    namespace = "jp.muse.cartrigger"
    compileSdk = 34

    defaultConfig {
        applicationId = "jp.muse.cartrigger"
        minSdk = 26
        targetSdk = 34
        versionCode = 19
        versionName = "0.17.0-prototype"
    }

    buildTypes {
        debug {
            if (hasKeystoreProperties) {
                signingConfig = signingConfigs.getByName("carmused")
            }
        }
        release {
            isMinifyEnabled = false
            if (hasKeystoreProperties) {
                signingConfig = signingConfigs.getByName("carmused")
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
    // フレームワークAPIのみ使用し、AndroidX等の外部依存を持たない
    implementation(kotlin("stdlib"))
}
