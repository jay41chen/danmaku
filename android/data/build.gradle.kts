plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

android {
    namespace = "io.github.jay41chen.danmaku.data"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
    }

    // 給 NetworkModule 用 BuildConfig.DEBUG 決定要不要開 HTTP log
    buildFeatures {
        buildConfig = true
    }

    testOptions {
        // JVM unit test 裡 android.util.Log 等 Android API 只是空殼，不設這個會丟 "not mocked"
        unitTests.isReturnDefaultValues = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    lintChecks(project(":lint")) // 專案自己的 lint 規則
    implementation(project(":domain"))
    implementation(libs.retrofit)
    implementation(libs.retrofit.converter.kotlinx.serialization)
    implementation(libs.okhttp)
    implementation(libs.okhttp.logging.interceptor)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.datastore)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
}
