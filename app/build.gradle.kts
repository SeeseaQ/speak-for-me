plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.speakforme.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.speakforme.app"
        // minSdk 24 = Android 7.0：农村家里闲置的旧手机基本都能覆盖到
        minSdk = 24
        // targetSdk 刻意停在 33 而不是 34/35：
        //   Android 14 起对前台服务强制要求声明 foregroundServiceType，
        //   而「床边常驻值守」这类用途没有完全贴合的官方类型，走特殊申请反而更麻烦。
        //   targetSdk 33 不受这条约束，装到 Android 14/15/16 的手机上一样正常。
        targetSdk = 33
        versionCode = 1
        versionName = "0.1.0"

        /**
         * 🔴 只打 arm64-v8a 一个 ABI。
         *
         * ★ 为什么必须限制（2026-10-09 实测）：
         *   MediaPipe 的 `libmediapipe_tasks_vision_jni.so` 单个就 12~20 MB，
         *   默认会把 4 个 ABI 全打进去 —— debug APK 从 17 MB 直接涨到 **65 MB**。
         *   而其中的 x86 / x86_64（共约 21 MB）是给**模拟器**用的，
         *   真机（荣耀 BVL-AN16）是 arm64-v8a，一个字节都用不上。
         *
         * ⚠️ 代价：模拟器上装不了。这对本项目可以接受 ——
         *   摄像头、屏幕固定（screen pinned）、厂商省电策略这些行为**必须在真机验**，
         *   模拟器验了也不算数。
         *
         * ⚠️ 以后要发应用市场，改成按 ABI 拆包（splits）而不是只留一个 ——
         *   但那要配多份产出，初赛阶段没必要。
         */
        ndk {
            abiFilters.clear()
            abiFilters.add("arm64-v8a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
    }

    // 面部通道的模型（face_landmarker.task）不进版本库：
    //   6.2 MB 的二进制，队友 clone 后跑 tools/fetch_face_model.py 拉一次即可，
    //   这样仓库历史不会因为一个第三方模型永久变大。
    //   ⚠️ 但**构建时**它必须已经在 assets 里，否则打包出来的 APK 缺模型
    //      —— 症状是「面部通道一开就崩」，而且编译期完全看不出来。
    androidResources {
        noCompress += "task"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")

    // 协程：所有云端调用都在 IO 线程，主线程只管画界面
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // 只有网络这一个第三方库。JSON 用 Android 自带的 org.json，不再引 Gson。
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // ---- 面部通道（2026-10-09 新增）----
    // CameraX：官方支持的相机 API，自动处理各机型预览尺寸/旋转差异。
    //   自己写 Camera2 的话，不同厂商的 sensor 方向能把人耗死。
    val camerax = "1.3.4"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    // MediaPipe：直接给出头部姿态矩阵与眼睑 blendshape，不用自己算 pitch/yaw 或 EAR。
    //   minSdk 24 起支持 —— 与本工程的 minSdk 一致。
    implementation("com.google.mediapipe:tasks-vision:0.10.15")

    testImplementation("junit:junit:4.13.2")
}
