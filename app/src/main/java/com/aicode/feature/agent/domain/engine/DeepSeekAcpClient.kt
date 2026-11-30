package com.aicode.feature.agent.domain.engine

import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.model.AgentImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.BufferedWriter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * dsh ACP（Agent Client Protocol）客户端：与 `dsh --profile acp` 的 JSON-RPC over stdio
 * 会话层封装。每回合一个进程实例：initialize → session/new → session/prompt → 收事件流
 * 到 StopReason → 退出。图片以 base64 ImageContent 块直传（仅当 initialize 上报
 * promptCapabilities.image=true；未上报时回退纯文本，由调用方提示）。
 *
 * 协议事实（2026-11-30 容器实测/源码核实，勿改协议细节前先重验）：
 * - 请求/响应/通知均为换行分隔 JSON；请求带自增 id，响应回同 id；通知无 id。
 * - session/update 通知的 params.update.sessionUpdate 区分事件种类
 *   （agent_message_chunk / agent_thought_chunk / tool_call / tool_call_update /
 *   usage_update / plan* / compaction_* / current_mode_update 等）。
 * - prompt 请求的 content 数组参数名是 prompt（dsh-acp/lib/index.js:772 params.prompt）。
 * - imageEnabled=false 时 dsh 对 image 块直接抛 AcpContentError（"inline image prompts
 *   were not advertised by this connection"）——必须按能力门控，不能盲传。
 * - 协议版本：InitializeRequest.protocolVersion 为 number，实测 dsh 接受 2。
 */
@Singleton
class DeepSeekAcpClient @Inject constructor() {

