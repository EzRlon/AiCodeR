package com.aicode.feature.agent.domain.engine

import com.aicode.feature.agent.domain.workflow.AgentEvent
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull

/**
 * ACP session/update 事件 → [AgentEvent] 翻译器（纯逻辑，单测直测）。
 *
 * dsh-acp 的事件载荷（params.update 或 params 本体，见 [AcpUpdate.kind] 双兼容）：
 * - `agent_message_chunk` / `agent_thought_chunk`：content 为 ContentBlock（text/image…），
 *   文本块增量下发，与 headless 的「text 整段到达」不同——这里按 delta 语义发
 *   AssistantDelta / ReasoningDelta；回合收尾时桥层再以 AssistantText 落整段（与 Codex 桥同构）。
 * - `tool_call`：新工具调用（toolCallId/title/name/status），发 ToolCallStarted；
 * - `tool_call_update`：status=completed/failed 时发 ToolCallFinished（content 数组取文本拼接）；
 * - `usage_update`：used/size/cost——累计上下文用量，映射为整轮 AssistantText 用量承载；
 * - `plan*`/`compaction_*`/`current_mode_update` 等：App 无对应 UI 镜像，忽略。
 *
 * 会话 id：ACP 侧 session/new 响应返回 sessionId，桥层已直接落映射；update 事件不带会话 id。
 */
internal object AcpEventTranslator {

    /** 翻译一条 session/update 载荷。返回空列表 = 忽略该事件。 */
    fun translate(update: AcpUpdate, acc: DeepSeekEventTranslator.TurnAccumulator): List<AgentEvent> {
        val payload = update.payload ?: return emptyList()
        return when (update.kind) {
            "agent_message_chunk" -> {
                val text = contentText(payload) ?: return emptyList()
                acc.hadText = true
                acc.assistant.append(text)
                listOf(AgentEvent.AssistantDelta(accumulated = acc.assistant.toString()))
            }
            "agent_thought_chunk" -> {
                val text = contentText(payload) ?: return emptyList()
                acc.reasoning.append(text)
                listOf(AgentEvent.ReasoningDelta(accumulated = acc.reasoning.toString()))
            }
            "tool_call" -> {
                val id = payload.str("toolCallId") ?: return emptyList()
                val name = payload.str("name") ?: payload.str("title") ?: "tool"
                acc.toolNames[id] = name
                acc.pendingToolCalls.addLast(id)
                val argsPreview = payload["rawInput"]?.toString() ?: payload.str("title") ?: ""
                listOf(AgentEvent.ToolCallStarted(id = id, toolName = name, argsPreview = argsPreview.take(400)))
            }
            "tool_call_update" -> {
                val id = payload.str("toolCallId") ?: return emptyList()
                val status = payload.str("status") ?: return emptyList()
                if (status != "completed" && status != "failed") return emptyList()
                acc.pendingToolCalls.remove(id)
                val toolName = acc.toolNames[id] ?: payload.str("name") ?: payload.str("title") ?: "tool"
                val resultText = payload.contentArrayText().take(2000)
                // send_file 交付物由桥层在 translate 之后统一 drain 补挂（桥持有 deliveryRegistry）
                val attachments: List<com.aicode.feature.agent.presentation.AgentAttachment> = emptyList()
                listOf(
                    AgentEvent.ToolCallFinished(
                        id = id,
                        toolName = toolName,
                        result = resultText,
                        isError = status == "failed",
                        attachments = attachments
                    )
                )
            }
            else -> emptyList()
        }
    }

    /** chunk 载荷的 content 字段（ContentBlock 或 ContentBlock 数组）→ 文本。 */
    private fun contentText(payload: JsonObject): String? {
        val content = payload["content"] ?: return null
        return when (content) {
            is JsonObject -> content.str("text")
            is kotlinx.serialization.json.JsonArray ->
                content.filterIsInstance<JsonObject>().mapNotNull { it.str("text") }
                    .joinToString("").ifBlank { null }
            else -> null
        }
    }

    /** tool_call_update 的 content 数组（ToolCallContent：content/diff/terminal）→ 文本。 */
    private fun JsonObject.contentArrayText(): String {
        val arr = this["content"] as? kotlinx.serialization.json.JsonArray ?: return ""
        return arr.filterIsInstance<JsonObject>().joinToString("\n") { block ->
            when (block.str("type")) {
                "content" -> (block["content"] as? JsonObject)?.str("text")
                    ?: (block["content"] as? kotlinx.serialization.json.JsonArray)
                        ?.filterIsInstance<JsonObject>()?.mapNotNull { it.str("text") }?.joinToString("")
                    ?: ""
                "diff" -> block.str("path")?.let { "[diff] $it" } ?: "[diff]"
                "terminal" -> (block["terminal"] as? JsonObject)?.str("output") ?: ""
                else -> ""
            }
        }
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.contentOrNull
}
