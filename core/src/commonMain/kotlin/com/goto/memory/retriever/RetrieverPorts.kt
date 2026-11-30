package com.goto.memory.retriever

/**
 * 检索侧补充端口（RetrieverPorts.kt）。
 *
 * S 的 store/ports（MemoryStore / SearchIndexStore）已落地，HybridRetriever 直接依赖它们；
 * 本文件仅保留一处 S 端口尚未覆盖的能力：mark_conflict 冲突对查询。
 * （MEMORY-DESIGN §3.4：冲突关联的 M1 落点是 memory_entities(role=contradicts) 或 change_note，
 *  M2 正式化为 entity_edges；MemoryStore 端口暂未暴露该查询，故由 retriever 侧声明最小接口，
 *  待 S/M2 提供正式查询后以适配器收敛。）
 */
interface ConflictLookupPort {
    /** 与 [memoryId] 双向关联的冲突记忆 id 列表（mark_conflict 标注，§3.4/§4 冲突共现）。 */
    suspend fun findConflictIds(memoryId: String): List<String>
}
