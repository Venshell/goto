package goto.server

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * goto 运行配置（DESIGN.md §3.4：config.json 不进 SQLite，经 PUT /api/config 热生效的设计预留——
 * M1/M2 先落文件加载与环境变量覆盖，热生效接口随管理端设置页一起交付）。
 *
 * 优先级：环境变量 > config.json > 默认值。
 * 文件位置：{dataDir}/config.json；不存在时创建样例（注释字段留默认值）。
 */
@Serializable
data class AppConfig(
    /** LLM（OpenAI 兼容 chat/completions）。 */
    val llm: LlmSection = LlmSection(),
    /** Embedding（可选；不配则 FTS-only 检索，L1 降级）。 */
    val embedding: EmbeddingSection? = null,
    /** 向量索引（sqlite-vec 扩展；不配路径则自动降级 L2）。 */
    val vector: VectorSection = VectorSection(),
    /** Gateway 阈值（Q11 分段/compact/注入）。 */
    val gateway: GatewaySection = GatewaySection(),
    /** 记忆维护（M3 自动归档）。 */
    val maintenance: MaintenanceSection = MaintenanceSection(),
    /** API 端口。 */
    val apiPort: Int = 8718,
) {
    @Serializable
    data class LlmSection(
        val baseUrl: String = "https://api.deepseek.com/v1",
        val apiKey: String = "",
        val model: String = "deepseek-chat",
        val temperature: Double? = null,
    )

    @Serializable
    data class EmbeddingSection(
        val baseUrl: String,
        val apiKey: String,
        val model: String,
        val dim: Int = 768,
    )

    /** 向量索引配置（sqlite-vec 可加载库）。 */
    @Serializable
    data class VectorSection(
        /** vec0 扩展库绝对路径（Windows: vec0.dll；Linux: vec0.so）。空 = 不启用。 */
        val extensionPath: String? = null,
        /** 向量维度（须与 embedding 模型的输出维度一致）。 */
        val dim: Int = 768,
    )

    @Serializable
    data class GatewaySection(
        /** 活跃→保温（Q11：5min）。 */
        val warmGapMinutes: Long = 5,
        /** 保温→归档（Q11：1h）。 */
        val archiveGapMinutes: Long = 60,
        /** compact 触发消息数。 */
        val compactThresholdMessages: Int = 20,
        /** 上下文注入检索条数。 */
        val retrievalTopN: Int = 8,
        /** 人格模板名（M3 设置页可选，默认内置）。 */
        val persona: String = "default",
    )

    @Serializable
    data class MaintenanceSection(
        /** 自动归档：闲置天数阈值。 */
        val archiveDays: Long = 180,
        /** 自动归档：importance 上限（低于此值才归档）。 */
        val maxImportance: Float = 0.5f,
    )

    companion object {
        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            prettyPrint = true
            encodeDefaults = true
        }

        /** 加载 {dataDir}/config.json；不存在则写出样例文件并返回默认值。 */
        fun load(dataDir: String): AppConfig {
            val path: Path = Paths.get(dataDir, "config.json")
            if (!Files.exists(path)) {
                runCatching {
                    Files.createDirectories(path.parent)
                    Files.writeString(path, sample)
                }
                return AppConfig()
            }
            return runCatching {
                json.decodeFromString(serializer(), Files.readString(path))
            }.getOrElse { e ->
                println("config.json 解析失败（使用默认值）：${e.message}")
                AppConfig()
            }
        }

        val sample: String = """
            {
              "llm": {
                "baseUrl": "https://api.deepseek.com/v1",
                "apiKey": "在此填入你的 API Key（或用环境变量 GOTO_LLM_API_KEY）",
                "model": "deepseek-chat"
              },
              "embedding": null,
              "vector": {
                "extensionPath": null,
                "dim": 768
              },
              "gateway": {
                "warmGapMinutes": 5,
                "archiveGapMinutes": 60,
                "compactThresholdMessages": 20,
                "retrievalTopN": 8
              },
              "maintenance": {
                "archiveDays": 180,
                "maxImportance": 0.5
              },
              "apiPort": 8718
            }
        """.trimIndent()
    }
}
