plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.wzqvip.glxsscast"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.wzqvip.glxsscast"
        minSdk = 26
        targetSdk = 35
        versionCode = 10
        versionName = "0.2.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += listOf("-opt-in=androidx.compose.material3.ExperimentalMaterial3Api")
    }
    // 单元测试里的 android.util.Log 等返回默认值
    testOptions { unitTests.isReturnDefaultValues = true }
    // 手势库每种架构十几 MB，只带 64 位 ARM 的
    packaging {
        jniLibs.excludes += listOf("x86", "x86_64", "armeabi-v7a").map { "lib/$it/libmediapipe_tasks_vision_jni.so" }
    }
    androidResources { noCompress += "task" }
    buildFeatures {
        compose = true
        // Oplog 的 crash 头要带 versionName/versionCode（AGP 8 默认不生成 BuildConfig）
        buildConfig = true
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.core:core-ktx:1.13.1")
    // DLNA 接收端的播放器（MP4 / FLV / HLS / DASH）
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.5.1")
    implementation("androidx.media3:media3-exoplayer-dash:1.5.1")
    // 手势识别（手机上算），Apache-2.0
    implementation("com.google.mediapipe:tasks-vision:0.10.21")
    testImplementation("junit:junit:4.13.2")
}
