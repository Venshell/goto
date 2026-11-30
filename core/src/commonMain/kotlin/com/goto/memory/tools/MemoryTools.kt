package com.goto.memory.tools

import com.goto.memory.llm.ToolDefinition
import com.goto.memory.llm.ToolFunction

/**
 * Memory Tools JSON Schema（MEMORY-DESIGN §6 原文照搬；OpenAI 兼容 tools 数组格式，Q3 底座）。
 * description 即行为约束，中文书写。core 提供定义，不组装人格相关 prompt（Q9）。
 * 由 gateway 装配进 ChatRequest。
 */
object MemoryTools {

    val MEMORY_SAVE: ToolDefinition = ToolDefinition(
        type = "function",
        function = ToolFunction(
            name = "memory_save",
            description = "保存一条关于用户的长期记忆。仅当用户用第一人称明确表达了稳定的事实、偏好或观点时调用；需要推理才能得出的结论、一次性事务性内容、不确定的内容一律禁止调用。不得把你的推测写进 content。保存后会经过系统校验与查重，可能被合并或丢弃。",
            parametersJson = """
                {
                  "type": "object",
                  "additionalProperties": false,
                  "required": ["content", "kind", "tags"],
                  "properties": {
                    "content": {
                      "type": "string",
                      "minLength": 2,
                      "maxLength": 120,
                      "description": "记忆内容：以用户为主体的第三人称单句陈述，如「用户对花生过敏」。必须忠实于用户原话，不得添加推断。"
                    },
                    "kind": {
                      "type": "string",
                      "enum": ["episodic", "semantic", "procedural", "user_model"],
                      "description": "episodic=经历的事件；semantic=提炼的事实/观点；procedural=做事方式与习惯；user_model=性格画像（慎用）。"
                    },
                    "tags": {
                      "type": "array",
                      "items": { "type": "string" },
                      "minItems": 1,
                      "maxItems": 5,
                      "description": "1~5 个可复用短标签，如 [\"健康\", \"饮食\"]。"
                    }
                  }
                }
            """.trimIndent(),
        ),
    )

    val MEMORY_SEARCH: ToolDefinition = ToolDefinition(
        type = "function",
        function = ToolFunction(
            name = "memory_search",
            description = "在长期记忆库中做语义+全文混合检索。用于回答「用户之前说过/经历过什么」类问题，或核对某个想法是否已有相关记忆。返回按相关度排序的记忆列表，含内容、类型、可靠程度与时间。普通闲聊不要调用。",
            parametersJson = """
                {
                  "type": "object",
                  "additionalProperties": false,
                  "required": ["query"],
                  "properties": {
                    "query": {
                      "type": "string",
                      "minLength": 1,
                      "maxLength": 200,
                      "description": "检索问题或关键词，自然语言即可。"
                    },
                    "kind": {
                      "type": "string",
                      "enum": ["episodic", "semantic", "procedural", "user_model"],
                      "description": "可选，限定记忆类型。"
                    },
                    "limit": {
                      "type": "integer",
                      "minimum": 1,
                      "maximum": 20,
                      "default": 5,
                      "description": "返回条数上限。"
                    }
                  }
                }
            """.trimIndent(),
        ),
    )

    val MEMORY_ABOUT_USER: ToolDefinition = ToolDefinition(
        type = "function",
        function = ToolFunction(
            name = "memory_about_user",
            description = "查询用户画像摘要：身份背景、长期偏好、日常习惯、观点历史、重要人际关系。在需要个性化回复、开场破冰、回顾用户近况时使用。无参数调用返回整体画像；给定 aspect 则返回该侧面的细节、相关记忆与来源。",
            parametersJson = """
                {
                  "type": "object",
                  "additionalProperties": false,
                  "properties": {
                    "aspect": {
                      "type": "string",
                      "maxLength": 50,
                      "description": "可选侧面，如：身份背景 / 兴趣偏好 / 日常习惯 / 观点历史 / 人际关系 / 健康。留空返回整体画像。"
                    }
                  }
                }
            """.trimIndent(),
        ),
    )

    val MEMORY_PROVENANCE: ToolDefinition = ToolDefinition(
        type = "function",
        function = ToolFunction(
            name = "memory_provenance",
            description = "追溯一条记忆的来源：它来自哪些原始消息、经历过哪些版本变化、是事实还是推断。当用户质疑「你为什么认为/记得…」，或你在引用某条记忆前需要核实依据时调用。",
            parametersJson = """
                {
                  "type": "object",
                  "additionalProperties": false,
                  "required": ["memory_id"],
                  "properties": {
                    "memory_id": {
                      "type": "string",
                      "minLength": 1,
                      "description": "memory_search / memory_about_user 结果中返回的记忆 ID。"
                    }
                  }
                }
            """.trimIndent(),
        ),
    )

    /** 全部四个工具（gateway 装配用）。 */
    val ALL: List<ToolDefinition> = listOf(MEMORY_SAVE, MEMORY_SEARCH, MEMORY_ABOUT_USER, MEMORY_PROVENANCE)
}
