// 專案自己的 lint 規則；只在跑 lint 時載入，不會進 APK
plugins {
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    compileOnly(libs.lint.api) // 執行時由 lint 本身提供，不能打包進來
    testImplementation(libs.lint.api) // compileOnly 不會帶到測試，lint-tests 也只在執行期依賴它
    testImplementation(libs.lint.tests)
    testImplementation(libs.junit)
}