    private companion object {
        const val TAG = "DeepSeekAcpClient"
        const val PROTOCOL_VERSION = 2L

        /** initialize / session/new 的响应等待上限：dsh 冷启动在 PRoot 下可能较慢。 */
        const val HANDSHAKE_TIMEOUT_MS = 60_000L

        /** prompt 响应（StopReason 终态）等待上限：长回合由桥层 watchdog 兜底。 */
        const val PROMPT_TIMEOUT_MS = 30 * 60_000L

        const val IMAGE_MIME_FALLBACK = "image/png"
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val nextId = AtomicLong(0)

    /** 一次 ACP 会话期内的挂起请求表（id → 继续）。 */
    private val pending = ConcurrentHashMap<Long, (Result<JsonObject>) -> Unit>()

    /**
     * 跑一轮 ACP 会话：spawn → initialize → session/new/resume → prompt → 事件流 → StopReason。
     * [onEvent] 在收到每条 session/update 通知时回调（翻译到 AgentEvent 在桥层做）。
     * [resumeThreadId] 非 null 时先尝试 session/resume 续接，失败自动转全新会话。
     * 返回 [AcpTurnResult]；进程提前退出且未拿到 StopReason 时返回失败形态。
     */
    suspend fun runTurn(
        process: Process,
        cwd: String,
        task: String,
        images: List<AgentImage>,
        resumeThreadId: String?,
        onEvent: suspend (AcpUpdate) -> Unit,
        onSessionReady: suspend (String) -> Unit,
        requestKill: () -> Unit
    ): AcpTurnResult {
        // 读取循环：逐行解析 stdout，按「响应（带 id）/通知（session/update）」分流。
        val readJob = kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            try {
                val reader: BufferedReader = process.inputStream.bufferedReader()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) continue
                    val wire = parseWire(line) ?: continue
                    when (wire) {
                        is AcpWireMessage.Response -> pending.remove(wire.id)?.invoke(Result.success(wire.result))
                        is AcpWireMessage.Error -> pending.remove(wire.id)?.invoke(Result.failure(AcpRpcException(wire.error)))
                        is AcpWireMessage.Notification -> {
                            if (wire.method == "session/update") {
                                onEvent(AcpUpdate(wire.params))
                            } else if (wire.method == "session/request_permission") {
                                // headless/ACP 自动化链路不做实时审批：自动放行第一个选项。
                                autoApprove(process, wire.params)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                FileLogger.w(TAG, "ACP stdout 读取循环退出: ${e.message}")
            }
        }

        try {
            // ── initialize ──
            val initResult = send(process, "initialize", buildJsonObject {
                put("protocolVersion", PROTOCOL_VERSION)
                put("clientCapabilities", buildJsonObject { })
                put("clientInfo", buildJsonObject {
                    put("name", "aicoder")
                    put("version", "2.3.0")
                })
            }, timeoutMs = HANDSHAKE_TIMEOUT_MS).getOrElse { e ->
                return AcpTurnResult.Failed("ACP initialize 失败：${e.message}")
            }
            val imageEnabled = initResult.jsonObject["promptCapabilities"]
                ?.jsonObject?.get("image")?.let { it is JsonPrimitive && it.boolean } ?: false
            if (!imageEnabled && images.isNotEmpty()) {
                FileLogger.i(TAG, "dsh 未上报图片能力（模型不支持或未认证），${images.size} 张图以路径文本告知")
            }

            // ── session/new 或 session/resume（续接映射存在时；失败转全新回合由桥层降级）──
            val resumeTarget = resumeThreadId
            val acpSessionId = if (resumeTarget != null) {
                val resumeResult = send(process, "session/resume", buildJsonObject {
                    put("sessionId", resumeTarget)
                    put("cwd", cwd)
                    put("mcpServers", buildJsonArray { })
                }, timeoutMs = HANDSHAKE_TIMEOUT_MS).getOrNull()
                if (resumeResult != null) {
                    FileLogger.i(TAG, "ACP 续接 dsh 会话成功: $resumeTarget")
                    resumeTarget
                } else {
                    // 续接失败（未 resumable / cwd 不一致 / 进程退出）→ 全新回合
                    FileLogger.w(TAG, "ACP 续接失败，转全新会话: $resumeTarget")
                    newSessionOrThrow(process, cwd)
                }
            } else {
                newSessionOrThrow(process, cwd)
            }
            // dsh 会话 id 一确定就回调（桥层落映射，中途 App 被杀也能续接）
            onSessionReady(acpSessionId)

            // ── prompt ──
            val content = buildJsonArray {
                add(buildJsonObject {
                    put("type", "text")
                    put("text", task)
                })
                if (imageEnabled) {
                    for (img in images) {
                        add(buildJsonObject {
                            put("type", "image")
                            put("data", img.base64Data)
                            put("mimeType", img.mimeType.ifBlank { IMAGE_MIME_FALLBACK })
                        })
                    }
                }
            }
            val promptResult = send(process, "session/prompt", buildJsonObject {
                put("sessionId", acpSessionId)
                put("prompt", content)
            }, timeoutMs = PROMPT_TIMEOUT_MS).getOrElse { e ->
                return AcpTurnResult.Failed("ACP prompt 失败：${e.message}")
            }

            val stop = promptResult.jsonObject["stopReason"]?.let {
                (it as? JsonPrimitive)?.contentOrNull
            }
            return when (stop) {
                "end_turn" -> AcpTurnResult.Completed
                "cancelled" -> AcpTurnResult.Failed("回合被取消")
                null -> AcpTurnResult.Failed("ACP prompt 未返回 stopReason")
                else -> AcpTurnResult.Failed("回合未完成（$stop）")
            }
        } finally {
            runCatching { readJob.cancel() }
        }
    }

    /** session/new 并返回新 sessionId；失败抛异常（由调用方转 Failed）。 */
    private suspend fun newSessionOrThrow(process: Process, cwd: String): String {
        val newResult = send(process, "session/new", buildJsonObject {
            put("cwd", cwd)
            put("mcpServers", buildJsonArray { })
        }, timeoutMs = HANDSHAKE_TIMEOUT_MS).getOrElse { e ->
            throw AcpRpcException(buildJsonObject { put("message", "session/new 失败：${e.message}") })
        }
        return newResult.jsonObject["sessionId"]?.let {
            (it as? JsonPrimitive)?.contentOrNull
        } ?: throw AcpRpcException(buildJsonObject { put("message", "ACP session/new 未返回 sessionId") })
    }

    /** 发送一个请求并等待其响应（挂起直到响应到达或超时）。 */
    private suspend fun send(
        process: Process,
        method: String,
        params: JsonObject,
        timeoutMs: Long
    ): Result<JsonObject> {
        val id = nextId.incrementAndGet()
        return try {
            suspendCancellableCoroutine { cont ->
                pending[id] = { result -> cont.resume(result) }
                try {
                    val w: BufferedWriter = process.outputStream.bufferedWriter()
                    w.write(buildRequest(id, method, params))
                    w.write("\n")
                    w.flush()
                } catch (e: Exception) {
                    pending.remove(id)
                    cont.resume(Result.failure(e))
                }
                // 超时兜底：移除挂起项并恢复失败
                kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                    kotlinx.coroutines.delay(timeoutMs)
                    if (pending.remove(id) != null) {
                        cont.resume(Result.failure(java.util.concurrent.TimeoutException("$method 超时（${timeoutMs}ms）")))
                    }
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** session/request_permission 请求：自动化链路无实时审批，自动放行第一个 option。 */
    private fun autoApprove(process: Process, params: JsonObject?) {
        runCatching {
            val p = params ?: return
            val requestId = (p["requestId"] as? JsonPrimitive)?.contentOrNull ?: return
            val options = p["options"] as? kotlinx.serialization.json.JsonArray
            val first = options?.firstOrNull()
            val optionId = ((first as? JsonObject)?.get("optionId") as? JsonPrimitive)?.contentOrNull
                ?: ((first as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull
            val id = nextId.incrementAndGet()
            val w: BufferedWriter = process.outputStream.bufferedWriter()
            w.write(buildRequest(id, "session/request_permission", buildJsonObject {
                put("requestId", requestId)
                put("optionId", optionId ?: "")
            }))
            w.write("\n")
            w.flush()
        }.onFailure { FileLogger.w(TAG, "ACP 自动放行权限请求失败: ${it.message}") }
    }

    /** 组一条 JSON-RPC 请求行。 */
    private fun buildRequest(id: Long, method: String, params: JsonObject): String =
        json.encodeToString(
            kotlinx.serialization.json.JsonObject.serializer(),
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("method", method)
                put("params", params)
            }
        )

    /** 解析一行 wire 消息；非 JSON 返回 null。 */
    private fun parseWire(line: String): AcpWireMessage? = runCatching {
        val root = json.parseToJsonElement(line).jsonObject
        when {
            root.containsKey("id") && root.containsKey("method") -> {
                val params = root["params"] as? JsonObject
                AcpWireMessage.Notification(
                    method = (root["method"] as? JsonPrimitive)?.contentOrNull ?: "",
                    params = params
                )
            }
            root.containsKey("id") && (root.containsKey("result") || root.containsKey("error")) -> {
                val id = (root["id"] as? JsonPrimitive)?.content?.toLongOrNull() ?: return null
                val error = root["error"] as? JsonObject
                if (error != null) AcpWireMessage.Error(id, error)
                else AcpWireMessage.Response(id, (root["result"] as? JsonObject) ?: buildJsonObject { })
            }
            else -> null
        }
    }.getOrNull()
}

/** ACP wire 消息三态。 */
internal sealed class AcpWireMessage {
    data class Response(val id: Long, val result: JsonObject) : AcpWireMessage()
    data class Error(val id: Long, val error: JsonObject) : AcpWireMessage()
    data class Notification(val method: String, val params: JsonObject?) : AcpWireMessage()
}

/** session/update 通知的载荷（params.update 或 params 本体，双兼容）。 */
data class AcpUpdate(val payload: JsonObject?) {
    val kind: String?
        get() = (payload?.get("sessionUpdate") as? JsonPrimitive)?.contentOrNull
            ?: (payload?.get("update")?.let { u -> (u as? JsonObject)?.get("sessionUpdate") } as? JsonPrimitive)?.contentOrNull
}

/** ACP 请求失败异常（JSON-RPC error 对象）。 */
class AcpRpcException(val error: JsonObject) : Exception(
    (error["message"] as? JsonPrimitive)?.contentOrNull ?: error.toString()
)

/** 一轮 ACP 会话的终态。 */
sealed class AcpTurnResult {
    object Completed : AcpTurnResult()
    data class Failed(val error: String) : AcpTurnResult()
}
