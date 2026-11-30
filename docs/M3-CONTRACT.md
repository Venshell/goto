# M3 实现契约（Compose 管理端 + Android 内嵌模式）

M0-M2 已交付。M3 范围（DESIGN.md §6 第三阶段）：

1. **android-app 模块**：Jetpack Compose 管理端（Material 3）
2. **内嵌模式**：Android App 内嵌 goto server（同一套 core/gateway/server 代码）+ iLink 前台服务
3. **自动遗忘归档**（M3 记忆维护）：importance 衰减、长期未用归档

## 前置事实
- Android SDK：platforms android-34/36/36.1/37.0，build-tools 36.0.0，cmdline-tools latest
- 用户未装 Android Studio Gradle 插件版本偏好——用 AGP 8.7.x（兼容 Gradle 8.10.2）
- compose-bom 2024.xx + Kotlin 2.1.20（compose-compiler 已随 Kotlin 内置）
- core/gateway/server 当前是 KMP jvm() 目标——**Android 内嵌需要给这三个模块加 androidTarget()**
  （SQLDelight 已引 android-driver 依赖；Ktor server 在 Android 可用 CIO engine）

## 分工

### 实现者 M3-A：KMP Android 化 + 内嵌服务器
```
（改）core/build.gradle.kts、gateway/build.gradle.kts、server/build.gradle.kts
    → 加 androidTarget()（compileSdk 36 / minSdk 26），jvm() 保留
    → jvmTest 不动；Android 单测推迟到 android-app 里跑
（改）core/src/androidMain/kotlin/com/goto/memory/store/DriverFactory.android.kt
    → Android SQLite 驱动工厂：SQLDelight AndroidSqliteDriver + FTS5/trigram 说明
    → **关键决策（MEMORY-DESIGN §2.4）**：Android 不用系统 SQLite——
      但引入自编译 .so 超出本轮范围；先用 AndroidSqliteDriver（系统 SQLite，
      API 26+ 自带 FTS5；trigram 需要 SQLite ≥3.34 = API 30+；API 26-29 降级 unicode61）
      记 schema_meta.fts_tokenizer 实际值；检索层已有 <3 字符 LIKE 回退兜底
（改）channel-ilink/build.gradle.kts → androidTarget() 也加上（前台服务要用）
（新）android-app/src/main/java/goto/app/service/GotoForegroundService.kt
    → 前台服务：启动 Assembly（dataDir = context.filesDir/goto）+ adapter.start + 常驻通知
（新）android-app/src/main/java/goto/app/AppContainer.kt
    → Application 级 DI 容器：Assembly 单例、config 读取
```

### 实现者 M3-B：Compose 管理端 UI
```
android-app/
  build.gradle.kts           # AGP 8.7.3 + compose multiplatform 不用（纯 android compose）
                             #   compose-bom 2024.12.01、material3、navigation-compose、coil（如需）
  src/main/AndroidManifest.xml
  src/main/java/goto/app/
    MainActivity.kt          # 单 Activity + NavHost
    ui/theme/                # Material3 主题
    screens/
      HomeScreen.kt          # 状态总览：渠道连接/模型/记忆数/向量可用（GET /api/status）
      MemoryListScreen.kt    # 记忆浏览/搜索（GET /api/memories）+ 筛选（kind/status chips）
      MemoryDetailScreen.kt  # 详情：来源/版本链/冲突（GET /api/memories/{id}）
      TimelineScreen.kt      # 会话列表+消息回放（GET /api/sessions, /api/sessions/{id}/messages）
      EntityGraphScreen.kt   # 实体列表+邻接（GET /api/entities...）M3 简单列表+详情
      ProfileScreen.kt       # 用户画像（GET /api/user/profile）
      SettingsScreen.kt      # 服务器地址配置（本机内嵌 or 远程）+ 登录入口（WebView/外扫）
    data/
      ApiClient.kt           # ktor-client；BaseUrl 可配（127.0.0.1:8718 内嵌 / 远程）
      Models.kt              # API 响应 DTO（kotlinx.serialization）
```
要点：
- API 契约以 server/.../api/ApiServer.kt 现有端点为准（不要发明新端点；缺的去改 ApiServer 加）
- 管理端**只连 HTTP**（DESIGN.md 不变量：UI 与形态无关），内嵌模式 BaseUrl=127.0.0.1:8718
- 单人自用：无登录页，Settings 存 BaseUrl 即可

### 实现者 M3-C：记忆维护（自动遗忘/归档，core）
```
core/src/commonMain/kotlin/com/goto/memory/maintenance/
  MaintenanceJob.kt          # §MEMORY-DESIGN §3.5 T2 MaintenanceJob + DESIGN.md §6 第三阶段：
                             #   1) unembedded 回填（backfillEmbeddings 已有，周期调用封装）
                             #   2) 自动归档：status=active 且 last_used_at 距今 > archive_days(180)
                             #      且 importance < 0.5 → status=archived（版本链记 change_kind=maintenance）
                             #   3) FTS rebuild 自检（低频）
  MemoryStore 追加查询       # findArchiveCandidates(nowMs, minIdleDays, maxImportance)
（改）server/Main.kt         # Assembly.startupMaintenance 挂 MaintenanceJob 到 sweep 周期
测试：归档候选筛选、归档版本链写入、unembedded 回填调用计数（fake embedding）
```

## 公共约定
- M3-A 先行改 build.gradle.kts（androidTarget 会影响全模块编译），M3-B/C 随后——
  实际执行顺序：A 完成后 B、C 并行
- 编译验证：
  $env:ANDROID_HOME="C:\Users\Vens_\AppData\Local\Android\Sdk"
  $env:JAVA_HOME="C:\Program Files\Eclipse Adoptium\jdk-21.0.12.101-hotspot"
  F:\tools\gradle\gradle-8.10.2\bin\gradle.bat build --console=plain
- local.properties 写 sdk.dir（A 负责）
- 版本目录 gradle/libs.versions.toml 加 AGP/compose 依赖（A 负责版本条目，B 引用）
- 编译错误来自他人目录：报告不改
