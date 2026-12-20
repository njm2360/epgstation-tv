plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// リリースのワークフローがタグから -PappVersion=1.2.3 を渡す。versionCode はバージョンの大小と同じ順になるよう、マイナーとパッチを2桁ずつにする
val appVersion = providers.gradleProperty("appVersion").orNull
val appVersionCode = appVersion?.let {
    val (major, minor, patch) = requireNotNull(Regex("""(\d+)\.(\d{1,2})\.(\d{1,2})""").matchEntire(it)) {
        "appVersion must be major.minor.patch with minor and patch below 100: $it"
    }.destructured
    major.toInt() * 10000 + minor.toInt() * 100 + patch.toInt()
}
// リリースの署名鍵は環境変数で渡す。無い場合はデバッグ鍵で署名する
val keystore = System.getenv("SIGNING_KEYSTORE")

android {
    namespace = "com.njm2360.epgstationtv"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.njm2360.epgstationtv"
        minSdk = 28
        targetSdk = 35
        versionCode = appVersionCode ?: 1
        versionName = appVersion ?: "dev"
    }

    signingConfigs {
        if (keystore != null) create("release") {
            storeFile = file(keystore)
            storePassword = System.getenv("SIGNING_STORE_PASSWORD")
            keyAlias = System.getenv("SIGNING_KEY_ALIAS")
            keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }
    buildFeatures {
        buildConfig = true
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
    val media3 = "1.5.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("androidx.media3:media3-datasource-okhttp:$media3")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
}
