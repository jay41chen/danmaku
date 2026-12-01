// 純 Kotlin module：import android.* 或 data 層會直接編譯失敗
plugins {
    alias(libs.plugins.kotlin.jvm)
}

// 本機只有 JDK 21，不用 toolchain（無法自動下載 17）；target 對齊 app 的 17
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
    // JSR-330 標準 annotation（@Inject 等），不含 Android / Hilt；讓 use case 可以寫 @Inject constructor（Q781 A）
    implementation(libs.javax.inject)
}
