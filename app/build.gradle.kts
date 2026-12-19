plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
// 版本号只在这里改，应用名后缀自动跟它一致
val appVersionName = "0.7.26"

android {
    namespace = "com.example.mediahub"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.example.mediahub"
        minSdk = 26
        targetSdk = 35
        versionCode = 66
        versionName = appVersionName
        // 应用名：桌面图标下直接显示 MediaHub（带版本号会被系统截断）
        resValue("string", "app_name", "MediaHub $appVersionName")
        // VLC 自带多套 ABI，只保留常见的三种，避免安装包过大。
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    // LibVLC：AVI/WMV/FLV/RMVB/MKV 等系统解码器不支持的容器都能播
    implementation("org.videolan.android:libvlc-all:3.6.5")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
