// 顶层构建脚本：只声明插件版本，不在这里加依赖。
// 版本组合说明（都是经过大量项目验证的稳定搭配，别随意升级）：
//   AGP 8.5.2 + Gradle 8.7 + Kotlin 1.9.24 + compileSdk 34
//   本机 JDK 是 21，Gradle 8.7 支持在 JDK 21 上运行。
plugins {
    id("com.android.application") version "8.5.2" apply false
    id("org.jetbrains.kotlin.android") version "1.9.24" apply false
}
