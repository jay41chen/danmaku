// 純 Kotlin module：import android.* 或 data 層會直接編譯失敗
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.android.lint) // 只為了跑 lint，不會引入 Android 依賴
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
    lintChecks(project(":lint")) // 專案自己的 lint 規則
    // JSR-330 標準 annotation（@Inject 等），不含 Android / Hilt；讓 use case 可以寫 @Inject constructor（Q781 A）
    implementation(libs.javax.inject)
    // Flow 出現在 domain 的公開介面（AuthRepository.isLoggedIn），依賴 domain 的模組也要看得到 → api
    // coroutines 是 Kotlin 官方的非同步抽象、純 Kotlin 不含 Android，不違反 domain 不依賴框架的規則
    api(libs.kotlinx.coroutines.core)
    // PagingData 出現在 domain 的公開介面（RoomRepository.rooms），依賴 domain 的模組也要看得到 → api
    // paging-common 是純 Kotlin、不含 Android（Compose 用的 paging-compose 才在 :ui）
    api(libs.androidx.paging.common)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
