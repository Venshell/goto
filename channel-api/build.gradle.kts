plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.library)
}

kotlin {
    jvm()
    androidTarget()

    // 纯 SPI 模块（interface + DTO），双目标零成本共享（K2.1 默认层级模板自动应用）。

    sourceSets {
        commonMain.dependencies {
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}

android {
    // namespace 规避 Java 保留字 goto（AGP 强制 javac 校验）；Kotlin 包名 goto.channel 不动
    namespace = "goto_.channel.api"
    compileSdk = 36
    defaultConfig {
        minSdk = 26
    }
    lint {
        abortOnError = false
    }
}
