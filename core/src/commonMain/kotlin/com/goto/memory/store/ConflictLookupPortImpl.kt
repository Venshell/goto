package com.goto.memory.store

import com.goto.memory.model.MemoryId
import com.goto.memory.retriever.ConflictLookupPort
import com.goto.memory.store.ports.MemoryStore

/**
 * ConflictLookupPort 正式实现（M2-CONTRACT：落点 memory_entities(role='contradicts')
 * 双向查询，适配器放 store 层）。宿主装配：`ConflictLookupPortImpl(memoryStore)`。
 *
 * 基于 [MemoryStore.findConflictingIds] 端口方法而非具体 JDBC/Android 类，
 * 故放在 commonMain——两平台共用同一份实现，fake store 测试亦可复用。
 */
class ConflictLookupPortImpl(
    private val store: MemoryStore,
) : ConflictLookupPort {
    override suspend fun findConflictIds(memoryId: String): List<String> =
        store.findConflictingIds(MemoryId(memoryId)).map { it.value }
}
