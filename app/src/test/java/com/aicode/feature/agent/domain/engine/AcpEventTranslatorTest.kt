package com.aicode.feature.agent.domain.engine

import com.aicode.feature.agent.domain.workflow.AgentEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ACP session/update 事件 → AgentEvent 翻译的单元测试。
 * 载荷结构按 dsh-acp 0.2.2-rc.5 实测/源码校准：
 * params.update.sessionUpdate 区分事件种类；content 为 ContentBlock（text 块取 text 字段）；
 * tool_call 用 toolCallId/title；tool_call_update 以 status=completed|failed 收尾。
 */
class AcpEventTranslatorTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val acc = DeepSeekEventTranslator().turnAccumulator("app-session-1")

    private fun update(raw: String): AcpUpdate = AcpUpdate(json.parseToJsonElement(raw).jsonObject)

    @Test
    fun `agent_message_chunk 增量拼接为 AssistantDelta`() {
        val first = AcpEventTranslator.translate(
            update("""{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"你好"}}"""),
            acc
        )
        val second = AcpEventTranslator.translate(
            update("""{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"，世界"}}"""),
            acc
        )
        assertEquals(1, first.size)
        assertEquals("你好", (first[0] as AgentEvent.AssistantDelta).accumulated)
        assertEquals("你好，世界", (second[0] as AgentEvent.AssistantDelta).accumulated)
        assertTrue(acc.hadText)
    }

    @Test
    fun `agent_thought_chunk 翻译为 ReasoningDelta`() {
        AcpEventTranslator.translate(
            update("""{"sessionUpdate":"agent_thought_chunk","content":{"type":"text","text":"想一想"}}"""),
            acc
        )
        val events = AcpEventTranslator.translate(
            update("""{"sessionUpdate":"agent_thought_chunk","content":{"type":"text","text":"再想想"}}"""),
            acc
        )
        assertEquals(1, events.size)
        assertEquals("想一想再想想", (events[0] as AgentEvent.ReasoningDelta).accumulated)
    }

    @Test
    fun `tool_call 翻译为 ToolCallStarted 并记录工具名`() {
        val events = AcpEventTranslator.translate(
            update(
                """{"sessionUpdate":"tool_call","toolCallId":"tc-1","title":"读取文件","name":"read_file",
                   "rawInput":{"path":"a.kt"}}"""
            ),
            acc
        )
        assertEquals(1, events.size)
        val started = events[0] as AgentEvent.ToolCallStarted
        assertEquals("tc-1", started.id)
        assertEquals("read_file", started.toolName)
        assertTrue(started.argsPreview.contains("a.kt"))
        assertEquals("read_file", acc.toolNames["tc-1"])
    }

    @Test
    fun `tool_call_update completed 翻译为 ToolCallFinished 并提取文本`() {
        AcpEventTranslator.translate(
            update("""{"sessionUpdate":"tool_call","toolCallId":"tc-2","title":"跑测试","name":"bash"}"""),
            acc
        )
        val events = AcpEventTranslator.translate(
            update(
                """{"sessionUpdate":"tool_call_update","toolCallId":"tc-2","status":"completed",
                   "content":[{"type":"content","content":{"type":"text","text":"BUILD SUCCESSFUL"}}]}"""
            ),
            acc
        )
        assertEquals(1, events.size)
        val finished = events[0] as AgentEvent.ToolCallFinished
        assertEquals("tc-2", finished.id)
        assertEquals("bash", finished.toolName)
        assertEquals("BUILD SUCCESSFUL", finished.result)
        assertEquals(false, finished.isError)
        assertTrue(acc.pendingToolCalls.isEmpty())
    }

    @Test
    fun `tool_call_update failed 标记 isError`() {
        AcpEventTranslator.translate(
            update("""{"sessionUpdate":"tool_call","toolCallId":"tc-3","title":"编译","name":"gradle"}"""),
            acc
        )
        val events = AcpEventTranslator.translate(
            update("""{"sessionUpdate":"tool_call_update","toolCallId":"tc-3","status":"failed"}"""),
            acc
        )
        assertEquals(1, events.size)
        assertTrue((events[0] as AgentEvent.ToolCallFinished).isError)
    }

    @Test
    fun `进行中的 tool_call_update 不产出事件`() {
        AcpEventTranslator.translate(
            update("""{"sessionUpdate":"tool_call","toolCallId":"tc-4","name":"bash"}"""),
            acc
        )
        val events = AcpEventTranslator.translate(
            update("""{"sessionUpdate":"tool_call_update","toolCallId":"tc-4","status":"in_progress"}"""),
            acc
        )
        assertTrue(events.isEmpty())
    }

    @Test
    fun `未知或忽略类事件返回空`() {
        assertTrue(AcpEventTranslator.translate(update("""{"sessionUpdate":"plan","entries":[]}"""), acc).isEmpty())
        assertTrue(AcpEventTranslator.translate(update("""{"sessionUpdate":"usage_update","used":1,"size":2}"""), acc).isEmpty())
        assertTrue(AcpEventTranslator.translate(update("""{"sessionUpdate":"current_mode_update"}"""), acc).isEmpty())
        assertTrue(AcpEventTranslator.translate(AcpUpdate(null), acc).isEmpty())
    }

    @Test
    fun `content 为文本块数组时拼接`() {
        val events = AcpEventTranslator.translate(
            update(
                """{"sessionUpdate":"agent_message_chunk","content":[
                   {"type":"text","text":"A"},{"type":"text","text":"B"}]}"""
            ),
            acc
        )
        assertEquals("AB", (events[0] as AgentEvent.AssistantDelta).accumulated)
    }
}
