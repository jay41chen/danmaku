import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization) // Navigation 3 的 NavKey（back stack 存檔）用 @Serializable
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
    implementation(project(":domain"))
    implementation(project(":data"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.hilt.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.webkit) // 在背景啟動 WebView、captcha 頁和 app 之間的訊息通道
    implementation(libs.kotlinx.serialization.json) // 解析 captcha 頁傳回的訊息
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.androidx.lifecycle.viewmodel.navigation3)
    implementation(libs.androidx.paging.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
