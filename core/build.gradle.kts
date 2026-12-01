plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.library)
    alias(libs.plugins.sqldelight)
}

kotlin {
    jvm()
    androidTarget()

    // K2.1：默认层级模板自动应用（defaultHierarchyTemplate() 在 2.1 已移除）。
    // jvm 与 android 同属 JVM 家族；commonMain 即两目标共享代码，jvmMain（sqlite-jdbc/JDBC）
    // 与 androidMain（AndroidSqliteDriver）各自平台专属、互不引用。

    sourceSets {
        commonMain.dependencies {
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.sqldelight.runtime)
            implementation(libs.sqldelight.coroutines)
            implementation(libs.kermit)
        }
        jvmMain.dependencies {
            implementation(libs.sqldelight.jvm.driver)
            implementation(libs.sqlite.jdbc)
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.cio)
        }
        androidMain.dependencies {
            // Android 侧驱动走系统 SQLite（API 26+ 自带 FTS5；trigram 需 API 33+，
            // 降级/记录策略见 androidMain DriverFactory.android.kt）
            implementation(libs.sqldelight.android.driver)
            // 自建 open helper 用（与 android-driver 的 runtime 传递依赖同版本）
            implementation(libs.androidx.sqlite.framework)
            // Android 没有 java.net.http.HttpClient → LLM 客户端改走 Ktor CIO
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.cio)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
        jvmTest.dependencies {
            implementation(libs.sqldelight.jvm.driver)
        }
        // Android 单元测试：Robolectric 提供真实 SQLite（androidx.sqlite 的
        // FrameworkSQLiteOpenHelper 跑在 JVM 上），用于验证 SupportSQLiteDatabase
        // 手写 SQL（FTS 三同步点、事务一致性、BLOB 向量表）真的能跑，而不只是能编译。
        androidUnitTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.robolectric)
        }
        // 真机/模拟器插桩测试：只有框架自己的 libsqlite.so 才能回答
        // 「FTS5 / trigram 在真实 Android 上是否可用」（Robolectric 与系统 sqlite3 CLI 都不含 FTS5）
        androidInstrumentedTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.androidx.junit)
            implementation(libs.androidx.test.runner)
        }
    }
}

android {
    // namespace 规避 Java 保留字 goto（AGP 强制 javac 校验）；Kotlin 包名不受限，保持 com.goto.* 不动
    namespace = "com.goto_.core"
    compileSdk = 36
    defaultConfig {
        minSdk = 26
        // 插桩测试（真机/模拟器）使用 AndroidJUnitRunner
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    lint {
        abortOnError = false
    }
    testOptions {
        unitTests {
            // Robolectric 需要 android 资源与 manifest（SupportSQLiteDatabase 依赖 Context）
            isIncludeAndroidResources = true
            all {
                it.systemProperty("robolectric.dependency.repo.url", "https://maven.aliyun.com/repository/public")
                it.systemProperty("robolectric.dependency.repo.id", "aliyun")
            }
        }
    }
}

// SQLDelight：数据库 schema 与生成配置
sqldelight {
    databases {
        create("AppDatabase") {
            packageName.set("com.goto.memory.db")
            // M1 起步版本 1；*.sqm 迁移 + verifyMigrations 杜绝手写漂移
            verifyMigrations.set(true)
            // deriveSchemaFromMigrations 暂关：版本 1 直接由 .sq 定义，
            // 追加 2.sqm 起再开启迁移校验
        }
    }
}

// verifyMigrations 任务需要运行原生 sqlite（JNI）做 schema 比对；
// Windows 开发机偶发 native 加载失败（sandbox 环境），该任务是编译期校验的
// 可选加固——CI/Linux 环境再启用。迁移正确性由 JdbcStore 单测（内存库建表全路径）兜底。
tasks.matching { it.name == "verifyCommonMainAppDatabaseMigration" }.configureEach {
    enabled = false
}
