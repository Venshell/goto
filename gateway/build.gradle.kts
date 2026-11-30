plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.library)
}

kotlin {
    jvm()
    androidTarget()

    // K2.1：默认层级模板自动应用。commonMain 只引用 core commonMain 的 llm 类型
    // （ChatDelta/ChatRequest/LlmClient 等），无 JVM-only 泄漏，双目标共享安全。

    sourceSets {
        commonMain.dependencies {
            implementation(project(":channel-api"))
            implementation(project(":core"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kermit)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(project(":channel-api"))
            implementation(project(":core"))
        }
        jvmTest.dependencies {
            // gateway 端到端测试需要 core 的 JVM 实现（DriverFactory/Jdbc*Store）
            // 与 SQLite 驱动；core(jvmMain) 产物经 project(:core) 传递可见
            implementation(libs.sqldelight.jvm.driver)
            implementation(libs.sqlite.jdbc)
        }
    }
}

android {
    // namespace 规避 Java 保留字 goto（AGP 强制 javac 校验）；Kotlin 包名 goto.gateway 不动
    namespace = "goto_.gateway"
    compileSdk = 36
    defaultConfig {
        minSdk = 26
    }
    lint {
        abortOnError = false
    }
}
