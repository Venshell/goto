package goto.server.api

import com.goto.memory.MemoryEngine
import com.goto.memory.entity.EntityStore
import com.goto.memory.model.MemoryKind
import com.goto.memory.model.MemoryStatus
import com.goto.memory.model.CorePeerId
import com.goto.memory.model.EntityId
import com.goto.memory.model.MemoryId
import io.ktor.http.HttpStatusCode
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.patch
import io.ktor.server.routing.delete
import io.ktor.server.routing.routing
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.add

private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

/**
 * M1 HTTP API（只读管理接口 + 手动触发）。M3 Compose 管理端消费同一契约。
 * 端点对齐 DESIGN.md §5 REST 列表的 M1 子集；M2-B 追加实体网络三端点。
 */
fun startApiServer(
    engine: MemoryEngine,
    messageStore: com.goto.memory.store.ports.MessageStore,
    port: Int,
    /** M2-B 实体网络；未装配（null）时实体端点返回 503。 */
    entityStore: EntityStore? = null,
) {
    val server = embeddedServer(CIO, port = port) {
        install(ContentNegotiation) { json(json) }
        routing {
            get("/api/status") {
                call.respond(buildJsonObject {
                    put("ok", true)
                    put("version", "0.1.0-M1")
                    put("vector_available", engine.searchIndex.vectorAvailable)
                })
            }
            get("/api/memories") {
                val peer = call.request.queryParameters["peer"] ?: ""
                val status = call.request.queryParameters["status"]?.let {
                    runCatching { MemoryStatus.valueOf(it.uppercase()) }.getOrNull()
                }
                val kind = call.request.queryParameters["kind"]?.let {
                    runCatching { MemoryKind.valueOf(it.uppercase()) }.getOrNull()
                }
                if (peer.isBlank()) {
                    call.respond(HttpStatusCode.BadRequest, buildJsonObject { put("error", "peer required") })
                    return@get
                }
                val memories = engine.listMemories(CorePeerId(peer), status, kind)
                val tags = engine.getTags(memories.map { it.id })
                call.respond(buildJsonObject {
                    put("ok", true)
                    putJsonArray("memories") {
                        memories.forEach { m ->
                            add(buildJsonObject {
                                put("id", m.id.value)
                                put("kind", m.kind.name.lowercase())
                                put("content", m.content)
                                put("confidence", m.confidence.name.lowercase())
                                put("status", m.status.name.lowercase())
                                put("importance", m.importance)
                                put("updated_at", m.updatedAt)
                                putJsonArray("tags") { tags[m.id]?.forEach { add(it) } }
                            })
                        }
                    }
                })
            }
            get("/api/memories/{id}") {
                val id = com.goto.memory.model.MemoryId(call.parameters["id"] ?: "")
                val (memory, sources, versions) = engine.explainMemory(id) ?: run {
                    call.respond(HttpStatusCode.NotFound, buildJsonObject { put("error", "not found") })
                    return@get
                }
                call.respond(buildJsonObject {
                    put("ok", true)
                    put("content", memory.content)
                    put("confidence", memory.confidence.name.lowercase())
                    put("kind", memory.kind.name.lowercase())
                    putJsonArray("sources") {
                        sources.forEach { s -> add(buildJsonObject {
                            put("message_id", s.messageId.value)
                            put("ts", s.ts)
                            put("excerpt", s.excerpt)
                        }) }
                    }
                    putJsonArray("versions") {
                        versions.forEach { v -> add(buildJsonObject {
                            put("version_no", v.versionNo)
                            put("content", v.content)
                            put("change_kind", v.changeKind)
                            put("change_note", v.changeNote)
                            put("created_at", v.createdAt)
                            put("actor", v.actor)
                        }) }
                    }
                })
            }
            get("/api/user/profile") {
                val peer = call.request.queryParameters["peer"] ?: ""
                if (peer.isBlank()) {
                    call.respond(HttpStatusCode.BadRequest, buildJsonObject { put("error", "peer required") })
                    return@get
                }
                val (stated, inferred) = engine.userProfile(CorePeerId(peer))
                call.respond(buildJsonObject {
                    put("ok", true)
                    putJsonArray("stated_facts") { stated.forEach { add(it) } }
                    putJsonArray("inferences") { inferred.forEach { add(it) } }
                })
            }

            // PATCH /api/memories/{id} —— 用户编辑（Inspector 修改，走版本链 actor=user）
            patch("/api/memories/{id}") {
                val id = com.goto.memory.model.MemoryId(call.parameters["id"] ?: "")
                val body = runCatching { call.receive<JsonObject>() }.getOrNull()
                val newContent = body?.get("content")?.jsonPrimitive?.content
                if (newContent.isNullOrBlank()) {
                    call.respond(HttpStatusCode.BadRequest, buildJsonObject { put("error", "content required") })
                    return@patch
                }
                val note = body["change_note"]?.jsonPrimitive?.content
                runCatching { engine.editMemory(id, newContent, note) }
                    .onSuccess {
                        call.respond(buildJsonObject { put("ok", true); put("id", id.value) })
                    }
                    .onFailure { e ->
                        call.respond(HttpStatusCode.NotFound, buildJsonObject { put("error", e.message ?: "not found") })
                    }
            }

            // DELETE /api/memories/{id} —— 软删（版本链 change_kind='retracted'）
            delete("/api/memories/{id}") {
                val id = com.goto.memory.model.MemoryId(call.parameters["id"] ?: "")
                runCatching { engine.deleteMemory(id) }
                    .onSuccess { call.respond(buildJsonObject { put("ok", true); put("id", id.value) }) }
                    .onFailure { e ->
                        call.respond(HttpStatusCode.NotFound, buildJsonObject { put("error", e.message ?: "not found") })
                    }
            }

            // GET /api/memories/{id}/usage —— 调用历史（Inspector「被调用历史」页）
            get("/api/memories/{id}/usage") {
                val id = com.goto.memory.model.MemoryId(call.parameters["id"] ?: "")
                val usage = engine.usageHistory(id)
                call.respond(buildJsonObject {
                    put("ok", true)
                    putJsonArray("usage") {
                        usage.forEach { u -> add(buildJsonObject {
                            put("used_in", u.usedIn)
                            put("score", u.score)
                            put("ts", u.ts)
                        }) }
                    }
                })
            }

            // GET /api/export/markdown?peer= —— 记忆导出（可读/可迁移，DESIGN.md §3 与原则 8）
            get("/api/export/markdown") {
                val peer = call.request.queryParameters["peer"] ?: ""
                if (peer.isBlank()) {
                    call.respond(HttpStatusCode.BadRequest, buildJsonObject { put("error", "peer required") })
                    return@get
                }
                val memories = engine.listMemories(CorePeerId(peer), status = null, kind = null)
                val tags = engine.getTags(memories.map { it.id })
                val md = buildString {
                    appendLine("# goto 记忆导出")
                    appendLine()
                    appendLine("> 导出时间：${java.time.Instant.ofEpochMilli(System.currentTimeMillis())}  ")
                    appendLine("> Peer：$peer  ")
                    appendLine("> 记忆条数：${memories.size}")
                    appendLine()
                    for (kind in listOf("semantic", "episodic", "procedural", "user_model")) {
                        val group = memories.filter { it.kind.name.lowercase() == kind }
                        if (group.isEmpty()) continue
                        appendLine("## $kind")
                        appendLine()
                        for (m in group) {
                            val mTags = tags[m.id]?.joinToString(", ") ?: ""
                            appendLine("### ${m.id.value}")
                            appendLine("- 内容：${m.content}")
                            appendLine("- 可信度：${m.confidence.name.lowercase()}  状态：${m.status.name.lowercase()}  重要度：${m.importance}")
                            if (mTags.isNotBlank()) appendLine("- 标签：$mTags")
                            appendLine("- 创建：${java.time.Instant.ofEpochMilli(m.createdAt)}  更新：${java.time.Instant.ofEpochMilli(m.updatedAt)}")
                            appendLine()
                        }
                    }
                }
                call.response.headers.append(HttpHeaders.ContentDisposition, "attachment; filename=\"goto-memory-export.md\"")
                call.respondText(md, ContentType.Text.Plain)
            }
            get("/api/sessions") {
                val peer = call.request.queryParameters["peer"] ?: ""
                if (peer.isBlank()) {
                    call.respond(HttpStatusCode.BadRequest, buildJsonObject { put("error", "peer required") })
                    return@get
                }
                val sessions = messageStore.listSessions().filter { it.peerId.value == peer }
                call.respond(buildJsonObject {
                    put("ok", true)
                    putJsonArray("sessions") {
                        sessions.forEach { s -> add(buildJsonObject {
                            put("id", s.id.value)
                            put("state", s.state)
                            put("started_at", s.startedAt)
                            put("last_msg_at", s.lastMsgAt)
                            put("summary", s.summary)
                        }) }
                    }
                })
            }
            get("/api/sessions/{id}/messages") {
                val id = com.goto.memory.model.SessionId(call.parameters["id"] ?: "")
                val messages = engine.messageStore.getSessionMessages(id)
                call.respond(buildJsonObject {
                    put("ok", true)
                    putJsonArray("messages") {
                        messages.forEach { m -> add(buildJsonObject {
                            put("id", m.id.value)
                            put("direction", m.direction)
                            put("msg_type", m.msgType)
                            put("content", m.content)
                            put("ts", m.ts)
                        }) }
                    }
                })
            }
            post("/api/sessions/{id}/extract") {
                val id = com.goto.memory.model.SessionId(call.parameters["id"] ?: "")
                val force = call.request.queryParameters["force"] == "true"
                engine.triggerManualExtract(id, force)
                call.respond(buildJsonObject { put("ok", true) })
            }

            // POST /api/backfill-embeddings —— 手动触发向量回填（配置 embedding 后补齐历史记忆）
            post("/api/backfill-embeddings") {
                val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 100
                val n = engine.backfillEmbeddings(limit)
                call.respond(buildJsonObject {
                    put("ok", true)
                    put("embedded", n)
                    put("vector_available", engine.searchIndex.vectorAvailable)
                })
            }

            // GET /api/search?peer=&q= —— 检索调试（查看分数明细，验证语义/全文/时间各通道）
            get("/api/search") {
                val peer = call.request.queryParameters["peer"] ?: ""
                val q = call.request.queryParameters["q"] ?: ""
                if (peer.isBlank() || q.isBlank()) {
                    call.respond(HttpStatusCode.BadRequest, buildJsonObject { put("error", "peer and q required") })
                    return@get
                }
                val hits = engine.retrieve(
                    com.goto.memory.model.RetrievalQuery(
                        peerId = CorePeerId(peer),
                        queryText = q,
                        topN = call.request.queryParameters["limit"]?.toIntOrNull() ?: 8,
                    ),
                    usedIn = "inspection",
                )
                call.respond(buildJsonObject {
                    put("ok", true)
                    put("vector_available", engine.searchIndex.vectorAvailable)
                    putJsonArray("hits") {
                        hits.forEach { h ->
                            add(buildJsonObject {
                                put("id", h.memory.id.value)
                                put("content", h.memory.content)
                                put("score", h.score)
                                putJsonObject("breakdown") {
                                    put("semantic", h.breakdown.semantic)
                                    put("fts", h.breakdown.fts)
                                    put("time", h.breakdown.time)
                                    put("importance", h.breakdown.importance)
                                }
                            })
                        }
                    }
                })
            }

            // ==================== M2-B 实体网络（DESIGN.md §3.2/§5） ====================

            // GET /api/entities?peer=&query= —— 实体列表/搜索
            get("/api/entities") {
                val store = entityStore ?: run {
                    call.respond(HttpStatusCode.ServiceUnavailable, buildJsonObject { put("error", "entity store not configured") })
                    return@get
                }
                val peer = call.request.queryParameters["peer"] ?: ""
                if (peer.isBlank()) {
                    call.respond(HttpStatusCode.BadRequest, buildJsonObject { put("error", "peer required") })
                    return@get
                }
                val query = call.request.queryParameters["query"] ?: ""
                val entities = store.findByName(CorePeerId(peer), query)
                call.respond(buildJsonObject {
                    put("ok", true)
                    putJsonArray("entities") {
                        entities.forEach { e -> add(buildJsonObject {
                            put("id", e.id.value)
                            put("name", e.name)
                            put("type", e.type)
                            putJsonArray("aliases") { e.aliases.forEach { add(it) } }
                            put("summary", e.summary)
                            put("created_at", e.createdAt)
                        }) }
                    }
                })
            }

            // GET /api/entities/{id}/neighbors —— 关系邻接图（节点 + 边）
            get("/api/entities/{id}/neighbors") {
                val store = entityStore ?: run {
                    call.respond(HttpStatusCode.ServiceUnavailable, buildJsonObject { put("error", "entity store not configured") })
                    return@get
                }
                val graph = store.neighbors(EntityId(call.parameters["id"] ?: ""))
                    ?: run {
                        call.respond(HttpStatusCode.NotFound, buildJsonObject { put("error", "not found") })
                        return@get
                    }
                call.respond(buildJsonObject {
                    put("ok", true)
                    putJsonObject("center") { nodeJson(graph.center) }
                    putJsonArray("nodes") { graph.nodes.forEach { add(nodeJson(it)) } }
                    putJsonArray("edges") {
                        graph.edges.forEach { e -> add(buildJsonObject {
                            put("from", e.fromEntity.value)
                            put("to", e.toEntity.value)
                            put("relation", e.relation)
                            put("evidence_memory", e.evidenceMemory?.value)
                            put("updated_at", e.updatedAt)
                        }) }
                    }
                })
            }

            // GET /api/memories/{id}/entities —— 一条记忆关联的实体
            get("/api/memories/{id}/entities") {
                val store = entityStore ?: run {
                    call.respond(HttpStatusCode.ServiceUnavailable, buildJsonObject { put("error", "entity store not configured") })
                    return@get
                }
                val entities = store.entitiesOfMemory(MemoryId(call.parameters["id"] ?: ""))
                call.respond(buildJsonObject {
                    put("ok", true)
                    putJsonArray("entities") {
                        entities.forEach { e -> add(buildJsonObject {
                            put("id", e.id.value)
                            put("name", e.name)
                            put("type", e.type)
                            putJsonArray("aliases") { e.aliases.forEach { add(it) } }
                            put("summary", e.summary)
                        }) }
                    }
                })
            }
        }
    }
    println("goto API server on :$port")
    server.start(wait = true)
}

/** 实体节点 → JSON（neighbors/entities 端点共用）。 */
private fun nodeJson(e: com.goto.memory.entity.EntityNode): JsonObject =
    buildJsonObject {
        put("id", e.id.value)
        put("name", e.name)
        put("type", e.type)
        putJsonArray("aliases") { e.aliases.forEach { add(it) } }
        put("summary", e.summary)
        put("created_at", e.createdAt)
    }
