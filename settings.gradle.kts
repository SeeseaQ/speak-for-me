// 「替你开口」床边值守端 —— Gradle 工程配置
// 刻意把工程放在全英文路径下：Gradle 在 Windows 上遇中文路径经常莫名构建失败，
// 报的错还完全看不懂。文档资料仍在 F:/黑客松比赛/，只有代码在这个目录。

pluginManagement {
    repositories {
        // 阿里云镜像放最前面：国内拉 Gradle 插件和依赖快一个数量级
        maven("https://maven.aliyun.com/repository/gradle-plugin")
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/public")
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/public")
        google()
        mavenCentral()
    }
}

rootProject.name = "speak-for-me"
include(":app")
