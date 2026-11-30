pluginManagement {
    repositories {
        maven("https://maven.aliyun.com/repository/gradle-plugin")
        // AGP 8.x 插件标记与 com.android.tools 构件在 google 镜像（public/central 无 compose-bom 2024.12+）
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/public")
        gradlePluginPortal()
        mavenCentral()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        // androidx（compose/activity/navigation/lifecycle）与 AGP 工具链构件在 google 镜像
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/public")
        maven("https://maven.aliyun.com/repository/central")
        mavenCentral()
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "0.8.0"
}
rootProject.name = "goto"
include(":channel-api", ":channel-ilink", ":core", ":gateway", ":server", ":android-app")
