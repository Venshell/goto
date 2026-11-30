plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.library)
}

kotlin {
    jvm()
    androidTarget()

    // K2.1：默认层级模板自动应用。
    // Main.kt/ApiServer.kt 在 jvmMain：Assembly 依赖 core jvmMain 的 DriverFactory/Jdbc*Store
    // （sqlite-jdbc 无 Android native，见 MEMORY-DESIGN §2.4）——Android 内嵌当前不可达，
    // 恢复路径：存储层换 Android 原生 SQLite（自编译 sqlite vec/fts .so）后把 Assembly 迁回
    // 共享源集或补 androidMain 实现。androidMain 当前为空。

    sourceSets {
        commonMain.dependencies {
            implementation(project(":channel-api"))
            implementation(project(":channel-ilink"))
            implementation(project(":core"))
            implementation(project(":gateway"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kermit)
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.cio)
        }
        jvmMain.dependencies {
            // Ktor server（3.x alignment with client）
            implementation("io.ktor:ktor-server-core:3.1.2")
            implementation("io.ktor:ktor-server-cio:3.1.2")
            implementation("io.ktor:ktor-server-content-negotiation:3.1.2")
            implementation("io.ktor:ktor-serialization-kotlinx-json:3.1.2")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}

android {
    // namespace 规避 Java 保留字 goto（AGP 强制 javac 校验）；Kotlin 包名 goto.server 不动
    namespace = "goto_.server"
    compileSdk = 36
    defaultConfig {
        minSdk = 26
    }
    lint {
        abortOnError = false
    }
}

// 应用入口：goto server（登录 CLI / echo / 记忆版 bot 同一入口分模式）
val toolsMainClass: String = (project.findProperty("mainClass") as String?)
    ?: "goto.server.MainKt"

val jvmMainCompilation = kotlin.targets.getByName("jvm").compilations.getByName("main")

tasks.register<JavaExec>("runServer") {
    group = "run"
    description = "Run goto server: login|bot|api modes"
    dependsOn(jvmMainCompilation.compileTaskProvider)
    classpath(jvmMainCompilation.runtimeDependencyFiles, jvmMainCompilation.output.allOutputs)
    mainClass.set(toolsMainClass)
    if (project.hasProperty("args")) {
        args((project.property("args") as String).split(' ').filter { it.isNotBlank() })
    }
    standardInput = System.`in`
}
