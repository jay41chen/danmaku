import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

// release 的正式網址放 local.properties（repo 是公開的，不進 git）
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "io.github.jay41chen.danmaku"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.jay41chen.danmaku"
        minSdk = 26
        targetSdk = 36
        // 版本只來自 `android-v*` tag，由 CI 用 -P 傳入。
        // 本機 build 一律是 dev / 1，不能拿去發佈。
        // versionCode = major*10000 + minor*100 + patch
        versionName = (project.findProperty("danmaku.versionName") as String?) ?: "dev"
        versionCode = (project.findProperty("danmaku.versionCode") as String?)?.toInt() ?: 1
    }

    // keystore 放在 repo 外面，密碼只放 local.properties（gitignored），兩者都不能 commit；
    // 沒設 danmaku.release.storeFile 就不建 release 簽章（release build type 會退回用 debug 簽章，見下方）
    signingConfigs {
        val storeFilePath = localProps.getProperty("danmaku.release.storeFile")
        if (storeFilePath != null) {
            create("release") {
                storeFile = file(storeFilePath)
                storePassword = localProps.getProperty("danmaku.release.storePassword")
                keyAlias = localProps.getProperty("danmaku.release.keyAlias")
                keyPassword = localProps.getProperty("danmaku.release.keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            // 10.0.2.2 = emulator 看到的 host 本機；結尾 / 是 Retrofit 必須的
            buildConfigField("String", "BASE_URL", "\"http://10.0.2.2:8080/\"")
        }
        release {
            // 沒設 key 時用 .invalid 讓 build 仍可過，但 release 版連不到任何 server
            val releaseUrl = localProps.getProperty("danmaku.release.baseUrl") ?: "https://example.invalid/"
            buildConfigField("String", "BASE_URL", "\"$releaseUrl\"")
            // 沒設 danmaku.release.* 時，release APK 用這台機器的 debug keystore 簽：
            // 拿來本機安裝、測試 release build 沒問題，但不能對外發佈（例如 GitHub Release）；
            // 發佈前要先在 local.properties 設好四個 danmaku.release.* key
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
            isMinifyEnabled = false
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
}

dependencies {
    lintChecks(project(":lint")) // 專案自己的 lint 規則
    implementation(project(":ui"))
    // app 自己不用 repository；但 Hilt 組 DI 圖時要看得到 :data 的實作
    implementation(project(":data"))
    implementation(project(":domain"))
    // 沒有直接 import；拿掉的話 APK 裡的 androidx.core 會從 1.17 降回 1.16
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
}
