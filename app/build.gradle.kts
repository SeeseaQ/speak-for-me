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
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")

    // 协程：所有云端调用都在 IO 线程，主线程只管画界面
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // 只有网络这一个第三方库。JSON 用 Android 自带的 org.json，不再引 Gson。
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation("junit:junit:4.13.2")
}
