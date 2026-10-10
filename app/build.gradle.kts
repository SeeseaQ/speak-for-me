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
    //
    // 声音那条通道的模型（yamnet_embedding.tflite，12.9 MB）同理，
    //   clone 后跑 tools/fetch_audio_model.py。
    //
    // ★ 为什么两个都要 noCompress：
    //   MediaPipe 是**直接把 assets 里的模型 mmap 进来**跑的，不落成临时文件。
    //   压缩过的话它得先解压出一份到内存里 —— 12.9 MB 的模型解压后再占一份，
    //   在一台千元机上是白白多出来的一笔。不压缩的代价只是 APK 大几个 MB
    //   （模型本身已经压过了，再压也压不动多少）。
    androidResources {
        noCompress += "task"
        noCompress += "tflite"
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
    val mediapipe = "0.10.15"
    implementation("com.google.mediapipe:tasks-vision:$mediapipe")

    // ---- 声音词汇表（2026-10-10 新增）----
    // AudioEmbedder：把一小段声音变成 1024 个数字（YAMNet 嵌入）。
    //   用途见 core/SoundVocabulary.kt —— 让"认得出老人自己那一声"变成量距离。
    //
    // ★ 为什么用 MediaPipe 而不是直接上 TFLite：
    //   同一个 YAMNet 从 TF Hub 拿到的 TFLite 版，输入是**已经算好的频谱图**，
    //   要自己实现 25ms 窗 / 10ms 跳 / 64 维 mel 滤波 —— 而这段前处理必须和
    //   训练时逐位一致，差一点嵌入就飘了。MediaPipe 这版自带前处理，输入直接是
    //   16 kHz 波形，**省掉的是一整类很难查的错**。
    //
    // ⚠️ 代价是体积：它的 arm64 原生库 7.1 MB（vision 那套是 12.7 MB），
    //   加上模型 12.9 MB，APK 从 35 MB 涨到约 55 MB。这个账在 README 里记着。
    implementation("com.google.mediapipe:tasks-audio:$mediapipe")

    testImplementation("junit:junit:4.13.2")

    // org.json 在 JVM 单测里默认是 android.jar 里的 **stub** —— 一调用就抛
    // "Method ... not mocked"，而 SoundDialogStore 最该测的恰恰是 JSON 的转义
    // 和坏行容错（「一条事件必须压在一行里」这件事一旦破了，是**静默**丢记录）。
    // 所以给测试环境一份真实实现覆盖掉那个 stub。
    // ⚠️ 只进 test 配置，不进 APK —— 打包时 android.jar 里的那份才是真的。
    testImplementation("org.json:json:20231013")
}
