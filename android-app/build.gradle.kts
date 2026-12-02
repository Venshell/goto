plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization) // M3-B：DTO @Serializable
}

// Kotlin 2.4 已移除 kotlinOptions，统一用 compilerOptions。
// 目标与上面的 compileOptions 保持一致（17），否则 AGP 会报
// "Inconsistent JVM Target Compatibility Between Java and Kotlin Tasks"。
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

android {
    // namespace 规避 Java 保留字 goto（AGP 强制 javac 校验）；Kotlin 包名 goto.app 不动（契约路径 src/main/java/goto/app/）
    namespace = "goto_.app"
    compileSdk = 37
    compileSdkMinor = 2

    defaultConfig {
        applicationId = "goto_.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += setOf("META-INF/AL2.0", "META-INF/LGPL2.1")
    }

    lint {
        abortOnError = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // 领域模块（android 变体）：channel-api/channel-ilink/commonMain 面 + core（驱动工厂）
    implementation(project(":channel-api"))
    implementation(project(":channel-ilink"))
    implementation(project(":core"))
    // server 的 android 变体当前为空壳（Assembly 被 JDBC-only 存储层阻断，见 server/build.gradle.kts），
    // 保留依赖以便内嵌恢复后直接挂接
    implementation(project(":server"))

    // Compose 管理端（M3-B 接管 UI；无版本条目随 BOM 对齐）
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.activity.compose)
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.material3)
    implementation(libs.navigation.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.compose.material.icons) // 底部导航/语义图标（ Psychology/Hub/Timeline 等 extended 集）

    // 渠道/网络：iLink adapter（CIO）+ M3-B ApiClient（ContentNegotiation/kotlinx-json；
    // 引擎沿用 CIO——纯 JVM 在 Android 可用，与 server 内嵌 CIO 对齐）
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.zxing.core) // 离线二维码生成（手机端 iLink 登录）

    // MIUIX（MIUI/HyperOS 设计语言）
    implementation(libs.miuix.ui)
    implementation(libs.miuix.preference)
    implementation(libs.miuix.icons.symbol)
    implementation(libs.miuix.nav)
    implementation(libs.miuix.squircle)
}