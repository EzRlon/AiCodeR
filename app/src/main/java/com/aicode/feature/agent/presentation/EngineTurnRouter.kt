package com.aicode.feature.agent.presentation

import android.content.Context
import androidx.annotation.StringRes
import com.aicode.R
import com.aicode.feature.agent.domain.engine.AgentEngines
import com.aicode.feature.agent.domain.model.AgentImage
import com.aicode.feature.agent.domain.engine.ClaudeCodeBridge
import com.aicode.feature.agent.domain.engine.CodexBridge
import com.aicode.feature.agent.domain.engine.DeepSeekBridge
import com.aicode.feature.agent.domain.engine.OpenCodeBridge
import com.aicode.feature.agent.domain.workflow.AgentEvent
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 引擎分流：按会话所用引擎选择事件流来源。
 *
 * - Claude Code / Codex / OpenCode / DeepSeek：先探测可用性与认证状态，异常时产出单条
 *   [AgentEvent.Failed]；正常则交给对应 CLI 桥接。
 * - 其他（内置）：回落到调用方传入的原生工作流 [nativeFlow]。
 *
 * 从 AIAgentViewModel.executeAgentRequestStream（655 行）中抽出的纯选择逻辑——
 * 不读写 VM 状态，输入齐备即可决定事件流，便于单测与后续扩展新引擎。
 */
@Singleton
class EngineTurnRouter @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val claudeCodeBridge: ClaudeCodeBridge,
    private val codexBridge: CodexBridge,
    private val openCodeBridge: OpenCodeBridge,
    private val deepSeekBridge: DeepSeekBridge
) {
    /** 一次外部引擎回合的全部入参（与各桥 runTurn 签名一一对应）。 */
    private data class TurnSpec(
        val sessionId: String,
        val userRequest: String,
        val projectPath: String?,
        val model: String?,
        val providerId: String?,
        val engineMode: String?,
        val images: List<AgentImage>,
        val attachments: List<AgentAttachment>,
        val resume: Boolean
    )

    /**
     * 一条外部引擎路由。authHint / runTurn 未收敛到 AbstractCliBridge（各桥判断条件与
     * CLI 协议确实不同），因此以 lambda 挂接；新增引擎 = 加一条 CliRoute，不再复制分支体。
     */
    private class CliRoute(
        val engine: String,
        @StringRes val unavailableRes: Int,
        val isAvailable: suspend () -> Boolean,
        val authHint: suspend (String?) -> String?,
        val turn: suspend (TurnSpec) -> Flow<AgentEvent>
    )

    private val cliRoutes: List<CliRoute> = listOf(
        CliRoute(
            AgentEngines.CLAUDE_CODE, R.string.engine_bridge_unavailable,
            isAvailable = { claudeCodeBridge.isAvailable() },
            authHint = { claudeCodeBridge.authHint(it) },
            turn = { spec ->
                claudeCodeBridge.runTurn(
                    sessionId = spec.sessionId, userRequest = spec.userRequest, projectPath = spec.projectPath,
                    model = spec.model, resume = spec.resume, providerId = spec.providerId,
                    engineMode = spec.engineMode, images = spec.images, attachments = spec.attachments
                )
            }
        ),
        CliRoute(
            AgentEngines.CODEX, R.string.engine_codex_unavailable,
            isAvailable = { codexBridge.isAvailable() },
            authHint = { codexBridge.authHint(it) },
            turn = { spec ->
                codexBridge.runTurn(
                    sessionId = spec.sessionId, userRequest = spec.userRequest, projectPath = spec.projectPath,
                    model = spec.model, resume = spec.resume, providerId = spec.providerId,
                    engineMode = spec.engineMode, images = spec.images, attachments = spec.attachments
                )
            }
        ),
        CliRoute(
            AgentEngines.OPENCODE, R.string.engine_opencode_unavailable,
            isAvailable = { openCodeBridge.isAvailable() },
            authHint = { openCodeBridge.authHint(it) },
            turn = { spec ->
                openCodeBridge.runTurn(
                    sessionId = spec.sessionId, userRequest = spec.userRequest, projectPath = spec.projectPath,
                    model = spec.model, resume = spec.resume, providerId = spec.providerId,
                    engineMode = spec.engineMode, images = spec.images, attachments = spec.attachments
                )
            }
        ),
        CliRoute(
            AgentEngines.DEEPSEEK, R.string.engine_deepseek_unavailable,
            isAvailable = { deepSeekBridge.isAvailable() },
            authHint = { deepSeekBridge.authHint(it) },
            turn = { spec ->
                deepSeekBridge.runTurn(
                    sessionId = spec.sessionId, userRequest = spec.userRequest, projectPath = spec.projectPath,
                    model = spec.model, resume = spec.resume, providerId = spec.providerId,
                    engineMode = spec.engineMode, images = spec.images, attachments = spec.attachments
                )
            }
        )
    )

    suspend fun buildEventFlow(
        engine: String?,
        sessionId: String,
        userRequest: String,
        /** 容器视角工作区路径；null 表示不指定（CLI 用默认工作区）。 */
        projectPath: String?,
        model: String?,
        providerId: String?,
        engineMode: String?,
        images: List<AgentImage>,
        attachments: List<AgentAttachment>,
        /** 是否续接 CLI 侧历史。首回合传 false，避免「先 --resume 失败再起第二份进程」的固定双起。 */
        resume: Boolean = true,
        nativeFlow: () -> Flow<AgentEvent>
    ): Flow<AgentEvent> {
        val spec = TurnSpec(
            sessionId = sessionId,
            userRequest = userRequest,
            projectPath = projectPath,
            model = model,
            providerId = providerId,
            engineMode = engineMode,
            images = images,
            attachments = attachments,
            resume = resume
        )
        val route = cliRoutes.firstOrNull { it.engine == engine } ?: return nativeFlow()
        if (!route.isAvailable()) {
            return failed(route.unavailableRes)
        }
        // 发送前认证预检：未登录/无可透传 key 时直接给引导，不空跑一回合才发现
        val authHint = route.authHint(providerId)
        if (authHint != null) {
            return failedMessage(authHint)
        }
        return route.turn(spec)
    }

    private fun failed(stringRes: Int): Flow<AgentEvent> = flow {
        emit(AgentEvent.Failed(error = context.getString(stringRes)))
    }

    private fun failedMessage(message: String): Flow<AgentEvent> = flow {
        emit(AgentEvent.Failed(error = message))
    }
}
