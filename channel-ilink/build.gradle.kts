plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.library)
}

kotlin {
    jvm()
    androidTarget()

    // K2.1：默认层级模板自动应用。平台面（PlatformFiles/nowEpochMs/nowIsoUtc/AesEcb/md5Hex/
    // HttpResponse.readRawBytes）由 jvmMain/PlatformJvm.kt 与 androidMain/PlatformAndroid.kt 各自 actual。

    sourceSets {
        commonMain.dependencies {
            implementation(project(":channel-api"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.cio)
            implementation(libs.ktor.client.json)
            implementation(libs.ktor.client.logging)
            implementation(libs.kermit)
        }
        jvmMain.dependencies {
            // AES-ECB 用 JDK 自带 javax.crypto，无额外依赖
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}

android {
    // namespace 规避 Java 保留字 goto（AGP 强制 javac 校验）；Kotlin 包名 goto.channel.ilink 不动
    namespace = "goto_.channel.ilink"
    compileSdk = 36
    defaultConfig {
        minSdk = 26
    }
    lint {
        abortOnError = false
    }
}

// JVM 工具运行任务（KMP 不兼容 application 插件，用 JavaExec 桥接）：
//   gradle :channel-ilink:runTools                 # 默认 echo（EchoBot）
//   gradle :channel-ilink:runTools -Pargs=login    # QR 登录 CLI
//   gradle :channel-ilink:runTools -PmainClass=<fqcn>  # 覆盖入口（预留）
val toolsMainClass: String = (project.findProperty("mainClass") as String?)
    ?: "goto.channel.ilink.tools.IlinkToolsKt"

val jvmMainCompilation = kotlin.targets.getByName("jvm").compilations.getByName("main")

tasks.register<JavaExec>("runTools") {
    group = "run"
    description = "Run goto iLink tools: echo (EchoBot, default) or login (QrLoginCli)"
    dependsOn(jvmMainCompilation.compileTaskProvider)
    classpath(jvmMainCompilation.runtimeDependencyFiles, jvmMainCompilation.output.allOutputs)
    mainClass.set(toolsMainClass)
    if (project.hasProperty("args")) {
        args((project.property("args") as String).split(' ').filter { it.isNotBlank() })
    }
    standardInput = System.`in`
}
