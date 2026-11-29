package com.aicode.feature.agent.presentation

import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.net.Uri
import android.widget.Toast
import androidx.compose.runtime.mutableStateMapOf
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import com.aicode.MainActivity
import com.aicode.R
import com.aicode.core.util.FileLogger
import com.aicode.core.util.containsCjk
import com.aicode.core.util.escapeLikePattern
import com.aicode.core.util.GitIgnoreMatcher
import com.aicode.core.util.toUserMessage
import com.aicode.core.util.formatCostUsd
import com.aicode.feature.agent.data.local.dao.AgentMessageDao
import com.aicode.feature.annotation.domain.model.AnnotationStatus
import com.aicode.feature.changelog.domain.model.ChangeKind
import com.aicode.feature.floatball.FloatBallCommandCenter
import com.aicode.feature.agent.domain.checkpoint.CheckpointManager
import com.aicode.feature.agent.data.local.dao.CheckpointDao
import com.aicode.feature.agent.data.local.dao.ChatSessionDao
import com.aicode.feature.agent.data.local.dao.LlmCallRecordDao
import com.aicode.feature.agent.data.local.dao.TodoItemDao
import com.aicode.feature.agent.domain.model.TodoItem
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.data.local.entity.FailureEventKind
import com.aicode.feature.agent.domain.cliagent.CliAgent
import com.aicode.feature.agent.domain.cliagent.CliAgentCatalog
import com.aicode.feature.agent.domain.cliagent.CliAgentManager
import com.aicode.feature.agent.domain.container.ContainerInitState
import com.aicode.feature.agent.domain.container.ContainerOsDetector
import com.aicode.feature.agent.domain.container.LinuxContainerEngine
import com.aicode.feature.agent.domain.voice.VoskModelManager
import com.aicode.feature.settings.domain.model.ProviderType
import com.aicode.feature.store.data.StoreTranslation
import com.aicode.feature.store.data.StoreTranslationStore
import com.aicode.feature.settings.domain.service.ModelCostCalculator
import com.aicode.feature.settings.domain.repository.AIProviderRepository
import com.aicode.feature.settings.data.repository.AgentSoundSettingsRepository
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.GeneralSettingsRepository
import com.aicode.feature.settings.data.repository.KeepaliveSettingsRepository
import com.aicode.feature.settings.data.repository.LiveNotificationSettingsRepository
import com.aicode.feature.settings.data.repository.ApprovalNotificationSettingsRepository
import com.aicode.feature.settings.data.repository.ModelReasoningEffortRepository
import com.aicode.feature.settings.data.repository.StartupSessionMode
import com.aicode.feature.settings.data.repository.VoiceEngine
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.model.AgentImage
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.model.AgentMode
import com.aicode.feature.agent.domain.model.GoalStatus
import com.aicode.feature.agent.domain.model.ChatSession
import com.aicode.feature.agent.domain.model.CONTEXT_COMPACTION_MARKER
import com.aicode.feature.agent.domain.model.ReasoningEffort
import com.aicode.feature.agent.domain.notification.AgentNotificationCenter
import com.aicode.feature.agent.domain.notification.AgentNotificationFormatter
import com.aicode.feature.agent.domain.notification.AgentNotificationKind
import com.aicode.feature.agent.domain.notification.NotificationOutcome
import com.aicode.feature.agent.domain.notification.PendingNotification
import com.aicode.feature.agent.domain.permission.PermissionChoice
import com.aicode.feature.agent.domain.mcp.McpManager
import com.aicode.feature.agent.domain.subagent.AgentDefinition
import com.aicode.feature.agent.domain.subagent.AgentDefinitionRepository
import com.aicode.feature.agent.domain.subagent.SubAgentDigester
import com.aicode.feature.agent.domain.subagent.SubAgentEvent
import com.aicode.feature.agent.domain.subagent.SubAgentEventBus
import com.aicode.core.watch.ChangeKind as WatchChangeKind
import com.aicode.core.watch.FileChangeBatch
import com.aicode.core.watch.FileChangeHub
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.channelFlow
import com.aicode.feature.agent.domain.subagent.SubAgentEventType
import com.aicode.feature.agent.domain.workflow.AgentWorkflow
import com.aicode.feature.agent.domain.workflow.BudgetApprovalChoice
import com.aicode.feature.agent.domain.workflow.BudgetApprovalManager
import com.aicode.feature.agent.domain.workflow.BudgetApprovalRequest
import com.aicode.feature.agent.domain.workflow.SessionRunState
import com.aicode.feature.terminal.domain.TabFinishedEvent
import com.aicode.feature.terminal.domain.TerminalKeepaliveService
import com.aicode.feature.terminal.domain.TerminalSessionManager
import com.aicode.feature.terminal.domain.takeTailLines
import com.aicode.feature.workspace.domain.FileAccessProvider
import com.aicode.feature.workspace.domain.FileEntry
import com.aicode.feature.workspace.domain.WorkspacePathMapper
import com.aicode.feature.workspace.domain.isValidFileEntryName
import com.aicode.feature.agent.domain.workflow.AgentEvent
import com.aicode.feature.agent.domain.tool.PendingToolPermission
import com.aicode.feature.agent.domain.tool.ToolPermissionManager
import com.aicode.feature.agent.domain.tool.ToolRegistry
import com.aicode.feature.agent.domain.tool.mode.PlanApprovalChoice
import com.aicode.feature.agent.presentation.component.PendingUploadAttachment
import com.aicode.feature.agent.presentation.component.toAgentAttachments
import com.aicode.feature.agent.presentation.component.toPendingAttachment
import com.aicode.feature.agent.domain.tool.mode.PlanApprovalManager
import com.aicode.feature.agent.domain.tool.mode.PlanApprovalRequest
import com.aicode.feature.agent.domain.tool.question.AskUserQuestionManager
import com.aicode.feature.agent.domain.tool.question.UserQuestionAnswer
import com.aicode.feature.agent.domain.session.SessionUseCase
import com.aicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.aicode.feature.agent.domain.team.TeamDefinition
import com.aicode.feature.agent.domain.team.TeamDefinitionEntry
import com.aicode.feature.agent.domain.team.TeamMemberNaming
import com.aicode.feature.agent.domain.team.TeamRepository
import kotlinx.coroutines.flow.Flow
import com.aicode.feature.agent.domain.engine.AgentEngines
import com.aicode.feature.agent.domain.engine.EngineModeCatalog
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import com.aicode.feature.backup.domain.BackupManager
import com.aicode.feature.agent.domain.command.HandoffCommandHandler
import com.aicode.feature.agent.domain.command.SlashCommand
import com.aicode.feature.agent.domain.command.SlashCommandContext
import com.aicode.feature.agent.domain.command.SlashCommandRegistry
import com.aicode.feature.agent.domain.command.SlashCommandRegistry.ResolvedCommand
import com.aicode.feature.agent.domain.mention.FileMentionRepository
import com.aicode.feature.agent.domain.mention.FileMentionState
import com.aicode.feature.agent.domain.skill.Skill
import com.aicode.feature.agent.presentation.AgentAttachment
import com.aicode.feature.agent.presentation.notification.AgentLiveNotificationManager
import com.aicode.feature.agent.presentation.notification.AgentApprovalNotificationManager
import com.aicode.feature.agent.presentation.notification.AgentApprovalNotificationManager.ApprovalKind
import com.aicode.feature.agent.presentation.component.RewindOption
import com.aicode.feature.agent.presentation.component.toolRunningLabelRes
import com.aicode.core.ui.markdown.formatTokenCount
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.io.File
import android.media.MediaScannerConnection
import java.io.OutputStream
import java.util.Calendar
import java.util.UUID
import javax.inject.Inject

/** 交接提醒状态：上下文占用达到阈值后展示在输入区上方，确认则生成接手摘要并开新会话继续。 */
data class HandoffPrompt(
    val sessionId: String,
    val percent: Int,
    /** 正在生成接手摘要（按钮禁用、显示进度）。 */
    val generating: Boolean = false,
    /** 已达硬阈值：当前会话暂停接受新消息，面板不可「暂不」。 */
    val paused: Boolean = false,
    /** 暂停态下正在生成可复制的交接内容。 */
    val preparingCopy: Boolean = false
)

/** 交接检测结果：无动作 / 软提醒 / 硬阈值自动交接。 */
enum class HandoffAction { NONE, PROMPT, AUTO_HANDOFF }

/**
 * 交接阈值判定（纯函数，便于单测）：
 * - 硬阈值（自动交接开启时）优先，且不受软提醒次数影响；
 * - 软提醒达到阈值后每会话最多 [maxReminders] 次。
 */
internal fun decideHandoffAction(
    percent: Int,
    promptPercent: Int,
    reminderEnabled: Boolean,
    autoEnabled: Boolean,
    autoPercent: Int,
    dismissedCount: Int,
    maxReminders: Int = 2
): HandoffAction = when {
    autoEnabled && percent >= autoPercent -> HandoffAction.AUTO_HANDOFF
    reminderEnabled && percent >= promptPercent && dismissedCount < maxReminders -> HandoffAction.PROMPT
    else -> HandoffAction.NONE
}

@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
@HiltViewModel
class AIAgentViewModel @Inject constructor(
    private val agentWorkflow: AgentWorkflow,
    private val toolRegistry: ToolRegistry,
    private val agentMessageDao: AgentMessageDao,
    private val chatSessionDao: ChatSessionDao,
    private val llmCallRecordDao: LlmCallRecordDao,
    private val modelCostCalculator: ModelCostCalculator,
    private val providerBalanceProbe: com.aicode.feature.settings.domain.service.ProviderBalanceProbe,
    private val aiProviderRepository: AIProviderRepository,
    private val defaultModelSettingsRepository: DefaultModelSettingsRepository,
    private val modelReasoningEffortRepository: ModelReasoningEffortRepository,
    private val toolPermissionManager: ToolPermissionManager,
    private val askUserQuestionManager: AskUserQuestionManager,
    private val containerEngine: LinuxContainerEngine,
    private val cliAgentManager: CliAgentManager,
    private val sessionUseCase: SessionUseCase,
    private val messagePersistenceUseCase: MessagePersistenceUseCase,
    private val planApprovalManager: PlanApprovalManager,
    private val budgetApprovalManager: BudgetApprovalManager,
    private val terminalSessionManager: TerminalSessionManager,
    private val slashCommandRegistry: SlashCommandRegistry,
    private val handoffCommandHandler: HandoffCommandHandler,
    private val fileMentionRepository: FileMentionRepository,
    private val checkpointManager: CheckpointManager,
    private val fileVersionRegistry: com.aicode.feature.agent.domain.tool.FileVersionRegistry,
    private val checkpointDao: CheckpointDao,
    private val backupManager: BackupManager,
    private val mcpManager: McpManager,
    private val agentSoundSettings: AgentSoundSettingsRepository,
    private val containerSettingsRepository: ContainerSettingsRepository,
    private val containerOsDetector: ContainerOsDetector,
    private val generalSettingsRepository: GeneralSettingsRepository,
    private val keepaliveSettings: KeepaliveSettingsRepository,
    private val liveNotificationSettings: LiveNotificationSettingsRepository,
    private val agentLiveNotificationManager: AgentLiveNotificationManager,
    private val approvalNotificationSettings: ApprovalNotificationSettingsRepository,
    private val agentApprovalNotificationManager: AgentApprovalNotificationManager,
    private val subAgentEventBus: SubAgentEventBus,
    private val subAgentReportCatalog: com.aicode.feature.agent.domain.subagent.SubAgentReportCatalog,
    private val failureEventRecorder: com.aicode.feature.agent.domain.telemetry.FailureEventRecorder,
    private val deliveryTracker: com.aicode.feature.agent.domain.subagent.SubAgentDeliveryTracker,
    private val agentNotificationCenter: AgentNotificationCenter,
    private val agentDefinitionRepository: AgentDefinitionRepository,
    private val teamRepository: TeamRepository,
    private val workflowGateStore: com.aicode.feature.agent.domain.workflow.WorkflowGateStore,
    private val storeTranslationStore: StoreTranslationStore,
    private val todoItemDao: TodoItemDao,
    val fileAccess: FileAccessProvider,
    private val fileChangeHub: FileChangeHub,
    private val scheduledTaskRepository: com.aicode.feature.schedule.data.ScheduledTaskRepository,
    private val voiceState: VoiceStateHolder,
    private val deliverablesState: DeliverablesStateHolder,
    private val chatSearchStateHolder: ChatSearchStateHolder,
    private val floatBallStateStore: com.aicode.feature.floatball.FloatBallStateStore,
    private val floatBallSessionHub: com.aicode.feature.floatball.FloatBallSessionHub,
    private val engineTurnRouter: EngineTurnRouter,
    private val engineProcessRegistry: com.aicode.feature.agent.domain.engine.EngineProcessRegistry,
    private val queuedRequestStore: com.aicode.feature.agent.data.repository.QueuedRequestStore,
    private val sessionRunStateStore: com.aicode.feature.agent.data.repository.SessionRunStateStore,
    @javax.inject.Named("queue_persistence") private val queuePersistenceEnabled: Boolean,
    private val handoffStateRepository: com.aicode.feature.agent.data.repository.HandoffStateRepository,
    /** 改动账本：回合结束自动补录（模型没自己调 changelog 时）。 */
    private val changeLedgerRepository: com.aicode.feature.changelog.data.ChangeLedgerRepository,
    /** 跨进程会话锁：同会话同时只允许一个引擎回合；占用时只排队，绝不杀进程。 */
    private val engineSessionLock: com.aicode.feature.agent.domain.engine.EngineSessionLock,
    @param:ApplicationContext private val context: Context
) : ViewModel(), SlashCommandContext {

    /** 已选择「继续」的暂停会话：抑制自动交接直至占用降回提醒阈值以下。 */
    private val handoffContinuedSessions = mutableSetOf<String>()

    /**
     * 正在停止中的会话：job.cancel() 后、旧 CLI 进程真正退出前，禁止队列消费与新回合启动。
     * 否则旧进程还活着、新进程已经起来，同一会话出现两份 `--resume` 并行施工。
     */
    private val stoppingSessions = mutableSetOf<String>()

    /** 外部引擎子代理运行集合：侧栏据此显示「运行中/总数」，与累计子会话数区分。 */
    private val _runningEngineSubagents = MutableStateFlow<Set<String>>(emptySet())
    val runningSubSessionIds: StateFlow<Set<String>> = _runningEngineSubagents.asStateFlow()

    /** 冷启动识别到的「上次回合被中断」会话：值是一条请求预览，供聊天页提示继续。 */
    private val _interruptedSessions = MutableStateFlow<Map<String, String>>(emptyMap())
    val interruptedSessions: StateFlow<Map<String, String>> = _interruptedSessions.asStateFlow()

    private val sessionJobs = mutableMapOf<String, Job>()

    /**
     * 本轮被写过的文件路径（相对/容器路径，去重）。回落账本时用。
     *
     * 只由回合协程读写（回合开始清空、工具事件累加、回合结束消费），无需并发容器。
     */
    private val turnChangedFiles = mutableSetOf<String>()

    /** 本轮模型是否已自行调用过 changelog：已调就不再自动补录，避免重复记账。 */
    @Volatile
    private var turnLedgerRecorded = false

    /** 自动补录去重签名（sessionId + 文件集合）→ 上次补录时间。 */
    private val autoLedgerSignatures = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 外部引擎会话已完成的回合数：结论抽取按回合节奏节流（内置引擎走压缩路径，不计数）。 */
    private val externalConclusionTurnCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    /** 正在做结论抽取的会话：避免上一个摘要请求还没回来又叠加一次。 */
    private val externalConclusionRunning = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** 斜杠命令/技能回合的执行 job（按会话）：悬浮球「停止任务」需要能停到它们。 */
    private val commandJobs = mutableMapOf<String, Job>()

    /** 队列等待残留 CLI 退出时的轻量重试 job（按会话）：队列清空/进程退出即不再续。 */
    private val queueRetryJobs = mutableMapOf<String, Job>()

    // ── 语音输入（委托 VoiceStateHolder；属性/方法签名保持稳定）──
    val voiceEngine: StateFlow<VoiceEngine> get() = voiceState.voiceEngine
    val voiceModelState: StateFlow<VoskModelManager.ModelState> get() = voiceState.voiceModelState
    val systemSttAvailable: StateFlow<Boolean?> get() = voiceState.systemSttAvailable
    val voiceModelFailureReason: String? get() = voiceState.voiceModelFailureReason

    fun refreshSystemSttAvailability() = voiceState.refreshSystemSttAvailability()
    fun onSystemVoiceFailure(): Boolean = voiceState.onSystemVoiceFailure()
    fun startVoiceModelDownload() = voiceState.startVoiceModelDownload()
    fun maybeAutoDownloadVoiceModel() = voiceState.maybeAutoDownloadVoiceModel()

    private val _handoffPrompt = MutableStateFlow<HandoffPrompt?>(null)
    val handoffPrompt: StateFlow<HandoffPrompt?> = _handoffPrompt.asStateFlow()

    /** 每个会话已点「暂不」的次数：软提醒最多两次，两次后不再打扰。 */
    private val dismissedHandoffCounts = mutableMapOf<String, Int>()

    /** 已达硬阈值而暂停的会话（sessionId → 触发时的占用百分比）：拒绝新请求，直至交接或用户明确继续。 */
    private val pausedHandoffSessions = mutableMapOf<String, Int>()

    /**
     * goal 自主循环的「连续空回合」计数：自动续跑回合若既无工具调用也无可见正文，
     * 连续达到阈值即置 BLOCKED，避免无限空转烧 token（借鉴 Codex 的空响应熔断）。
     */
    private val goalEmptyTurnCounts = mutableMapOf<String, Int>()

    /**
     * agent 执行期间持有的 CPU 唤醒锁：熄屏后系统会挂起进程，使流式响应中断、工具调用卡死。
     * 不计数（setReferenceCounted(false)），多会话共用一把锁，最后一个任务结束时统一释放。
     */
    private val wakeLock by lazy {
        (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AiCode:AgentWorkflow")
            .apply { setReferenceCounted(false) }
    }

    /** 设置里用户手动开启的常驻保活；agent 任务收尾时不能把它一并关掉。 */
    @Volatile
    private var userKeepaliveEnabled = false

    /**
     * 定时任务离屏实例：关闭 agent 完成通知（由任务完成通知统一告知，避免双通知）。
     * 仅由 [com.aicode.feature.schedule.domain.ScheduledAiTaskWorker] 在离屏装配后置位。
     */
    var suppressAgentCompletionNotification = false

    /** WakeLock 续期协程：单个任务可能超过一次 acquire 的超时，需在到期前重新续上。 */
    private var wakeLockRenewJob: Job? = null

    private val _currentSessionId = MutableStateFlow<String?>(null)
    val currentSessionId: StateFlow<String?> = _currentSessionId.asStateFlow()

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val currentSessionTodoItems: StateFlow<List<TodoItem>> = _currentSessionId
        .flatMapLatest { id ->
            if (id.isNullOrBlank()) flowOf(emptyList())
            else todoItemDao.getBySession(id).map { entities -> entities.map { it.toDomain() } }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _agentStates = MutableStateFlow<Map<String, AgentUIState>>(emptyMap())
    val agentStates: StateFlow<Map<String, AgentUIState>> = _agentStates.asStateFlow()

    /**
     * 各会话「最后一轮是否正常完成」：只有正常收尾（收到完成标记）才在轮末回复下挂「复制 / 更多」
     * 按钮；主动暂停 / 出错 / 未开始都不挂，避免按钮挂在半截输出上。
     */
    private val _completedSessions = MutableStateFlow<Set<String>>(emptySet())
    val completedSessions: StateFlow<Set<String>> = _completedSessions.asStateFlow()

    val agentState: StateFlow<AgentUIState> = _currentSessionId
        .flatMapLatest { id ->
            if (id == null) flowOf(AgentUIState.Idle)
            else _agentStates.map { it[id] ?: AgentUIState.Idle }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, AgentUIState.Idle)

    private fun setAgentState(sessionId: String, state: AgentUIState) {
        _agentStates.value = _agentStates.value + (sessionId to state)
        floatBallStateStore.syncAgentStates(_agentStates.value)
    }

    /**
     * 失败文案：服务端给了类型码（如拒答/上下文超限）时用本地化说明，
     * 并附上服务端的具体理由（如果有）；无类型码时直接展示原错误文本。
     */
    private fun describeFailure(event: AgentEvent.Failed): String {
        val localized = when (event.reasonCode) {
            // Gemini 的 finishReason 全大写，这几种与 Anthropic 的 refusal 同义（内容策略拦截）。
            "refusal", "SAFETY", "PROHIBITED_CONTENT", "BLOCKLIST", "SPII" ->
                context.getString(R.string.agent_stop_refusal)
            "model_context_window_exceeded" -> context.getString(R.string.agent_stop_context_exceeded)
            "input_budget_exceeded" -> context.getString(R.string.agent_input_budget_exceeded)
            else -> null
        } ?: return event.error
        return if (event.error.isBlank()) localized else "$localized\n${event.error}"
    }

    private val _messageLimit = MutableStateFlow<Map<String, Int>>(emptyMap())
    private val defaultLimit = 30
    private val loadedMessageLimits = mutableMapOf<String, Int>()

    /**
     * 各会话各自的输入草稿，按会话区分持久化到磁盘：进程重启后草稿依然保留。
     * 以前是全局单一一份，在 A 打了半截话切到 B 那半截话会跟着跑过去。
     */
    private val draftPrefs = context.getSharedPreferences("agent_input_drafts", Context.MODE_PRIVATE)
    private val _inputDrafts = MutableStateFlow<Map<String, String>>(
        draftPrefs.all.mapNotNull { (k, v) ->
            (v as? String)?.takeIf { it.isNotEmpty() }?.let { k to it }
        }.toMap()
    )
    val inputDraft: StateFlow<String> = _currentSessionId
        .flatMapLatest { id ->
            if (id == null) flowOf("") else _inputDrafts.map { it[id].orEmpty() }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, "")

    // ── 输入框润色 ──
    private val _isPolishing = MutableStateFlow(false)

    /** 润色请求进行中：按钮转圈并禁用重复点击。 */
    val isPolishing: StateFlow<Boolean> = _isPolishing.asStateFlow()

    /** 润色前的原文，供「长按撤销」一次性恢复；null 表示当前没有可撤销的内容。 */
    private var prePolishDraft: String? = null

    /**
     * 润色当前草稿：把自然语言改写成清晰专业的表述后**替换**输入框内容。
     *
     * 几个刻意的取舍：
     * - 只在有草稿且没有进行中的润色时执行，避免连点产生多次计费调用；
     * - 结果与原文相同（模型认为已经够好）就什么都不做，不留撤销点；
     * - 失败只提示、不动原文——润色是可选的锦上添花，不能反过来弄丢用户写的东西；
     * - 原文存在 [prePolishDraft]，长按按钮可恢复，覆盖掉这一次替换。
     */
    fun polishInput() {
        val sid = _currentSessionId.value ?: return
        if (_isPolishing.value) return
        val current = _inputDrafts.value[sid].orEmpty()
        if (current.isBlank()) return

        _isPolishing.value = true
        viewModelScope.launch {
            try {
                val polished = agentWorkflow.polishText(sid, current)
                when {
                    polished.isNullOrBlank() ->
                        Toast.makeText(context, R.string.chat_polish_failed, Toast.LENGTH_SHORT).show()

                    polished == current -> Unit

                    else -> {
                        prePolishDraft = current
                        updateInputDraft(polished)
                        Toast.makeText(context, R.string.chat_polish_done, Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLogger.w(TAG, "润色输入失败", e)
                Toast.makeText(context, R.string.chat_polish_failed, Toast.LENGTH_SHORT).show()
            } finally {
                _isPolishing.value = false
            }
        }
    }

    /**
     * 润色一段任意文本（随记浮窗等外部入口用），不读写输入框草稿。
     *
     * 复用与输入框润色同一条 [AgentWorkflow.polishText] 链路：同一会话供应商、同一提示词、
     * 同一计费记录。无当前会话或文本为空时返回 null，由调用方提示。
     */
    /** 随记 AI 动作（整理/总结/提取待办）：按指令改写文本，失败返回 null。 */
    suspend fun transformNoteText(text: String, instruction: String): String? {
        val sid = _currentSessionId.value ?: return null
        if (text.isBlank() || instruction.isBlank()) return null
        return runCatching { agentWorkflow.transformText(sid, text, instruction) }
            .onFailure { FileLogger.w(TAG, "随记 AI 改写失败", it) }
            .getOrNull()
    }

    suspend fun polishTextExternal(text: String): String? {
        val sid = _currentSessionId.value ?: return null
        if (text.isBlank()) return null
        return runCatching { agentWorkflow.polishText(sid, text) }
            .onFailure { FileLogger.w(TAG, "润色随记失败", it) }
            .getOrNull()
    }

    /** 撤销最近一次润色，恢复原文；没有可撤销内容时什么都不做。 */
    fun restoreDraftBeforePolish() {
        val previous = prePolishDraft ?: return
        prePolishDraft = null
        updateInputDraft(previous)
    }

    /** 草稿落盘防抖：待写入 SharedPreferences 的暂存区与合并写入任务（避免每键入一次落盘）。 */
    private val pendingDraftWrites = mutableMapOf<String, String>()
    private var draftPersistJob: Job? = null

    fun updateInputDraft(text: String) {
        val id = _currentSessionId.value ?: return
        if (text.isEmpty()) {
            _inputDrafts.value = _inputDrafts.value - id
            pendingDraftWrites.remove(id)
            // 清空立即落盘：防止切换会话后残留旧草稿
            draftPrefs.edit().remove(id).apply()
            updateAttachmentDraft(emptyList(), id)
            return
        }
        _inputDrafts.value = _inputDrafts.value + (id to text)
        // 高频落盘节流：内存态即时更新，SharedPreferences 合并写入延后 500ms（优化器审查：原每键入一次 XML 序列化写盘）
        pendingDraftWrites[id] = text
        draftPersistJob?.cancel()
        draftPersistJob = viewModelScope.launch {
            delay(500)
            flushDraftWrites()
        }
    }

    private fun flushDraftWrites() {
        if (pendingDraftWrites.isEmpty()) return
        val editor = draftPrefs.edit()
        pendingDraftWrites.forEach { (k, v) -> editor.putString(k, v) }
        pendingDraftWrites.clear()
        editor.apply()
    }

    /**
     * 各会话草稿的「消息类型」标记（仅内存、不持久化）：类型描述的是「这一条」，
     * 发送后随清草稿一并重置；未分类即键不存在。
     */
    private val _intentDrafts = MutableStateFlow<Map<String, String>>(emptyMap())
    val draftIntentType: StateFlow<String?> = _currentSessionId
        .flatMapLatest { id -> if (id == null) flowOf(null) else _intentDrafts.map { it[id] } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** 设置/清除当前会话草稿的消息类型；null 清除（未分类）。 */
    fun updateDraftIntentType(type: String?) {
        val id = _currentSessionId.value ?: return
        _intentDrafts.value = if (type == null) {
            _intentDrafts.value - id
        } else {
            _intentDrafts.value + (id to type)
        }
    }

    fun clearInputDraft() {
        val id = _currentSessionId.value ?: return
        _inputDrafts.value = _inputDrafts.value - id
        draftPrefs.edit().remove(id).apply()
        _intentDrafts.value = _intentDrafts.value - id
    }

    /** 附件草稿与会话输入草稿同生命周期：切走不丢，进会话恢复为待上传态；键即 sessionId。 */
    private val attachmentDraftPrefs = context.getSharedPreferences("agent_input_attachment_drafts", Context.MODE_PRIVATE)
    private val attachmentDraftJson = Json { ignoreUnknownKeys = true }
    private val _attachmentDrafts = MutableStateFlow<Map<String, List<PendingUploadAttachment>>>(emptyMap())
    internal val attachmentDraft: StateFlow<List<PendingUploadAttachment>> = _currentSessionId
        .flatMapLatest { id ->
            if (id == null) flowOf(emptyList()) else _attachmentDrafts.map { it[id].orEmpty() }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    init {
        viewModelScope.launch(Dispatchers.IO) {
            val restored = attachmentDraftPrefs.all.mapNotNull { (k, v) ->
                val raw = (v as? String)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val list = runCatching {
                    attachmentDraftJson.decodeFromString<List<AgentAttachment>>(raw)
                }.getOrNull()?.map { it.toPendingAttachment() }
                list?.takeIf { it.isNotEmpty() }?.let { k to it }
            }.toMap()
            if (restored.isNotEmpty()) {
                _attachmentDrafts.update { current -> restored + current }
            }
        }
    }

    internal fun updateAttachmentDraft(
        attachments: List<PendingUploadAttachment>,
        sessionId: String? = _currentSessionId.value
    ) {
        val id = sessionId ?: return
        val editor = attachmentDraftPrefs.edit()
        if (attachments.isEmpty()) {
            _attachmentDrafts.value = _attachmentDrafts.value - id
            editor.remove(id)
        } else {
            _attachmentDrafts.value = _attachmentDrafts.value + (id to attachments)
            editor.putString(id, attachmentDraftJson.encodeToString(attachments.toAgentAttachments()))
        }
        editor.apply()
    }

    internal fun addAttachmentDraft(
        attachment: PendingUploadAttachment,
        sessionId: String? = _currentSessionId.value
    ) {
        val id = sessionId ?: return
        val next = _attachmentDrafts.value[id].orEmpty() + attachment
        updateAttachmentDraft(next, id)
    }

    internal fun removeAttachmentDraft(
        index: Int,
        sessionId: String? = _currentSessionId.value
    ) {
        val id = sessionId ?: return
        val current = _attachmentDrafts.value[id].orEmpty()
        if (index !in current.indices) return
        updateAttachmentDraft(current.filterIndexed { i, _ -> i != index }, id)
    }

    /** 外部投递进来的文本（系统分享等）：会话未就绪时先暂存，聊天面板在会话就绪后消费并合并进输入草稿。 */
    private val _pendingExternalText = MutableStateFlow<String?>(null)
    val pendingExternalText: StateFlow<String?> = _pendingExternalText.asStateFlow()

    fun queueExternalText(text: String) {
        val existing = _pendingExternalText.value
        _pendingExternalText.value = if (existing.isNullOrBlank()) text else "$existing\n\n$text"
    }

    fun consumePendingExternalText() {
        _pendingExternalText.value = null
    }

    /** 外部投递进来的附件（截图标注汇总等）：会话就绪后由聊天面板读文件转成待发附件。 */
    private val _pendingExternalAttachments = MutableStateFlow<List<AgentAttachment>>(emptyList())
    val pendingExternalAttachments: StateFlow<List<AgentAttachment>> = _pendingExternalAttachments.asStateFlow()

    fun queueExternalAttachments(attachments: List<AgentAttachment>) {
        if (attachments.isEmpty()) return
        _pendingExternalAttachments.value = _pendingExternalAttachments.value + attachments
    }

    fun consumePendingExternalAttachments(): List<AgentAttachment> {
        val current = _pendingExternalAttachments.value
        _pendingExternalAttachments.value = emptyList()
        return current
    }

    /**
     * 工具调用（分组头与单条工具卡片）的手动展开态：key = 分组 key（`toolgroup:<组内首条消息 id>`）
     * 或单条消息 id。
     *
     * 放在 ViewModel 而不是组合里：窄窗下打开设置 / 终端 / Git / 编辑器都是全屏路由，聊天页整棵
     * 组合被 dispose，`remember` 的 map 与按 message.id 的 remember 会一起丢——展开过的工具
     * 一离开视线（滚出屏幕被回收、切页返回）就缩回默认态。这里按 App 进程的内存保留，
     * 会话间互不影响（key 取消息 id，全局唯一），不落盘。
     */
    val toolExpansionOverrides = mutableStateMapOf<String, Boolean>()

    /** 记录一次手动展开/收起（取值由调用方按当前可见态取反后传入）。 */
    fun setToolExpanded(key: String, expanded: Boolean) {
        toolExpansionOverrides[key] = expanded
    }

    /**
     * 整轮任务折叠（外层「执行中 / 已完成」头）的手动展开态：key = `turn:<轮首消息 id>`。
     *
     * 与 [toolExpansionOverrides] 同款：按 App 进程内存保留、不落盘。没记录时按「末轮运行中默认展开、
     * 其余默认收起」推默认值（见 AIChatPanel.buildChatItems 的 activeTurnKey）；一旦用户手动点过，
     * 就以其选择为准，任务完成自动收起也不会覆盖它。
     */
    val turnExpansionOverrides = mutableStateMapOf<String, Boolean>()

    /** 记录一次整轮折叠的手动展开/收起。 */
    fun setTurnExpanded(key: String, expanded: Boolean) {
        turnExpansionOverrides[key] = expanded
    }

    /**
     * 思考过程展开态的手动选择：key = 助手消息 id。与 [toolExpansionOverrides] 同款（进程内存、不落盘），
     * 使思考卡片划出视口回收、切页返回后仍保持展开/收起。
     */
    val reasoningExpansionOverrides = mutableStateMapOf<String, Boolean>()

    /** 记录一次思考卡片的展开/收起。 */
    fun setReasoningExpanded(messageId: String, expanded: Boolean) {
        reasoningExpansionOverrides[messageId] = expanded
    }

    /** 思考过程耗时（毫秒）：key = 助手消息 id。记录流式思考的实际耗时，供落库后的卡片展示一位小数秒数。 */
    val reasoningDurations = mutableStateMapOf<String, Long>()

    /** 消息 id → 会话 id：供会话删除时清掉 [reasoningDurations] 里属于它的条目（那张表以消息 id 为键）。 */
    private val reasoningDurationSessions = mutableMapOf<String, String>()

    fun loadMoreMessages() {
        val sid = _currentSessionId.value ?: return
        val state = messagesState.value
        if (state.sessionId != sid || !state.loaded || !state.hasMore) return
        val currentLimit = _messageLimit.value[sid] ?: defaultLimit
        if (loadedMessageLimits[sid] != currentLimit) return
        _messageLimit.value = _messageLimit.value + (sid to (currentLimit + 30))
    }

    /** 容器初始化实时进度（解压/部署/装包），AI 页底部气泡展示。 */
    val containerInit: StateFlow<ContainerInitState> = containerEngine.initProgress

    private val _currentWorkspace = MutableStateFlow<String>("")
    fun setWorkspace(path: String) {
        if (path.isBlank() || _currentWorkspace.value == path) return
        _currentWorkspace.value = path
        // 切到新工作区：恢复该工作区上次持久化的展开状态（无记录则只展开根）。
        // 子项缓存一并作废：切走期间旧工作区无人监听，可能已过期；切回时现读保证新鲜。
        browseChildrenCache.clear()
        failedBrowse.clear()
        pendingBrowse.clear()
        rootGitignoreCache = null
        _expandedPaths.value = loadExpansion(path)
        // 搜索限定当前工作区，切区后旧结果无意义，一并清空。
        chatSearchStateHolder.updateQuery("")
    }

    val sessions: StateFlow<List<ChatSession>> = _currentWorkspace
        .flatMapLatest { path ->
            if (path.isBlank()) flowOf(emptyList())
            else chatSessionDao.getRootSessionsByWorkspace(path)
                .map { list -> list.map { it.toDomain() } }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /**
     * 所有根会话的子代理，按父会话 id 分组，供侧边栏会话行就地展开。
     * 用全量查询而非逐行惰加载：同一张表一次读完，避开每展开一行开一个 Flow 的订阅风暴。
     */
    val subSessionsByParent: StateFlow<Map<String, List<ChatSession>>> = _currentWorkspace
        .flatMapLatest { path ->
            if (path.isBlank()) flowOf(emptyMap())
            else chatSessionDao.getAllSessionsByWorkspace(path).map { list ->
                list.filter { it.parentId != null }
                    .groupBy({ it.parentId!! }, { it.toDomain() })
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    // ── 聊天记录全局搜索（委托 ChatSearchStateHolder；属性/方法签名保持稳定）──
    val chatSearchQuery: StateFlow<String> get() = chatSearchStateHolder.chatSearchQuery
    val pendingScrollMessage: StateFlow<Pair<String, String>?> get() = chatSearchStateHolder.pendingScrollMessage
    val chatSearchState: StateFlow<ChatSearchState> get() = chatSearchStateHolder.chatSearchState

    fun updateChatSearchQuery(query: String) = chatSearchStateHolder.updateQuery(query)

    fun clearChatSearch() = chatSearchStateHolder.clear()

    /** 打开一条搜索命中：切换到对应会话并登记待定位消息（滚动由聊天页完成）。 */
    fun openChatSearchHit(hit: ChatSearchHit) = chatSearchStateHolder.openHit(hit)

    fun consumePendingScroll() = chatSearchStateHolder.consumePendingScroll()

    /** 侧边栏「文件」Tab 已展开的目录集合（容器路径）。含工作区根：根也可折叠，默认展开；按工作区持久化。 */
    private val _expandedPaths = MutableStateFlow(setOf(WorkspacePathMapper.CONTAINER_ROOT))

    /** 文件树展开状态按工作区持久化（重启保留）；key 为工作区路径，值为已展开的容器路径集合。 */
    private val expansionPrefs = context.getSharedPreferences("file_tree_expansion", Context.MODE_PRIVATE)

    /** 读取某工作区持久化的展开集；无记录时默认只展开工作区根。 */
    private fun loadExpansion(workspace: String): Set<String> {
        val saved = runCatching { expansionPrefs.getStringSet(workspace, null)?.toSet() }
            .getOrNull()
            ?: setOf(WorkspacePathMapper.CONTAINER_ROOT)
        // 防损坏：至少保证容器根在展开集（否则文件页只剩两行折叠根，看起来「空了」）。
        return if (saved.isEmpty()) setOf(WorkspacePathMapper.CONTAINER_ROOT) else saved
    }

    /** 持久化当前工作区的展开集（传新集合副本，SharedPreferences 禁止复用已存实例）。 */
    private fun saveExpansion(workspace: String, paths: Set<String>) {
        if (workspace.isBlank()) return
        expansionPrefs.edit().putStringSet(workspace, HashSet(paths)).apply()
    }
    val expandedPaths: StateFlow<Set<String>> = _expandedPaths.asStateFlow()

    /** 文件树子项缓存：已展开目录 → 最近一次列到的子条目。树按它增量重建，展开/折叠/重排不再整树重读；折叠、失效与刷新时作废。 */
    private val browseChildrenCache = ConcurrentHashMap<String, List<FileEntry>>()

    /** 已展开但子项尚未就绪的目录（后台协程逐个读取中）；树构建时收集，也是 toggleExpand 防连点的判据。 */
    private val pendingBrowse: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** 列目录失败的目录（权限不足/已消失等）：行上标红不转圈，等变动信号或手动刷新后重试。 */
    private val failedBrowse: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** 根 .gitignore 缓存：每次重排都重读浪费（远程是两次往返），失效与手动刷新时作废。 */
    @Volatile
    private var rootGitignoreCache: List<String>? = null

    /** 正在执行写操作（新建/重命名/删除/复制/移动）的条目路径集合；UI 在对应行与工具栏显示等待动画。 */
    private val _fileOpPaths = MutableStateFlow<Set<String>>(emptySet())
    val fileOpPaths: StateFlow<Set<String>> = _fileOpPaths.asStateFlow()

    /** 手动刷新信号：远程模式无 inotify，只能靠它；本地模式作为兜底。 */
    private val _browseRefresh = MutableStateFlow(0)

    /**
     * 当前容器根节点的显示名与图标来源：名称取当前 profile，系统类型取已检测缓存，[FileTreeRoot.Container.remote] 看其执行模式。
     */
    private val containerRootNode: Flow<FileTreeRoot.Container> = combine(
        containerSettingsRepository.activeProfileFlow,
        containerOsDetector.osMap
    ) { profile, osMap ->
        FileTreeRoot.Container(
            label = profile.name,
            osId = osMap[profile.id],
            remote = profile.mode == ExecutionMode.REMOTE_SSH
        )
    }

    /**
     * 扁平化的可见文件树。listFiles 在本地是阻塞 IO、远程是网络调用，必须跑 IO 调度器。
     * 监听工作区根与所有已展开目录：任一发生变动（不限 AI，终端与其它 App 同样算）或手动刷新都会重排树。
     * 大仓库增量加载：每次重排只现读工作区根与容器根各一层，已展开目录的子项走 [browseChildrenCache]，
     * 未命中的由 [pendingBrowse] 后台逐个补齐（[FileTreeNode.isLoading] 的行先占位），首屏与展开不再等全树。
     */
    val browseState: StateFlow<FileBrowseState> = combine(_expandedPaths, containerRootNode) { expanded, root -> expanded to root }
        .flatMapLatest { (expanded, root) ->
            val watched = expanded + WorkspacePathMapper.CONTAINER_ROOT
            // CONFLATED：变动/补齐信号来得再密也只保留最新一份，重排按需合并（不再需要 debounce）。
            // channelFlow 而非 flow：补齐协程需要 ProducerScope.launch，且 send 天然可跨协程（emit 不能）。
            val rerun = Channel<Unit>(Channel.CONFLATED)
            channelFlow {
                // 首次产出前由 stateIn 初值 Loading 占位；后续展开/折叠/刷新不再回到 Loading，
                // StateFlow 保留上一份 Success 直到新树就绪，避免闪加载动画与滚动位置丢失。
                send(buildBrowseTree(expanded, root))
                launch {
                    merge(
                        watched.map { fileChangeHub.watchWorkspace(it) }.merge(),
                        // drop(1) 丢掉 StateFlow 重建时的当前值，否则刚展开就会多读一次
                        _browseRefresh.drop(1).map { null }
                    )
                        .collect { batch ->
                            // 失效必须逐事件即时做（丢中间事件会残留脏缓存）；重排信号交给 CONFLATED 合并。
                            batch?.let(::invalidateBrowseCache)
                            rerun.send(Unit)
                        }
                }
                while (true) {
                    rerun.receive()
                    do {
                        send(buildBrowseTree(expanded, root))
                        // 已展开但子项未就绪的目录逐个补齐：每补一个重排一次，树逐段长出来
                        // （远程 SSH 下列目录是网络往返，串行控制压力；补完一个下一轮构建自然带出子行）。
                        var next = pendingBrowse.firstOrNull()
                        if (next != null) {
                            pendingBrowse.remove(next)
                            val children = runCatching { fileAccess.listFiles(next) }
                                .onFailure { FileLogger.w(TAG, "列目录失败: $next", it) }
                                .getOrNull()
                            if (children != null) {
                                browseChildrenCache[next] = children
                                failedBrowse.remove(next)
                            } else {
                                failedBrowse.add(next)
                            }
                        }
                    } while (next != null)
                }
            }.flowOn(Dispatchers.IO)
        }
        .catch { e ->
            FileLogger.e(TAG, "构建文件树失败", e)
            // 防连点卡死：flow 已终止，未完成的展开判据要清掉，否则 toggleExpand 会拒绝再次展开。
            pendingBrowse.clear()
            emit(FileBrowseState.Error(e.message ?: "读取目录失败"))
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), FileBrowseState.Loading)

    /** 按变动事件精准失效子项缓存：文件增删影响所在目录的列表，目录被删时自身与后代一并作废；批量截断退化为全失效。 */
    private fun invalidateBrowseCache(batch: FileChangeBatch) {
        if (batch.truncated) {
            browseChildrenCache.clear()
            failedBrowse.clear()
            pendingBrowse.clear()
            rootGitignoreCache = null
            return
        }
        val gitignore = childPathPrefix(WorkspacePathMapper.CONTAINER_ROOT) + ".gitignore"
        for (change in batch.changes) {
            if (change.containerPath == gitignore) rootGitignoreCache = null
            if (change.kind == WatchChangeKind.MODIFIED) continue // 内容变化不影响目录列表
            // 变动条目的父目录列表变了：作废父目录缓存（下次重排现读）。路径在容器根下时父目录就是 "/"。
            val lastSlash = change.containerPath.lastIndexOf('/')
            val parent = if (lastSlash <= 0) "/" else change.containerPath.substring(0, lastSlash)
            browseChildrenCache.remove(parent)
            if (change.kind == WatchChangeKind.DELETED) {
                val prefix = childPathPrefix(change.containerPath)
                browseChildrenCache.keys.removeAll { it == change.containerPath || it.startsWith(prefix) }
                failedBrowse.removeAll { it == change.containerPath || it.startsWith(prefix) }
                pendingBrowse.removeAll { it == change.containerPath || it.startsWith(prefix) }
            }
        }
    }

    /** 读取工作区根与当前容器根，按 [expanded] 递归展开，产出扁平的可见节点列表；工作区根读取失败则整体报错。
     *  两个根每次现读一层（树首屏与手动刷新的新鲜度兜底）；其余已展开目录走 [browseChildrenCache]，
     *  未命中的占位（isLoading）交给后台补齐，构建本身不再整树阻塞。 */
    private fun buildBrowseTree(expanded: Set<String>, containerRoot: FileTreeRoot.Container): FileBrowseState {
        val workspaceRoot = WorkspacePathMapper.CONTAINER_ROOT
        val workspaceEntries = runCatching { fileAccess.listFiles(workspaceRoot) }.getOrElse { e ->
            FileLogger.w(TAG, "列目录失败: $workspaceRoot", e)
            return FileBrowseState.Error(e.message)
        }
        val nodes = mutableListOf<FileTreeNode>()
        nodes += rootNode(FileTreeRoot.Workspace, workspaceRoot, expanded)
        if (workspaceRoot in expanded) {
            appendBrowseChildren(
                workspaceRoot, workspaceEntries, depth = 1, expanded = expanded,
                ignorePatterns = cachedRootGitignore(workspaceRoot), relParts = emptyList(), out = nodes
            )
        }
        // 当前容器根：读不到（容器未安装、远程未连接）时只把该行标红，不影响工作区那棵。
        val containerExpanded = CONTAINER_FS_ROOT in expanded
        val containerEntries = if (containerExpanded) {
            runCatching { fileAccess.listFiles(CONTAINER_FS_ROOT) }.getOrNull()
        } else {
            null
        }
        nodes += rootNode(containerRoot, CONTAINER_FS_ROOT, expanded, hasError = containerExpanded && containerEntries == null)
        if (containerEntries != null) {
            appendBrowseChildren(
                CONTAINER_FS_ROOT, containerEntries, depth = 1, expanded = expanded,
                ignorePatterns = emptyList(), relParts = emptyList(), out = nodes
            )
        }
        return FileBrowseState.Success(nodes)
    }

    /** 文件树的一个根节点行；[FileTreeNode.entry] 的 name 同时用作显示名（见 [FileTreeRoot.label]）。 */
    private fun rootNode(root: FileTreeRoot, path: String, expanded: Set<String>, hasError: Boolean = false) = FileTreeNode(
        entry = FileEntry(name = root.label, isDirectory = true, size = 0, lastModified = 0),
        path = path,
        depth = 0,
        root = root,
        isExpanded = path in expanded,
        hasError = hasError
    )

    /** 读工作区根 .gitignore（本地/远程均可）；去空行/注释/否定行，读不到则空。仅根 .gitignore，不处理嵌套。 */
    private fun loadRootGitignore(root: String): List<String> = runCatching {
        val path = "$root/.gitignore"
        if (!fileAccess.exists(path)) return emptyList()
        fileAccess.readFile(path).lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("!") }
            .map { it.removeSuffix("/") }
            .toList()
    }.getOrDefault(emptyList())

    /** 根 .gitignore 带缓存：每次重排都重读浪费两次远程往返；变动失效与手动刷新时作废。 */
    private fun cachedRootGitignore(root: String): List<String> =
        rootGitignoreCache ?: loadRootGitignore(root).also { rootGitignoreCache = it }

    private fun appendBrowseChildren(
        parent: String,
        entries: List<FileEntry>,
        depth: Int,
        expanded: Set<String>,
        ignorePatterns: List<String>,
        relParts: List<String>,
        out: MutableList<FileTreeNode>
    ) {
        // 按名字去重：文件系统的 readdir 在 FUSE 存储（外部工作区/模拟存储）上可能重复返回同一条目，
        // AOSP 的 ReaddirHelper 亦做同样处理。同名条目会产生重复的节点 path，撞坏 LazyColumn 的 key。
        for (entry in entries.distinctBy { it.name }.sortedWith(BROWSE_ORDER)) {
            val path = childPathPrefix(parent) + entry.name
            val parts = relParts + entry.name
            val ignored = ignorePatterns.isNotEmpty() &&
                GitIgnoreMatcher.isIgnored(ignorePatterns, parts)
            val open = entry.isDirectory && path in expanded
            if (!open) {
                out += FileTreeNode(entry, path, depth, isExpanded = false, ignored = ignored)
                continue
            }
            val children = browseChildrenCache[path]
            if (children == null) {
                // 子项未就绪：先占住展开位（isLoading 显示等待动画），后台补齐后重排自然长出子行；
                // 曾列失败的标红不转圈，等变动信号或手动刷新后重试。
                val failed = path in failedBrowse
                if (!failed) pendingBrowse.add(path)
                out += FileTreeNode(
                    entry, path, depth, isExpanded = true,
                    hasError = failed, isLoading = !failed, ignored = ignored
                )
                continue
            }
            out += FileTreeNode(entry, path, depth, isExpanded = true, ignored = ignored)
            appendBrowseChildren(path, children, depth + 1, expanded, ignorePatterns, parts, out)
        }
    }

    fun refreshBrowse() {
        browseChildrenCache.clear()
        failedBrowse.clear()
        pendingBrowse.clear()
        rootGitignoreCache = null
        _browseRefresh.value++
    }

    /** 展开/折叠目录；折叠时连同其所有后代一并移出展开集，避免残留监听与再展开时意外深开。改变后按工作区持久化。
     *  子项未就绪的目录由树流后台补齐（[FileTreeNode.isLoading] 行显示等待动画），补齐期间在
     *  [pendingBrowse] 中，重复点击直接忽略（否则会把它折回去）。折叠时子项缓存一并作废，再展开现读保证新鲜。 */
    fun toggleExpand(path: String) {
        if (path in pendingBrowse) return
        val current = _expandedPaths.value
        val updated = if (path in current) {
            val prefix = childPathPrefix(path)
            browseChildrenCache.keys.removeAll { it == path || it.startsWith(prefix) }
            failedBrowse.removeAll { it == path || it.startsWith(prefix) }
            pendingBrowse.removeAll { it == path || it.startsWith(prefix) }
            current.filterNot { it == path || it.startsWith(prefix) }.toSet()
        } else {
            pendingBrowse.add(path)
            current + path
        }
        _expandedPaths.value = updated
        saveExpansion(_currentWorkspace.value, updated)
    }

    /** 文件树定位（存储空间等入口跳转用）：展开指定容器路径的父目录链，让目标在「文件」页签中可见。 */
    fun revealPathInTree(containerPath: String) {
        val root = WorkspacePathMapper.CONTAINER_ROOT
        val normalized = containerPath.trimEnd('/')
        if (!normalized.startsWith(root)) return
        val rel = normalized.removePrefix(root).trim('/')
        if (rel.isEmpty()) return
        val parts = rel.split('/')
        val expand = buildSet {
            add(root)
            var acc = root
            for (i in 0 until parts.size - 1) {
                acc = "$acc/${parts[i]}"
                add(acc)
            }
        }
        _expandedPaths.value = _expandedPaths.value + expand
    }

    /**
     * 文件浏览的写操作共用包装：跑 IO 调度器，成功后主动重读目录（远程模式无 inotify）。
     * [busyPaths] 为本次操作涉及的条目路径，操作期间加入 [fileOpPaths] 让 UI 显示等待动画。
     * [block] 返回 false 表示名称非法或同名已存在，抛异常表示 IO 失败，两者均回报失败。
     */
    private fun mutateBrowse(
        busyPaths: Set<String> = emptySet(),
        onResult: (Boolean) -> Unit,
        block: () -> Boolean
    ) = viewModelScope.launch {
        if (busyPaths.isNotEmpty()) _fileOpPaths.value = _fileOpPaths.value + busyPaths
        try {
            val success = withContext(Dispatchers.IO) {
                runCatching(block)
                    .onFailure { FileLogger.w(TAG, "文件操作失败", it) }
                    .getOrDefault(false)
            }
            if (success) refreshBrowse()
            onResult(success)
        } finally {
            if (busyPaths.isNotEmpty()) _fileOpPaths.value = _fileOpPaths.value - busyPaths
        }
    }

    /** [parent] 目录下的子路径；名称非法时返回 null。 */
    private fun browseChildPath(parent: String, name: String): String? =
        if (isValidFileEntryName(name)) childPathPrefix(parent) + name.trim() else null

    /** 容器路径下的子路径前缀：容器根 `/` 下为 `/`，其余为 `<path>/`。拼接子路径与折叠时连带删后代都用它，避免出现 `//name`。 */
    private fun childPathPrefix(path: String): String = if (path.endsWith("/")) path else "$path/"

    /** 在 [parent] 目录新建空文件。 */
    fun createBrowseFile(parent: String, name: String, onResult: (Boolean) -> Unit) {
        val target = browseChildPath(parent, name)
        mutateBrowse(busyPaths = target?.let { setOf(it) } ?: emptySet(), onResult = onResult) {
            if (target == null || fileAccess.exists(target)) {
                false
            } else {
                fileAccess.writeFile(target, "", overwrite = false)
                true
            }
        }
    }

    /** 在 [parent] 目录新建文件夹。 */
    fun createBrowseFolder(parent: String, name: String, onResult: (Boolean) -> Unit) {
        val target = browseChildPath(parent, name)
        mutateBrowse(busyPaths = target?.let { setOf(it) } ?: emptySet(), onResult = onResult) {
            if (target == null || fileAccess.exists(target)) {
                false
            } else {
                fileAccess.mkdirs(target)
                fileAccess.isDirectory(target)
            }
        }
    }

    /** 重命名条目（仅同目录内改名，不跨目录移动）。 */
    fun renameBrowseEntry(path: String, newName: String, onResult: (Boolean) -> Unit) =
        mutateBrowse(busyPaths = setOf(path), onResult = onResult) {
            val parent = path.substringBeforeLast('/', "")
            if (parent.isEmpty() || !isValidFileEntryName(newName)) {
                false
            } else {
                fileAccess.rename(path, "$parent/${newName.trim()}")
                true
            }
        }

    /** 删除条目；目录连同内容递归删除。 */
    fun deleteBrowseEntry(path: String, onResult: (Boolean) -> Unit) =
        mutateBrowse(busyPaths = setOf(path), onResult = onResult) {
            fileAccess.deleteRecursively(path)
            true
        }

    // region 文件复制 / 剪切 / 粘贴

    /** 文件浏览剪切板：复制或剪切后暂存源条目，供粘贴到其它目录。 */
    private val _browseClipboard = MutableStateFlow<BrowseClipboard?>(null)
    val browseClipboard: StateFlow<BrowseClipboard?> = _browseClipboard.asStateFlow()

    /** 复制条目进剪切板（剪切板只能存一项，直接覆盖旧的）。 */
    fun copyBrowseEntry(path: String, name: String) {
        _browseClipboard.value = BrowseClipboard(path, name, isCut = false)
    }

    /** 剪切条目进剪切板（粘贴成功后删除源，且只允许粘贴一次）。 */
    fun cutBrowseEntry(path: String, name: String) {
        _browseClipboard.value = BrowseClipboard(path, name, isCut = true)
    }

    /** 清空剪切板。 */
    fun clearBrowseClipboard() {
        _browseClipboard.value = null
    }

    /** 粘贴冲突（目标已存在同名项）待用户确认覆盖。持有源路径与目标目录，确认后调 [pasteBrowseEntryOverwrite]。 */
    private val _pasteConflict = MutableStateFlow<Pair<String, String>?>(null)
    val pasteConflict: StateFlow<Pair<String, String>?> = _pasteConflict.asStateFlow()

    /** 把剪切板内容粘贴到 [targetDir]。目标已存在同名项时，发 [pasteConflict] 让 UI 弹窗询问是否覆盖，
     *  不执行粘贴；否则直接粘贴。粘贴成功即清空剪切板（无论复制/剪切，一次粘贴后失效），失败保留供重试。 */
    fun pasteBrowseEntry(targetDir: String, onResult: (Boolean) -> Unit) = viewModelScope.launch {
        val clip = _browseClipboard.value ?: return@launch onResult(false)
        if (clip.sourcePath == targetDir) return@launch onResult(false)
        val name = clip.sourceName
        if (!isValidFileEntryName(name)) return@launch onResult(false)
        val target = "$targetDir/$name"
        if (target == clip.sourcePath || target.startsWith("${clip.sourcePath.trimEnd('/')}/")) {
            return@launch onResult(false)
        }
        if (withContext(Dispatchers.IO) { fileAccess.exists(target) }) {
            _pasteConflict.value = clip.sourcePath to target
            return@launch
        }
        performPaste(clip, target, overwrite = false, onResult)
    }

    /** 用户确认覆盖后强制粘贴（目标已存在同名项也会覆盖）。 */
    fun pasteBrowseEntryOverwrite() {
        val conflict = _pasteConflict.value ?: return
        val clip = _browseClipboard.value ?: return
        _pasteConflict.value = null
        performPaste(clip, conflict.second, overwrite = true) {}
    }

    /** 清空粘贴冲突待确认状态（用户点了「取消」时）。 */
    fun clearPasteConflict() {
        _pasteConflict.value = null
    }

    private fun performPaste(clip: BrowseClipboard, target: String, overwrite: Boolean, onResult: (Boolean) -> Unit) {
        val busyPaths = if (clip.isCut) setOf(clip.sourcePath, target) else setOf(target)
        mutateBrowse(busyPaths = busyPaths, onResult = { success ->
            // 无论复制还是剪切，粘贴成功即清空剪切板，避免重复粘贴；失败保留，允许重试。
            if (success) _browseClipboard.value = null
            onResult(success)
        }) {
            if (clip.isCut) {
                fileAccess.move(clip.sourcePath, target, overwrite)
                true
            } else {
                fileAccess.copy(clip.sourcePath, target, overwrite)
                true
            }
        }
    }

    // endregion

    /** 当前会话完整信息（根会话与子会话通用；null 表示尚未解析出会话）。 */
    val currentSessionState: StateFlow<ChatSession?> = _currentSessionId
        .flatMapLatest { id ->
            if (id == null) flowOf(null)
            else chatSessionDao.getByIdFlow(id).map { it?.toDomain() }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val currentSessionMode: StateFlow<AgentMode> = currentSessionState.map { it?.mode ?: AgentMode.BUILD }
        .stateIn(viewModelScope, SharingStarted.Eagerly, AgentMode.BUILD)

    /** 当前会话的执行引擎；null = 本体内置工作流。 */
    val currentSessionEngine: StateFlow<String?> = currentSessionState.map { it?.engine }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /**
     * 当前会话的**估算**花费（USD）；没有可用调用记录或模型无单价时为 null。
     *
     * 顶栏状态条在「拿不到真实余额」时回落到这个数字（用户 2026-11-11 定：有余额显示余额、
     * 没有就显示估算）。口径与使用量统计页一致：按「渠道 + 模型」分组后逐组算价——
     * 只按当前模型算，会在中途切过模型或压缩用过便宜小模型时偏差很大。
     *
     * 刷新由会话总量变化驱动（每次 addTokenUsage 都会推新值）；数据库查询是一次性 suspend，
     * 不做轮询，避免状态条变成隐形的高频 IO 来源。
     */
    val currentSessionCostUsd: StateFlow<Double?> = combine(
        _currentSessionId,
        currentSessionState
    ) { sid, session ->
        // 只把会话总量当触发键：值变了说明又记了一笔账，需要重算。
        val totals = (session?.totalInputTokens ?: 0) to (session?.totalOutputTokens ?: 0)
        sid to totals
    }
        .mapLatest { (sid, _) ->
            if (sid == null) null else computeSessionCostUsd(sid)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** 是否有等待用户裁决的审批（授权/提问/计划审批）：底栏危险外框用。 */
    val hasPendingApproval: StateFlow<Boolean> = combine(
        toolPermissionManager.pendingRequest,
        askUserQuestionManager.pendingQuestion,
        planApprovalManager.pendingApproval
    ) { p, q, a -> p != null || q != null || a != null }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** 切换当前会话引擎（null 切回本体内置工作流）。运行中禁止切换（返回 false 不生效）；
     *  同值不写库（避免设置页重复点卡清掉已选模型）。 */
    fun setSessionEngine(engine: String?): Boolean {
        val sid = _currentSessionId.value ?: return false
        if (SessionRunState.isRunning(
                hasActiveSessionJob = sessionJobs[sid]?.isActive == true,
                hasActiveCommandJob = commandJobs[sid]?.isActive == true,
                sessionInRunningCommands = sid in _runningCommandSessions.value
            )
        ) return false
        // 状态流尚未加载（首帧）时不短路：currentSessionState 为 null 只说明还没加载，不代表引擎就是内置
        if (currentSessionState.value != null && currentSessionState.value?.engine == engine) return true
        viewModelScope.launch {
            // 会话内切换外部引擎前先实测 CLI 是否已安装：未装则不切，改弹引导安装
            // （装好后自动续切）；内置引擎无此依赖。
            if (engine != null) {
                val agent = CliAgentCatalog.byEngine(engine)
                if (agent != null && cliAgentManager.detectVersion(agent, forceRefresh = true) == null) {
                    val containerReady = containerEngine.runCommandSyncIfReady(
                        "true",
                        timeoutMs = CONTAINER_PROBE_TIMEOUT_MS
                    ) != null
                    _pendingEngineInstall.value = PendingEngineInstall(engine, containerNotReady = !containerReady)
                    return@launch
                }
            }
            sessionUseCase.updateEngine(sid, engine)
            // 原生档位按引擎隔离：旧引擎的档位在新引擎里无意义，重置到新引擎默认档。
            sessionUseCase.updateEngineMode(sid, EngineModeCatalog.defaultModeId(engine))
        }
        return true
    }

    // ===== 会话内引擎引导安装：弹窗确认后全自动联网安装，装后自动测试并续切引擎 =====

    /** 引擎未安装的引导安装请求：会话内点引擎但 CLI 不在时置位，UI 弹确认弹窗。 */
    data class PendingEngineInstall(val engine: String, val containerNotReady: Boolean)

    /** 引擎安装任务状态。 */
    sealed interface EngineInstallState {
        data object Idle : EngineInstallState

        /** 正在装第 [index]/[total] 个引擎 [name]（CLI 在后台终端标签执行，可切过去看实时日志）。 */
        data class Running(val name: String, val index: Int, val total: Int) : EngineInstallState

        /** 全部完成，[summary] 为逐个结果。 */
        data class Done(val summary: String) : EngineInstallState
    }

    private val _pendingEngineInstall = MutableStateFlow<PendingEngineInstall?>(null)
    val pendingEngineInstall: StateFlow<PendingEngineInstall?> = _pendingEngineInstall.asStateFlow()

    private val _engineInstallState = MutableStateFlow<EngineInstallState>(EngineInstallState.Idle)
    val engineInstallState: StateFlow<EngineInstallState> = _engineInstallState.asStateFlow()

    /** 关闭引导安装弹窗（用户取消）。 */
    fun dismissEngineInstallDialog() {
        _pendingEngineInstall.value = null
    }

    /** 清除安装结果弹窗（用户看完结果点确定）。 */
    fun clearEngineInstallState() {
        _engineInstallState.value = EngineInstallState.Idle
    }

    /** 引导安装确认：[all]=true 装全部三引擎，否则只装待切引擎；装完逐个实测版本。 */
    fun installEngines(all: Boolean) {
        val pending = _pendingEngineInstall.value ?: return
        _pendingEngineInstall.value = null
        val targets = if (all) CliAgentCatalog.ALL else listOfNotNull(CliAgentCatalog.byEngine(pending.engine))
        if (targets.isEmpty()) return
        if (pending.containerNotReady) {
            _engineInstallState.value = EngineInstallState.Done("容器尚未初始化完成，无法安装引擎，请稍后再试")
            return
        }
        viewModelScope.launch {
            val lines = mutableListOf<String>()
            var pendingEngineReady = false
            targets.forEachIndexed { index, agent ->
                _engineInstallState.value = EngineInstallState.Running(agent.displayName, index + 1, targets.size)
                val detected = cliAgentManager.detectVersion(agent, forceRefresh = true)
                if (detected != null) {
                    lines += "✓ ${agent.displayName} 已是 v$detected"
                    if (agent.id == pending.engine) pendingEngineReady = true
                    return@forEachIndexed
                }
                // 终端标签后台安装：notify 结束通知 + 可切过去看实时日志（Node 自愈/镜像回退全自动）。
                cliAgentManager.install(agent)
                val deadline = System.currentTimeMillis() + ENGINE_INSTALL_WAIT_TIMEOUT_MS
                var version: String? = null
                while (System.currentTimeMillis() < deadline) {
                    delay(5_000)
                    version = cliAgentManager.detectVersion(agent, forceRefresh = true)
                    if (version != null) break
                    // 快速失败：安装脚本进程已退出且版本仍未就绪 → 立即终判，不等满超时
                    // （pgrep 包名匹配安装命令行；npm 尚在跑或 Node 自愈阶段则继续等）。
                    val installerAlive = containerEngine.runCommandSyncIfReady(
                        "pgrep -f \"${agent.npmPackage}\" >/dev/null 2>&1 && echo alive || echo done",
                        timeoutMs = 5_000L
                    )?.output?.trim()
                    if (installerAlive == "done") {
                        version = cliAgentManager.detectVersion(agent, forceRefresh = true)
                        break
                    }
                }
                if (version != null) {
                    lines += "✓ ${agent.displayName} v$version 安装成功，测试通过"
                    if (agent.id == pending.engine) pendingEngineReady = true
                } else {
                    lines += "✗ ${agent.displayName} 安装未完成，可到终端页查看日志后重试"
                }
            }
            _engineInstallState.value = EngineInstallState.Done(lines.joinToString("\n"))
            // 用户本来要切的引擎装好了：自动续上切换。
            if (pendingEngineReady) setSessionEngine(pending.engine)
        }
    }

    /** 设置当前会话的引擎原生工作模式（[modeId] 取自 [EngineModeCatalog.entriesFor]）。 */
    fun setSessionEngineMode(modeId: String) {
        val sid = _currentSessionId.value ?: return
        viewModelScope.launch {
            val engine = currentSessionState.value?.engine
            val normalized = EngineModeCatalog.normalize(engine, modeId)
            sessionUseCase.updateEngineMode(sid, normalized)
            // 内置引擎没有独立原生档位，mode 列是唯一真相，必须同步写入；
            // 外部引擎的 mode 列由语义投影派生，不必落库（避免两列互相追着改）。
            if (engine == null) sessionUseCase.updateMode(sid, normalized)
        }
    }

    /** CLI 引擎会话选模型：[providerId] 非空 = App 供应商模型（model 为裸模型名或 opencode 的 provider/model 串）；
     *  null = 引擎自带模型（如 sonnet、default）。不写新会话默认模型（那仅属内置引擎语义）。 */
    fun setSessionCliModel(providerId: String?, model: String) {
        val sid = _currentSessionId.value ?: return
        viewModelScope.launch { sessionUseCase.updateProviderModel(sid, providerId, model) }
    }

    /** 当前会话的持续目标（goal）快照；null 表示未设定目标。 */
    val currentSessionGoal: StateFlow<SessionGoalUi?> = currentSessionState
        .map { s ->
            s?.goal?.takeIf { it.isNotBlank() }?.let {
                SessionGoalUi(it, s.goalStatus ?: GoalStatus.ACTIVE, s.goalTurnCount)
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** 当前会话的思考强度（默认 MEDIUM）。 */
    val currentSessionReasoningEffort: StateFlow<ReasoningEffort> =
        currentSessionState.map { it?.reasoningEffort ?: ReasoningEffort.MEDIUM }
            .stateIn(viewModelScope, SharingStarted.Eagerly, ReasoningEffort.MEDIUM)

    /** 当前会话绑定的 providerId/model（null 表示未绑定，回退全局 active provider）。 */
    val currentSessionProviderModel: StateFlow<Pair<String?, String?>> =
        currentSessionState.map { s -> (s?.providerId ?: "") to (s?.model ?: "") }
            .stateIn(viewModelScope, SharingStarted.Eagerly, Pair(null, null))

    /**
     * 当前会话的消息状态：会话切换时自动切换到对应历史，并携带所属会话 id 与 loaded 标志，
     * 使 UI 能区分「切换/冷启动加载中」与「空会话」——避免先闪 Welcome 或上一个会话的消息再突然刷新。
     * 过滤掉「纯工具调用」的空助手行（content 为空、仅用于回放配对，不应显示为气泡）。
     */
    val messagesState: StateFlow<ChatMessagesState> = combine(
        _currentSessionId,
        _messageLimit
    ) { id, limitMap -> id to (limitMap[id] ?: defaultLimit) }
        .flatMapLatest { (id, limit) ->
            if (id == null) flowOf(ChatMessagesState(null, emptyList(), loaded = false))
            else agentMessageDao.getMessagesBySessionPaged(id, limit).map { list ->
                ChatMessagesState(
                    sessionId = id,
                    messages = list.asSequence()
                        .filterNot {
                            it.role == MessageRole.ASSISTANT.name &&
                                !it.content.hasVisibleContent() &&
                                it.reasoning.isNullOrEmpty()
                        }
                        .map { entity -> entity.toUIMessage() }
                        .toList(),
                    loaded = true,
                    hasMore = list.size >= limit,
                    isLoadingMore = false
                )
            }.flowOn(Dispatchers.Default)
                .onEach { loadedMessageLimits[id] = limit }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, ChatMessagesState(null, emptyList(), loaded = false))


    private val _runningTools = MutableStateFlow<Map<String, Map<String, RunningToolOutput>>>(emptyMap())
    val runningTool: StateFlow<List<RunningToolOutput>> = _currentSessionId
        .flatMapLatest { id ->
            if (id == null) flowOf(emptyList())
            else _runningTools.map { it[id]?.values?.toList() ?: emptyList() }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** 添加/更新一个运行中工具（按 msgId 定位，支持多个工具并行）。 */
    private fun setRunningTool(sessionId: String, msgId: String, tool: RunningToolOutput) {
        val sessionTools = _runningTools.value[sessionId] ?: emptyMap()
        _runningTools.value = _runningTools.value + (sessionId to (sessionTools + (msgId to tool)))
    }

    /** 移除一个运行中工具；会话无剩余运行工具时清除该会话条目。 */
    private fun removeRunningTool(sessionId: String, msgId: String) {
        val sessionTools = _runningTools.value[sessionId] ?: return
        val updated = sessionTools - msgId
        _runningTools.value = if (updated.isEmpty()) {
            _runningTools.value - sessionId
        } else {
            _runningTools.value + (sessionId to updated)
        }
    }

    private val _preparingTools = MutableStateFlow<Map<String, String>>(emptyMap())

    /**
     * 模型正在流式产出、还没开始执行的工具名（如 `editFile`）。
     *
     * 长参数工具（写整份文件、长命令）的参数流式可能持续好几秒，期间没有正文也没有思考增量，
     * UI 只能显示笼统的「正在思考」。上游在工具名一出现就上报（[AgentEvent.ToolCallPreparing]），
     * UI 据此把状态换成具体场景（「正在编辑文件」）。工具真正开始执行后由 [runningTool] 接管。
     */
    val preparingTool: StateFlow<String?> = _currentSessionId
        .flatMapLatest { id ->
            if (id == null) flowOf(null)
            else _preparingTools.map { it[id] }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private fun setPreparingTool(sessionId: String, toolName: String?) {
        val current = _preparingTools.value
        if (toolName == null) {
            if (current.containsKey(sessionId)) _preparingTools.value = current - sessionId
        } else if (current[sessionId] != toolName) {
            _preparingTools.value = current + (sessionId to toolName)
        }
    }

    private val _compactingSessions = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    /** 本轮压缩是否已失败：CompactionFinished 在 finally 里无条件发出，靠它区分成功/失败。 */
    private val _compactionFailedSessions = MutableStateFlow<Set<String>>(emptySet())
    private val _contextUsages = MutableStateFlow<Map<String, AgentEvent.ContextUsage>>(emptyMap())
    val contextUsages: StateFlow<Map<String, AgentEvent.ContextUsage>> = _contextUsages.asStateFlow()

    private val _llmCallEvents = MutableSharedFlow<LlmCallEvent>(extraBufferCapacity = 16)
    /** 每次单次 LLM 请求返回事件（携带单次 Token 统计）。 */
    val llmCallEvents: SharedFlow<LlmCallEvent> = _llmCallEvents.asSharedFlow()
    val isCompacting: StateFlow<Boolean> = _currentSessionId
        .flatMapLatest { id ->
            if (id == null) flowOf(false)
            else _compactingSessions.map { it[id] == true }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private fun setCompacting(sessionId: String, compacting: Boolean) {
        _compactingSessions.value = if (compacting) {
            _compactingSessions.value + (sessionId to true)
        } else {
            _compactingSessions.value - sessionId
        }
    }

    private val _streamingTexts = MutableStateFlow<Map<String, String?>>(emptyMap())

    /** 当前会话正在执行的工具名（悬浮球「正在做什么」来源；悬浮窗侧映射为中文文案）。 */
    val currentSessionRunningToolName: StateFlow<String?> = runningTool
        .map { list -> list.lastOrNull()?.toolName?.takeIf { it.isNotBlank() } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** 当前会话正在生成的回复尾部预览（悬浮球面板「关键信息」来源；≤160 字符）。 */
    val currentSessionStreamingPreview: StateFlow<String?> = combine(
        _currentSessionId,
        _streamingTexts
    ) { sid, texts ->
        val text = sid?.let { texts[it] }?.takeIf { it.isNotBlank() } ?: return@combine null
        text.trim().replace('\n', ' ').take(160)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    // ── 交付物（委托 DeliverablesStateHolder；类型与签名保持稳定）──────────

    val deliverables: StateFlow<List<DeliverableItem>> get() = deliverablesState.deliverables
    val deliverablesScanning: StateFlow<Boolean> get() = deliverablesState.deliverablesScanning

    /** 刷新交付物：进入交付物页时调用（扫描只在用户打开该页时发生，重入忽略）。 */
    fun refreshDeliverables() = deliverablesState.refresh()

    /** 从交付列表移除（保留磁盘文件）。 */
    fun removeDeliverableFromList(item: DeliverableItem) = viewModelScope.launch {
        runCatching { deliverablesState.removeFromList(item) }
            .onFailure { FileLogger.w(TAG, "移除交付物失败", it) }
    }

    /** 彻底删除交付物：列表条目 + 容器/工作区文件 + 真机副本。 */
    fun deleteDeliverableCompletely(item: DeliverableItem, onResult: (Boolean) -> Unit = {}) =
        viewModelScope.launch {
            onResult(deliverablesState.deleteCompletely(item).isSuccess)
        }

    val streamingText: StateFlow<String?> = _currentSessionId
        .flatMapLatest { id ->
            if (id == null) flowOf(null)
            else _streamingTexts.map { it[id] }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private fun setStreamingText(sessionId: String, text: String?) {
        _streamingTexts.value = if (text == null) _streamingTexts.value - sessionId else _streamingTexts.value + (sessionId to text)
    }

    private val _reasoningTimings = MutableStateFlow<Map<String, Pair<Long, Long?>>>(emptyMap())
    val reasoningTiming: StateFlow<Pair<Long, Long?>?> = _currentSessionId
        .flatMapLatest { id ->
            if (id == null) flowOf(null) else _reasoningTimings.map { it[id] }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _streamingReasonings = MutableStateFlow<Map<String, String?>>(emptyMap())
    val streamingReasoning: StateFlow<String?> = _currentSessionId
        .flatMapLatest { id ->
            if (id == null) flowOf(null)
            else _streamingReasonings.map { it[id] }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private fun setStreamingReasoning(sessionId: String, text: String?) {
        if (text == null) _reasoningTimings.value = _reasoningTimings.value - sessionId
        _streamingReasonings.value = if (text == null) _streamingReasonings.value - sessionId else _streamingReasonings.value + (sessionId to text)
    }

    /** 按 sessionId 维护的重试状态；流式恢复或结束后置 null。 */
    private val _retryStates = MutableStateFlow<Map<String, RetryState?>>(emptyMap())
    val retryState: StateFlow<RetryState?> = _currentSessionId
        .flatMapLatest { id ->
            if (id == null) flowOf(null)
            else _retryStates.map { it[id] }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private fun setRetryState(sessionId: String, state: RetryState?) {
        _retryStates.value = if (state == null) _retryStates.value - sessionId else _retryStates.value + (sessionId to state)
    }

    /** 按 sessionId 维护的多 Key 切换提示；重新出内容或本轮结束时置 null。 */
    private val _keySwitchStates = MutableStateFlow<Map<String, KeySwitchState?>>(emptyMap())
    val keySwitchState: StateFlow<KeySwitchState?> = _currentSessionId
        .flatMapLatest { id ->
            if (id == null) flowOf(null)
            else _keySwitchStates.map { it[id] }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private fun setKeySwitchState(sessionId: String, state: KeySwitchState?) {
        _keySwitchStates.value = if (state == null) _keySwitchStates.value - sessionId else _keySwitchStates.value + (sessionId to state)
    }

    val pendingToolPermission = toolPermissionManager.pendingRequest

    /** 当前展示的授权弹窗所属会话标题（多会话并行时供弹窗标注归属）。会话不存在时回退空串。 */
    val pendingToolPermissionSessionTitle: StateFlow<String> = combine(
        toolPermissionManager.pendingRequest,
        sessions,
        subSessionsByParent
    ) { req, roots, subs ->
        val sid = req?.sessionId.orEmpty()
        if (sid.isBlank()) return@combine ""
        val title = roots.firstOrNull { it.id == sid }?.title
            ?: subs.values.asSequence().flatten().firstOrNull { it.id == sid }?.title
        title.orEmpty()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, "")

    /** 正在等待用户授权的会话 id 集合，供侧边栏会话行点亮橙色指示灯。 */
    val awaitingPermissionSessionIds: StateFlow<Set<String>> = toolPermissionManager.awaitingSessionIds

    val pendingUserQuestion = askUserQuestionManager.pendingQuestion

    private val _queuedRequests = MutableStateFlow<Map<String, List<QueuedRequest>>>(emptyMap())
    // 正在执行斜杠命令的会话集合：命令执行期间同样视为 busy（
    // 不注册 sessionJobs，否则 /compress 等命令内部的自检会误判为运行中），
    // 用于 enqueueAgentRequest 判断新消息应入队而非并行执行。
    private val _runningCommandSessions = MutableStateFlow<Set<String>>(emptySet())
    val queuedRequests: StateFlow<List<QueuedRequest>> = _currentSessionId
        .flatMapLatest { id ->
            if (id == null) flowOf(emptyList())
            else _queuedRequests.map { it[id] ?: emptyList() }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val pendingPlanApproval: StateFlow<PlanApprovalRequest?> = planApprovalManager.pendingApproval

    val pendingBudgetApproval: StateFlow<BudgetApprovalRequest?> = budgetApprovalManager.pendingApproval
    /** 当前正阻塞等待用户审批的会话 id 集合（工具授权 / 提问 / 退出计划审批）。 */
    val approvalSessionIds: StateFlow<Set<String>> = combine(
        awaitingPermissionSessionIds,
        askUserQuestionManager.pendingQuestion,
        planApprovalManager.pendingApproval
    ) { awaiting, question, plan ->
        buildSet {
            addAll(awaiting)
            question?.sessionId?.takeIf { it.isNotBlank() }?.let { add(it) }
            plan?.sessionId?.takeIf { it.isNotBlank() }?.let { add(it) }
        }
    }.debounce(500).stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    // 工具调用传入参数（argsPreview）按落库消息 id 暂存：ToolCallStarted 落库后，
    // ToolCallFinished / 用户停止会用同 id REPLACE 整行，需在此把参数带到后续落库。
    private val toolArgsByMsgId = mutableMapOf<String, String>()

    /** 是否有正在运行、可被打断的 agent 任务。 */
    val isRunning: Boolean get() {
        val sid = _currentSessionId.value ?: return false
        return sessionJobs[sid]?.isActive == true
    }

    /** 是否存在任何活跃的 agent/斜杠命令任务。返回键守护用：有任务时返回键改为退到后台，
     *  否则 finish Activity 会连带清掉 ViewModel，运行中的协程全部被取消。 */
    fun hasActiveAgentWork(): Boolean =
        sessionJobs.values.any { it.isActive } || commandJobs.values.any { it.isActive } ||
            _runningCommandSessions.value.isNotEmpty()

    fun hasRunningSessionsInCurrentWorkspace(): Boolean {
        if (sessions.value.any { sessionJobs[it.id]?.isActive == true }) return true
        // 子代理会话不在 sessions（只含根会话）里：漏掉它们会在父代理这一轮结束时
        // 提前释放唤醒锁与前台服务，仍在跑的子代理会被系统挂起。
        return subSessionsByParent.value.values.any { subs ->
            subs.any { sessionJobs[it.id]?.isActive == true }
        }
    }

    /** 任务开始：拿 CPU 唤醒锁并拉起前台保活通知，避免熄屏或切后台时进程被挂起、回收。 */
    private fun acquireKeepalive() {
        TerminalKeepaliveService.enablePersistent(context)
        if (!wakeLock.isHeld) {
            runCatching { wakeLock.acquire(KEEPALIVE_TIMEOUT_MS) }
                .onFailure { FileLogger.e(TAG, "acquire wakeLock failed", it) }
        }
        startWakeLockRenewal()
    }

    /**
     * 任务收尾：**仅当没有其它会话仍在运行**时才释放唤醒锁 / 停前台服务。
     *
     * 回归点（并发多会话）：原先无条件 release，会话 A 跑完收尾会把正在跑的会话 B 依赖的
     * WakeLock 一起放掉，后台时 CPU 可休眠 → B 的流式收包停摆。现按「是否还有活跃任务」判定，
     * 最后一个会话结束时才真正释放。
     */
    private fun releaseKeepalive(excludingSessionId: String? = null) {
        // 还有其它会话/命令在跑：锁交给它们继续持有，不在这里释放。
        // excludingSessionId 用于「当前 job 在 finally 里调 release」的场景——它自身仍登记在
        // sessionJobs 中且已进入收尾，必须排除，否则会误判为「仍在跑」而永不释放。
        if (hasAnyActiveSessionJob(excludingSessionId)) return
        wakeLockRenewJob?.cancel()
        wakeLockRenewJob = null
        if (wakeLock.isHeld) {
            runCatching { wakeLock.release() }
                .onFailure { FileLogger.e(TAG, "release wakeLock failed", it) }
        }
        if (!userKeepaliveEnabled && !terminalSessionManager.hasBackgroundTabs()) {
            TerminalKeepaliveService.disablePersistent(context)
        }
    }

    /**
     * 是否仍有**其它**活跃的 agent 会话 Job（含子代理会话）；收尾释放锁前用于判定。
     *
     * 按 sessionId 排除：调用点只在当前会话的 finally 里（自身 job 已进入收尾但尚未从 map 移除），
     * 不排除就会把自己算成「仍在跑」导致锁永不释放。
     */
    private fun hasAnyActiveSessionJob(excludingSessionId: String? = null): Boolean =
        sessionJobs.entries.any { (sid, job) -> job.isActive && sid != excludingSessionId }

    /**
     * 在 WakeLock 到期前持续续期，直到没有正在运行的任务。单次 acquire 的超时覆盖不了超长任务
     * （子代理串行执行可超过一小时），过期后 CPU 可休眠，后台收包会停摆。
     */
    private fun startWakeLockRenewal() {
        if (wakeLockRenewJob?.isActive == true) return
        wakeLockRenewJob = viewModelScope.launch {
            while (isActive) {
                delay(KEEPALIVE_TIMEOUT_MS - WAKE_LOCK_RENEW_MARGIN_MS)
                if (!hasRunningSessionsInCurrentWorkspace()) break
                runCatching { wakeLock.acquire(KEEPALIVE_TIMEOUT_MS) }
                    .onFailure { FileLogger.e(TAG, "renew wakeLock failed", it) }
            }
        }
    }

    /** App 退到后台时 Agent 完成，弹一条可点击的系统通知（标题=任务完成，正文=用户消息）。 */
    private fun showAgentCompletedNotification(userRequest: String) {
        val openAppIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, AGENT_COMPLETE_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentTitle(context.getString(R.string.agent_complete_notification_title))
            .setContentText(agentCompleteNotificationBody(userRequest))
            .setContentIntent(openAppIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        runCatching {
            NotificationManagerCompat.from(context).notify(AGENT_COMPLETE_NOTIFICATION_ID, notification)
        }.onFailure { FileLogger.e(TAG, "发送 agent 完成通知失败", it) }
    }

    /**
     * 系统通知正文：普通用户消息直接展示；后台回调触发的轮次不裸露
     * 「[系统通知 - 非用户输入]…」内部构造文本，改为展示任务标题。
     */
    private fun agentCompleteNotificationBody(userRequest: String): String {
        if (userRequest.startsWith(BACKGROUND_NOTIFICATION_PREFIX)) {
            val titles = TASK_NOTIFICATION_TITLE_REGEX.findAll(userRequest)
                .map { it.groupValues[1] }
                .filter { it.isNotBlank() }
                .toList()
            return when {
                titles.isEmpty() -> context.getString(R.string.agent_complete_notification_body)
                titles.size == 1 -> context.getString(
                    R.string.agent_complete_notification_background_body, titles.first()
                )
                else -> context.getString(
                    R.string.agent_complete_notification_background_multi_body, titles.size
                )
            }
        }
        return userRequest.ifBlank { context.getString(R.string.agent_complete_notification_body) }
    }

    private companion object {
        /** 回收站保留期：逾期即在下次清理时机彻底删除。 */
        const val TRASH_RETENTION_MS = 30L * 24 * 60 * 60 * 1000
        const val TAG = "AIAgentViewModel"

        /** 外部引擎会话每完成 N 个回合做一次结论沉淀（一次有界摘要；可被结论抽取开关关闭）。 */
        const val EXTERNAL_CONCLUSION_EVERY_TURNS = 3

        /** 引擎安装实测轮询上限：installCommand 自带 8 分钟重试与镜像回退，这里再笸一层。 */
        const val ENGINE_INSTALL_WAIT_TIMEOUT_MS = 10L * 60 * 1000
        const val CONTAINER_PROBE_TIMEOUT_MS = 5_000L

        /** 自动补录账本时最多记录的文件数：一轮改几十个文件时只留前若干个，避免账本条目过长。 */
        const val MAX_AUTO_LEDGER_FILES = 20

        /** 同一会话同一文件集合的补录去重窗口：连续微调不刷屏。 */
        const val AUTO_LEDGER_DEDUP_MS = 10 * 60_000L

        /** 意图纠正判定阈值（bigram Jaccard）：0.8 只抓「几乎原样重发」，宁漏不误。 */
        const val CORRECTION_SIMILARITY = 0.8

        /** 纠正检测只需回溯最近几条消息，避免长会话全量载入。 */
        const val CORRECTION_SCAN_LIMIT = 10

        /** 命令特征：命中即把 execute_command 失败归为「编译失败」而非普通任务失败。 */
        val BUILD_COMMAND_HINTS = listOf("gradlew", "gradle ", "make", "cargo build", "npm run build", "tsc", "javac")

        /** 50% 软提醒的会话级上限：两次提醒后不再打扰。 */
        const val MAX_HANDOFF_REMINDERS = 2

        /** 「准备交接」自然语言短语：直触快照交接（与 /handoff 同一命令）。 */
        const val HANDOFF_PHRASE = "准备交接"

        /** 交接类命令（自然语言短语或 /handoff）：零模型调用，赶在排队/忙碌判定前放行。 */
        fun isHandoffCommand(request: String): Boolean =
            request.trim() == HANDOFF_PHRASE || request.trim().startsWith("/handoff")
        const val AGENT_COMPLETE_CHANNEL = "agent_complete"
        const val AGENT_COMPLETE_NOTIFICATION_ID = 100
        /** wakeLock 超时保险：构建、装依赖类工具动辄十几分钟，给足 60 分钟；任务正常结束会主动释放。 */
        const val KEEPALIVE_TIMEOUT_MS = 60 * 60 * 1000L

        /** WakeLock 续期提前量：在超时前这么早重新 acquire，避免任务中途丢锁。 */
        private const val WAKE_LOCK_RENEW_MARGIN_MS = 10 * 60 * 1000L

        /**
         * 跨会话并发上限：每个运行中的会话都会独占一份 proot + 一个 node CLI 进程
         * （外部引擎各数百 MB 常驻），并发数太高会在中低端机触发 OOM。
         * 超出时新会话请求**入队等待**而不是直接拒绝，由已有任务收尾后自动续跑。
         */
        const val MAX_CONCURRENT_RUNNING_SESSIONS = 2

        /**
         * 用户停止后等旧 CLI 退出的缓冲：必须覆盖 registry 的 1.5s 强杀兜底，
         * 否则 300ms 就解闸、旧进程仍活着时下一轮已经起来，同会话会短暂双进程。
         */
        const val STOP_SETTLE_MS = 1800L

        /** 停止闸门兜底：旧 job 若因不可取消阻塞迟迟到不了 finally，超时后强制解闸。 */
        const val STOP_WATCHDOG_MS = 15_000L

        /**
         * 余额探测缓存时长。5 分钟与自定义面板的默认刷新间隔一致：更短会频繁打供应商接口，
         * 更长则余额变化后状态条长时间不更新。
         */
        const val BALANCE_PROBE_TTL_MS = 5 * 60 * 1000L
        /** 从后台任务通知文本中提取 <title> 内容，供系统通知正文展示。 */
        val TASK_NOTIFICATION_TITLE_REGEX = Regex("<title>([^<]+)</title>")
        /** 文件浏览排序：目录在前，同类按名称不区分大小写。 */
        val BROWSE_ORDER: Comparator<FileEntry> =
            compareByDescending<FileEntry> { it.isDirectory }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }

        /** 会话目标文本长度上限，避免 system 提示词过长。 */
        const val MAX_GOAL_CHARS = 2000

        /** goal 自主循环连续空回合阈值：达到即置 BLOCKED（借鉴 Codex 的空响应熔断）。 */
        const val MAX_GOAL_EMPTY_TURNS = 3

        /** 当前容器在容器内的根路径，对应宿主上的 rootfs 目录（随当前 profile 变化）。 */
        const val CONTAINER_FS_ROOT = "/"
    }

    init {
        // 排队消息跨进程恢复：先读盘合并，再开始监听持久化（顺序不能反，否则初始空 map 会覆盖磁盘）。
        // 只有主 Activity 的 VM 拥有队列；定时任务 VM 不读写，避免把用户排队消息当成自己的跑掉。
        if (queuePersistenceEnabled) {
            viewModelScope.launch {
                val restored = runCatching { queuedRequestStore.load() }.getOrDefault(emptyMap())
                if (restored.isNotEmpty()) {
                    val models = with(queuedRequestStore) {
                        restored.mapValues { (_, list) -> list.map { it.toModel() } }
                    }
                    val droppedImages = restored.values.sumOf { list -> list.sumOf { it.droppedImages } }
                    if (droppedImages > 0) {
                        FileLogger.w(TAG, "恢复排队消息时丢弃 $droppedImages 张图片（base64 不持久化）")
                    }
                    // 同一会话按「磁盘旧消息 + 内存新消息」拼接；直接 map 相加会让内存值整体
                    // 覆盖磁盘里该会话的其它排队消息。
                    _queuedRequests.update { current ->
                        val merged = current.toMutableMap()
                        models.forEach { (sid, list) ->
                            merged[sid] = list + (merged[sid] ?: emptyList())
                        }
                        merged
                    }
                    // 等会话/工作区初始化落定再补派，避免开局抢跑
                    delay(500)
                    processQueuesAfterSlotFreed()
                }
                _queuedRequests.collect { queues ->
                    val dtos = with(queuedRequestStore) {
                        queues.mapValues { (_, list) -> list.map { it.toDto() } }
                    }
                    runCatching { queuedRequestStore.save(dtos) }
                }
            }
        }
        // 冷启动：上次进程被杀时未来得及收尾的回合，转成「已中断」并提示继续。
        viewModelScope.launch {
            val recovered = runCatching { sessionRunStateStore.recoverInterrupted() }
                .getOrDefault(emptyMap())
            if (recovered.isNotEmpty()) {
                _interruptedSessions.value = recovered.mapValues { it.value.preview }
            }
        }
        // 语音域状态持有者挂到本 VM 作用域（生命周期随之绑定）
        voiceState.attach(viewModelScope)
        // 交付物域：作用域 + 当前工作区路径读取函数
        deliverablesState.attach(viewModelScope) { _currentWorkspace.value }
        // 聊天搜索域：工作区流 + 切换会话 + 按需抬高分页上限
        chatSearchStateHolder.attach(
            scope = viewModelScope,
            workspaceFlow = _currentWorkspace,
            onSelectSession = { selectSession(it) },
            onEnsureMessageLimit = { sessionId, needed ->
                val current = _messageLimit.value[sessionId] ?: defaultLimit
                if (needed > current) {
                    _messageLimit.value = _messageLimit.value + (sessionId to needed)
                }
            }
        )
        // 悬浮球 mini 会话窗口（FB1）：把当前会话的消息快照/标题/运行态镜像到进程级 Hub，
        // 悬浮窗面板只读消费；发送/停止命令仍走 FloatBallCommandCenter（主界面注册）。
        viewModelScope.launch {
            combine(messagesState, currentSessionId, sessions, agentState) { m, sid, list, st ->
                val session = list.firstOrNull { it.id == sid }
                floatBallSessionHub.updateSession(
                    sessionId = sid,
                    title = session?.title,
                    running = st is AgentUIState.Streaming || st is AgentUIState.Loading
                )
                floatBallSessionHub.updateSessionModel(session?.providerId, session?.model)
                // 模式也要跟着会话走：只在悬浮窗点击时推模式，App 内切换会话/改模式后按钮会停在旧值。
                floatBallSessionHub.updateModeEngine(
                    session?.mode,
                    floatBallSessionHub.state.value.voiceEngine
                )
                // 面板只展示「用户发的」与「AI 最终回复」：工具调用/结果、压缩分隔与摘要、
                // 后台通知都是构造过程，不往悬浮窗镜像（内容多且无阅读价值）。
                floatBallSessionHub.updateMessages(
                    m.messages.asSequence()
                        .filter { msg ->
                            when (msg.role) {
                                MessageRole.USER -> !msg.isBackgroundNotification
                                MessageRole.ASSISTANT ->
                                    msg.content.isNotBlank() &&
                                        !msg.isCompactionMarker &&
                                        !msg.isContextSummary
                                MessageRole.TOOL -> false
                            }
                        }
                        .map { msg ->
                            com.aicode.feature.floatball.FloatBallSessionHub.HubMessage(
                                role = msg.role.name,
                                text = msg.content.replace(Regex("\\s+"), " ").take(300),
                                isError = msg.isError
                            )
                        }
                        .toList()
                )
            }.collect()
        }
        // FB2：草稿镜像（悬浮窗输入框与 App 底栏同源）
        viewModelScope.launch {
            inputDraft.collect { floatBallSessionHub.updateDraft(it) }
        }
        // 冷启动收尾：上次进程被杀时残留的「执行中」工具回填为「已中断」。在后台执行，不阻塞首屏与会话展示。
        viewModelScope.launch(Dispatchers.IO) {
            sessionUseCase.initColdStartCleanup()
        }

        // 回收站逾期清理（30 天）：只在冷启动对账一次，不新增周期任务与唤醒源（功耗纪律）。
        // 失败不阻塞、可重复执行；回收站页进入时另有一次懒清理。
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                forgetSessions(sessionUseCase.purgeExpiredTrash(System.currentTimeMillis() - TRASH_RETENTION_MS))
            }.onFailure { FileLogger.w("AIAgentViewModel", "清理逾期回收站失败", it) }
        }

        // 启动与工作区切换时重新扫描技能（项目级技能随工作区变化），刷新 `/` 命令菜单。
        viewModelScope.launch {
            _currentWorkspace.collect {
                slashCommandRegistry.refresh()
                // 交付物按工作区聚合：切工作区后清空，下次进入交付物页重新扫描。
                deliverablesState.clear()
            }
        }

        viewModelScope.launch {
            _currentWorkspace.collectLatest { path ->
                if (path.isBlank()) return@collectLatest
                val recent = sessionUseCase.getMostRecentSessionOfWorkspace(path)
                // 立即确定并设置当前会话，确保首帧 UI 秒开、侧边栏立即出现新会话，彻底消除转圈卡顿。
                // 「打开最近会话」有历史就直接进最近那个（按 updatedAt，不受置顶影响）；
                // 「新开会话」复用还没发过消息的空会话（避免每次启动都堆一个空会话），其余情况新建。
                val targetId = when {
                    recent == null -> createAndUpsertSession(path)
                    generalSettingsRepository.startupSessionMode() == StartupSessionMode.RECENT_SESSION -> recent.id
                    sessionUseCase.isSessionEmpty(recent.id) -> recent.id
                    else -> createAndUpsertSession(path)
                }
                _currentSessionId.value = targetId

                // 异步回收多余的空会话（保留当前 targetId），在后台执行，不卡主线程与首帧渲染。
                if (recent != null) {
                    launch(Dispatchers.IO) {
                        sessionUseCase.recycleEmptySessions(path, keepId = targetId)
                    }
                }
            }
        }

        // 订阅后台命令完成事件：notify=true 的命令结束后自动注入消息并触发 AI 新一轮。
        // 会话忙碌期间到达的事件会被缓存，待本轮结束后合并成一条发送（见 [flushMergedNotifications]）。
        viewModelScope.launch {
            terminalSessionManager.tabFinishedEvents.collect { event ->
                handleBackgroundCommandFinished(event)
            }
        }

        viewModelScope.launch {
            keepaliveSettings.enabledFlow.collect { userKeepaliveEnabled = it }
        }

        // 实时通知开关关闭时立即撤销。
        viewModelScope.launch {
            liveNotificationSettings.enabledFlow.collectLatest { enabled ->
                if (!enabled) agentLiveNotificationManager.dismiss()
            }
        }

        // 授权审批通知开关关闭时立即撤销。
        viewModelScope.launch {
            approvalNotificationSettings.enabledFlow.collectLatest { enabled ->
                if (!enabled) agentApprovalNotificationManager.dismiss()
            }
        }

        // 授权审批通知：阻塞等待用户确认（授权/提问/计划审批）时聚合会话，仅 App 在后台时由管理器展示。
        // 包含子代理会话——子代理也会提交授权，漏掉它们会让等待埋没。
        viewModelScope.launch {
            combine(
                awaitingPermissionSessionIds,
                askUserQuestionManager.pendingQuestion,
                planApprovalManager.pendingApproval,
                toolPermissionManager.pendingRequest
            ) { awaiting, question, plan, _ ->
                // requestId 随值传递：通知按钮要精确回传到具体请求，不能只靠「最早待决」。
                val labels = LinkedHashMap<String, Triple<Int, ApprovalKind, String?>>()
                awaiting.forEach {
                    labels[it] = Triple(
                        R.string.notification_approval_label_permission,
                        ApprovalKind.PERMISSION,
                        toolPermissionManager.pendingForSession(it)?.id
                    )
                }
                question?.sessionId?.takeIf { it.isNotBlank() }?.let {
                    labels.putIfAbsent(it, Triple(R.string.notification_approval_label_question, ApprovalKind.QUESTION, null))
                }
                plan?.sessionId?.takeIf { it.isNotBlank() }?.let {
                    labels.putIfAbsent(it, Triple(R.string.notification_approval_label_plan, ApprovalKind.PLAN, plan.id))
                }
                labels
            }.collect { labels ->
                val pending = labels.mapNotNull { (sid, info) ->
                    val session = sessionUseCase.getSessionById(sid) ?: return@mapNotNull null
                    AgentApprovalNotificationManager.PendingApproval(
                        sessionId = sid,
                        sessionTitle = session.title.ifBlank { context.getString(R.string.chat_new_session_btn) },
                        label = context.getString(info.first),
                        kind = info.second,
                        requestId = info.third
                    )
                }
                agentApprovalNotificationManager.update(pending)
            }
        }

        // 实时通知：聚合各会话的「正在…」状态（多会话合并为一条），仅 App 在后台时由管理器展示。
        // 等待用户审批的会话标签覆写为「需要审批」，优先于正在执行的具体工具。
        viewModelScope.launch {
            combine(
                _agentStates,
                _runningTools,
                _preparingTools,
                _compactingSessions,
                approvalSessionIds
            ) { states, tools, preparing, compacting, approvals ->
                states.filterValues { it is AgentUIState.Loading || it is AgentUIState.Streaming }
                    .keys
                    .associateWith { sid ->
                        val runningToolName = tools[sid]?.values?.lastOrNull()?.toolName?.takeIf { it.isNotBlank() }
                        val toolName = runningToolName ?: preparing[sid]
                        when {
                            sid in approvals -> context.getString(R.string.notification_approval_needed)
                            toolName != null -> context.getString(
                                toolRunningLabelRes(toolName, running = runningToolName != null)
                            )
                            compacting[sid] == true -> context.getString(R.string.chat_compressing_context)
                            else -> context.getString(R.string.chat_status_thinking)
                        }
                    }
            }.debounce(500)
                .collect { statusMap ->
                    val running = statusMap.mapNotNull { (sid, label) ->
                        val session = sessionUseCase.getSessionById(sid) ?: return@mapNotNull null
                        // 子代理会话并入父会话展示，避免父子重复。
                        if (session.parentId != null) return@mapNotNull null
                        AgentLiveNotificationManager.RunningSession(
                            sessionId = sid,
                            title = session.title.ifBlank { context.getString(R.string.chat_new_session_btn) },
                            statusLabel = label
                        )
                    }
                    agentLiveNotificationManager.update(running)
                }
        }

        // 订阅子代理生命周期事件（类比 terminal 的 notify=true 异步回调）：
        // - SPAWNED：task 工具已创建子会话并替用户发消息，这里在子会话上自动启动 AI 工作流；
        // - STOPPED：task(action="stop") 请求停止子代理，取消对应会话的 AI 任务；
        // - DELETED：task(action="del") 已删库，只清运行时状态，不做任何停止收尾；
        // - COMPLETED/FAILED：由子会话工作流结束时发出（见 handleSubAgentFinished），注入父会话通知。
        viewModelScope.launch {
            subAgentEventBus.events.collect { event ->
                // 每个事件独立兜底：collect 块里任何一处抛异常都会让整个收集协程永久终止，
                // 之后所有 SPAWNED 都被静默丢弃——子代理显示 running 却永不启动、无任何报错。
                // 这个失败模式极难察觉（App 其余功能正常，只有子代理全静默），故必须逐事件隔离。
                runCatching {
                    when (event.type) {
                        SubAgentEventType.SPAWNED -> spawnSubAgentWorkflow(event)
                        SubAgentEventType.STOPPED -> stopAgentSession(event.subSessionId)
                        SubAgentEventType.DELETED -> {
                            // 不能走 stopAgentSession：它的收尾会往已删除会话落「已停止」占位消息，
                            // 取消中 job 的 finally 也会对着不存在的会话补送通知、烧一轮 LLM。
                            clearSessionRuntimeState(event.subSessionId)
                        }
                        SubAgentEventType.COMPLETED, SubAgentEventType.FAILED -> {
                            enqueueSubAgentNotification(event)
                        }
                        SubAgentEventType.MESSAGE_FROM_PARENT -> {
                            deliverMessageToSubAgent(event)
                            if (event.messageId.isNotBlank()) deliveryTracker.markDelivered(event.messageId)
                            // 父会话来话 = 对子代理未决外发消息的回复，结清
                            deliveryTracker.markRepliedBySender(event.subSessionId)
                        }
                        SubAgentEventType.MESSAGE_FROM_SUB -> {
                            deliverMessageToParent(event)
                            if (event.messageId.isNotBlank()) deliveryTracker.markDelivered(event.messageId)
                            // 收件方（父/子）来话即视为对未决消息的回复，结清追踪
                            deliveryTracker.markRepliedFromTarget(event.subSessionId)
                        }
                    }
                }.onFailure { e ->
                    FileLogger.e(
                        TAG,
                        "子代理事件处理失败 type=${event.type} sub=${event.subSessionId}（已隔离，收集器继续运行）",
                        e
                    )
                    // SPAWNED 失败意味着子会话已建但工作流没起来：必须释放活跃位，
                    // 否则该会话永久占坑，isFull 到顶后所有后续派发都被拒。
                    if (event.type == SubAgentEventType.SPAWNED) {
                        subAgentEventBus.release(event.subSessionId)
                    }
                }
            }
        }
    }

    // 编队投递超时处理（CCCC 语义）：未送达先重投一次（刷新时限）并回发完整正文；仍超时则提醒发起方，不静默丢消息
    private val deliveryExpiredHandler: (com.aicode.feature.agent.domain.subagent.SubAgentDeliveryTracker.Tracked) -> Unit = { tracked ->
        viewModelScope.launch {
            val targetTitle = sessionUseCase.getSessionById(tracked.toSessionId)?.title ?: "目标会话"
            if (!tracked.delivered && tracked.retryCount <= 1) {
                deliveryTracker.extendDeadline(tracked.messageId, com.aicode.feature.agent.domain.subagent.SubAgentDeliveryTracker.DELIVERED_DEADLINE_MS)
                // 重投：按原方向重发事件（detail 回发完整正文）
                val isToSub = tracked.fromSessionId != tracked.toSessionId &&
                    sessionUseCase.getSessionById(tracked.toSessionId)?.parentId == tracked.fromSessionId
                if (isToSub) {
                    subAgentEventBus.emit(
                        SubAgentEvent(
                            subSessionId = tracked.toSessionId,
                            parentSessionId = tracked.fromSessionId,
                            type = SubAgentEventType.MESSAGE_FROM_PARENT,
                            detail = tracked.content,
                            messageId = tracked.messageId
                        )
                    )
                } else {
                    subAgentEventBus.emit(
                        SubAgentEvent(
                            subSessionId = tracked.toSessionId,
                            parentSessionId = tracked.fromSessionId,
                            type = SubAgentEventType.MESSAGE_FROM_SUB,
                            detail = tracked.content,
                            messageId = tracked.messageId
                        )
                    )
                }
                FileLogger.w("DeliveryTracker", "投递超时重投: id=${tracked.messageId} to=${tracked.toSessionId}")
            } else {
                val stage = if (tracked.delivered) {
                    context.getString(R.string.team_delivery_stage_replied)
                } else {
                    context.getString(R.string.team_delivery_stage_delivered)
                }
                runCatching {
                    enqueueAgentRequest(
                        request = context.getString(
                            R.string.team_delivery_expired,
                            targetTitle,
                            stage
                        ),
                        targetSessionId = tracked.fromSessionId,
                        isAutoTrigger = true
                    )
                }
            }
        }
    }

    // 注册时机：属性声明之后（Kotlin 按声明顺序初始化，不能在声明前赋值）
    init {
        // 照 FloatBall 桥惯例：注册本 VM 的投递超时回调（onCleared 按身份注销，不影响其它 VM）
        deliveryTracker.addExpiredHandler(deliveryExpiredHandler)
    }

    /**
     * 子代理已创建（task 工具已创建子会话）：在子会话上启动 AI 工作流。
     * 消息由 executeAgentRequestStream 统一落库（与用户手动发消息一致），
     * 标题保留 task 传入的 description（skipTitleUpdate）。
     */
    private suspend fun spawnSubAgentWorkflow(event: SubAgentEvent) {
        val parentSession = sessionUseCase.getSessionById(event.parentSessionId)
        if (parentSession == null) {
            FileLogger.w(TAG, "子代理父会话不存在: ${event.parentSessionId}")
            // 不启动就必须释放活跃位：SPAWNED 已在总线里占坑，否则该会话永久占名额，
            // isFull 到顶后所有后续派发都被拒。
            subAgentEventBus.release(event.subSessionId)
            return
        }
        // 子会话可能已被用户删除，跳过
        if (sessionUseCase.getSessionById(event.subSessionId) == null) {
            FileLogger.w(TAG, "子代理会话已被删除，跳过启动: ${event.subSessionId}")
            subAgentEventBus.release(event.subSessionId)
            return
        }
        // 子代理运行中不允许重复启动（同一会话已有活跃 job）；重复事件不额外占坑，
        // 活跃位保持（它本就在跑），不能 release，否则会把正在运行的会话名额错误清掉。
        if (sessionJobs[event.subSessionId]?.isActive == true) return

        try {
            executeAgentRequestStream(
                request = event.detail,
                projectRoot = parentSession.workspacePath,
                targetSessionId = event.subSessionId,
                skipTitleUpdate = true
            )
        } catch (e: CancellationException) {
            // 取消不走 COMPLETED/FAILED 事件，不释放的话名额一直占到进程重启。
            subAgentEventBus.release(event.subSessionId)
            throw e
        } catch (e: Exception) {
            // 子会话在工作流之外失败（如历史构建异常）：不补这一手，父代理会一直等一条
            // 永不到来的完成通知，名额也泄漏到进程重启。
            FileLogger.e(TAG, "子代理工作流异常退出: ${event.subSessionId}", e)
            subAgentEventBus.release(event.subSessionId)
            notifyParentSubAgentFinished(
                parentSessionId = event.parentSessionId,
                subSessionId = event.subSessionId,
                title = parentSession.title,
                outcome = NotificationOutcome.FAILED,
                detail = e.message?.takeIf { it.isNotBlank() } ?: "子代理工作流异常退出"
            )
        }
    }

    /**
     * 清掉一个会话的全部内存运行时状态。删除会话、批量删除、回收站彻底删除、子代理异常退出四路共用。
     *
     * 这四路原本各写一份几乎逐字相同的清理块，且各自清的字段集合不同——每新增一个会话级状态
     * 就得同步改四遍，漏掉任何一处都会只增不减。现以「全部会话级状态」为唯一基准收口到这里。
     */
    private fun clearSessionRuntimeState(sessionId: String) {
        subAgentEventBus.release(sessionId)
        externalConclusionTurnCounts.remove(sessionId)
        // 门禁状态按父会话键控：父会话被删时清掉；传子会话 id 时 Map.remove 不命中，无副作用。
        workflowGateStore.clear(sessionId)
        // 先清队列再取消 job：cancel 可能在调用栈内同步跑 finally → flushPendingNotifications，
        // 队列已空则直接返回，不会为已删除会话再起一轮。
        agentNotificationCenter.clear(sessionId)
        _queuedRequests.value = _queuedRequests.value - sessionId
        sessionJobs[sessionId]?.cancel()
        sessionJobs.remove(sessionId)
        _agentStates.value = _agentStates.value - sessionId
        _streamingTexts.value = _streamingTexts.value - sessionId
        setStreamingReasoning(sessionId, null)
        _runningTools.value = _runningTools.value - sessionId
        setRetryState(sessionId, null)
        setKeySwitchState(sessionId, null)
        setPreparingTool(sessionId, null)
        _compactionFailedSessions.value = _compactionFailedSessions.value - sessionId
        _contextUsages.value = _contextUsages.value - sessionId
        _inputDrafts.value = _inputDrafts.value - sessionId
        _intentDrafts.value = _intentDrafts.value - sessionId
        _attachmentDrafts.value = _attachmentDrafts.value - sessionId
        attachmentDraftPrefs.edit().remove(sessionId).apply()
        reasoningDurationSessions.entries.removeAll { (msgId, sid) ->
            val owned = sid == sessionId
            if (owned) reasoningDurations.remove(msgId)
            owned
        }
        // 文件版本指纹表按会话分桶（每桶最多 512 条），会话没了就没人再查它。
        fileVersionRegistry.clearSession(sessionId)
        // 交接相关状态按会话存在内存与磁盘两份，会话没了就得一并清：
        // 否则暂停态/暂不计数会随落盘长期残留，同 id 会话重建后直接带着旧状态复活。
        // 落盘由调用方批量结束后统一做（见调用点），避免一次批量删写多次。
        pausedHandoffSessions.remove(sessionId)
        handoffContinuedSessions.remove(sessionId)
        dismissedHandoffCounts.remove(sessionId)
        goalEmptyTurnCounts.remove(sessionId)
        draftPrefs.edit().remove(sessionId).apply()
    }

    /**
     * 意图纠正检测：取会话最近两条用户消息，若本条与上一条相似度足够高则记一次纠正事件。
     *
     * 判据刻意保守（字符 bigram Jaccard ≥ [CORRECTION_SIMILARITY]）：只抓「几乎重复发一遍」这类
     * 明确的「AI 没听懂」信号，不把正常追问（加了新要求）误判成纠正。
     */
    private suspend fun recordIntentCorrectionIfAny(sessionId: String, request: String) {
        runCatching {
            // 只需最近几条：全量载入长会话会撑爆 CursorWindow（2MB 窗口上限）
            val messages = withContext(Dispatchers.IO) {
                agentMessageDao.getMessagesBySessionPaged(sessionId, CORRECTION_SCAN_LIMIT).first()
            }
            val previousUser = messages.lastOrNull {
                it.role == MessageRole.USER.name && it.content.isNotBlank() && it.content.trim() != request.trim()
            } ?: return@runCatching
            // 只比较最近一轮：上一条用户消息之后已有助手回复，才说明上一轮结束了（否则是排队消息）
            val lastUserIndex = messages.indexOfLast { it.role == MessageRole.USER.name }
            val repliedAfter = lastUserIndex >= 0 && messages.drop(lastUserIndex + 1)
                .any { it.role == MessageRole.ASSISTANT.name && it.content.isNotBlank() }
            if (!repliedAfter) return@runCatching
            if (similarity(previousUser.content, request) >= CORRECTION_SIMILARITY) {
                failureEventRecorder.record(
                    kind = FailureEventKind.INTENT_CORRECTION,
                    sessionId = sessionId,
                    detail = request.take(120)
                )
            }
        }.onFailure { e -> FileLogger.w(TAG, "意图纠正检测失败", e) }
    }

    /** 字符 bigram Jaccard 相似度：对中文短句足够稳定，且无需分词依赖。 */
    private fun similarity(a: String, b: String): Double {
        fun grams(s: String): Set<String> {
            val t = s.trim().replace(Regex("\\s+"), " ")
            if (t.length < 2) return setOf(t)
            return (0 until t.length - 1).map { t.substring(it, it + 2) }.toSet()
        }
        val ga = grams(a)
        val gb = grams(b)
        if (ga.isEmpty() || gb.isEmpty()) return 0.0
        val intersection = ga.count { it in gb }
        val union = ga.size + gb.size - intersection
        return if (union == 0) 0.0 else intersection.toDouble() / union
    }

    /**
     * 外部 CLI 引擎派生的子代理：建子会话并落任务描述。
     *
     * 引擎在自己的进程里跑子代理，App 拿不到过程流；这里建「任务描述 + 最终报告」的骨架，
     * 让侧栏出现分级会话，成员名与内置子代理同一套展示（`subagentType` → 成员名）。
     */
    private suspend fun createEngineSubagentSession(
        parentSessionId: String,
        event: AgentEvent.SubagentSpawned
    ) {
        if (sessionUseCase.getSessionById(event.subSessionId) != null) return
        val parent = sessionUseCase.getSessionById(parentSessionId) ?: return
        if (parent.deletedAt != null) return
        sessionUseCase.upsertSession(
            sessionUseCase.newSubSessionEntity(
                title = event.title.ifBlank { event.memberName },
                parentId = parentSessionId,
                parent = parent,
                subagentType = event.memberName,
                id = event.subSessionId
            )
        )
        if (event.prompt.isNotBlank()) {
            messagePersistenceUseCase.persist(event.subSessionId, MessageRole.USER, event.prompt)
        }
        FileLogger.i(
            TAG,
            "外部引擎子代理已建子会话: session=${event.subSessionId} parent=$parentSessionId member=${event.memberName}"
        )
    }

    /**
     * 外部引擎子代理结束：把最终报告落到子会话并给父会话发完成/失败回执。
     *
     * 回执走与内置子代理相同的 [SubAgentEventBus] 通道（父会话忙碌时搭车、空闲时注入一轮），
     * 因此主会话能像内置引擎一样看到「子代理结束」类回执，而不是只剩一条工具行。
     */
    private suspend fun finishEngineSubagentSession(
        parentSessionId: String,
        event: AgentEvent.SubagentFinished
    ) {
        val child = sessionUseCase.getSessionById(event.subSessionId) ?: return
        // 子会话已进回收站/彻底删除：不再往里写迟到报告，也不给父会话补回执
        if (child.deletedAt != null) return
        val report = event.result.ifBlank {
            context.getString(
                if (event.isError) R.string.subagent_engine_failed_no_detail
                else R.string.subagent_engine_finished_no_result
            )
        }
        messagePersistenceUseCase.persist(event.subSessionId, MessageRole.ASSISTANT, report)
        sessionUseCase.touch(event.subSessionId, messagePersistenceUseCase.nextTimestamp())
        archiveSubAgentReport(event.subSessionId, outcome = if (event.isError) "failed" else "completed")
        subAgentEventBus.emit(
            SubAgentEvent(
                subSessionId = event.subSessionId,
                parentSessionId = child.parentId ?: parentSessionId,
                type = if (event.isError) SubAgentEventType.FAILED else SubAgentEventType.COMPLETED,
                detail = if (event.isError) report else ""
            )
        )
        FileLogger.i(
            TAG,
            "外部引擎子代理已收尾: session=${event.subSessionId} error=${event.isError}"
        )
    }

    /**
     * 主会话被取消/异常退出时，给本轮未回报的外部引擎子代理落一条终止说明并归档，
     * 不留「有任务、无结果」的半截子会话。
     *
     * 刻意不发 [SubAgentEvent]：取消/异常路径不应再把父会话拉起来跑一轮（与用户点停止的意图相反）。
     * 每个子会话独立兜底，一个失败不影响其余收尾。
     */
    private suspend fun abandonEngineSubagentSessions(ids: Collection<String>, reason: String) {
        ids.forEach { id ->
            runCatching {
                val child = sessionUseCase.getSessionById(id) ?: return@forEach
                if (child.deletedAt != null) return@forEach
                messagePersistenceUseCase.persist(id, MessageRole.ASSISTANT, reason)
                sessionUseCase.touch(id, messagePersistenceUseCase.nextTimestamp())
                archiveSubAgentReport(id, outcome = "failed")
                FileLogger.i(TAG, "外部引擎子代理已中止收尾: session=$id")
            }.onFailure { e ->
                FileLogger.w(TAG, "外部引擎子代理中止收尾失败: $id", e)
            }
        }
    }

    /**
     * 外部引擎会话的结论沉淀节流：每完成 [EXTERNAL_CONCLUSION_EVERY_TURNS] 个回合触发一次。
     *
     * 内置引擎在上下文压缩后已零额外调用抽取；外部引擎的上下文在 CLI 里面，App 不压缩它，
     * 所以只能按回合节奏补一次「最近一段历史」的有界摘要。放在后台执行，失败只记日志，
     * 不阻塞下一条消息，也不改变会话历史。
     */
    private fun maybeExtractRecentConclusions(sessionId: String) {
        // 回收站/存储页等旁路删除不会经过 clearSessionRuntimeState：给计数表一个硬上限，避免无界增长
        if (externalConclusionTurnCounts.size > 512) externalConclusionTurnCounts.clear()
        val completed = (externalConclusionTurnCounts[sessionId] ?: 0) + 1
        externalConclusionTurnCounts[sessionId] = completed
        if (completed % EXTERNAL_CONCLUSION_EVERY_TURNS != 0) return
        if (!externalConclusionRunning.add(sessionId)) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                agentWorkflow.extractRecentConclusions(sessionId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLogger.w(TAG, "外部引擎结论沉淀失败: $sessionId", e)
            } finally {
                externalConclusionRunning.remove(sessionId)
            }
        }
    }

    /**
     * 回合结束自动补一条改动账本。
     *
     * 为什么要代码兜底：账本此前**只有**「模型主动调 changelog 工具」这一个入口——
     * 内置引擎仅靠提示词软性要求，外部引擎还要桥连得上。结果就是用户长期看到账本页空白
     * （2026-11-16 用户第三次反馈）。这里改用客观事实：本轮工具调用里成功写过哪些文件，
     * 有改动就自动记一条（标题取用户请求首行，文件清单取实际路径）。
     *
     * 去重：同会话同文件集合在 [AUTO_LEDGER_DEDUP_MS] 内不重复记，避免连续小改刷满账本。
     */
    private fun maybeAutoRecordChange(sessionId: String, request: String, modelRequest: String) {
        val files = turnChangedFiles.toList().take(MAX_AUTO_LEDGER_FILES)
        turnChangedFiles.clear()
        if (files.isEmpty()) return
        // 模型自己已经记过账（本轮调用了 changelog）时不重复补
        if (turnLedgerRecorded) { turnLedgerRecorded = false; return }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val session = sessionUseCase.getSessionById(sessionId) ?: return@runCatching
                val workspace = session.workspacePath.takeIf { it.isNotBlank() } ?: return@runCatching
                val signature = sessionId + "|" + files.sorted().joinToString(",")
                val now = System.currentTimeMillis()
                val last = autoLedgerSignatures[signature]
                if (last != null && now - last < AUTO_LEDGER_DEDUP_MS) return@runCatching
                autoLedgerSignatures[signature] = now
                if (autoLedgerSignatures.size > 256) {
                    val cutoff = now - AUTO_LEDGER_DEDUP_MS
                    autoLedgerSignatures.entries.removeAll { it.value < cutoff }
                }
                val title = (if (request.isNotBlank()) request else modelRequest)
                    .lineSequence().firstOrNull().orEmpty().trim().take(80)
                    .ifBlank { "改动 ${files.size} 个文件" }
                changeLedgerRepository.add(
                    title = title,
                    kind = ChangeKind.OTHER,
                    status = AnnotationStatus.REVIEW,
                    humanSummary = "AI 本轮改动了 ${files.size} 个文件（自动记录）",
                    agentDetail = "自动补录：本轮成功写入的文件清单，模型未自行调用 changelog。",
                    evidence = "",
                    filesJson = buildJsonArray { files.forEach { add(it) } }.toString(),
                    sessionId = sessionId.ifBlank { null },
                    workspacePath = workspace
                )
                FileLogger.i(TAG, "已自动补录改动账本: $title (${files.size} 个文件)")
            }.onFailure { FileLogger.w(TAG, "自动补录改动账本失败: $sessionId", it) }
        }
    }

    /**
     * 归档子代理最终输出到报告 catalog（`~/.aicode/subagent-reports/`）。
     * 子会话被 task(del) 删除后仍可回溯结论；qa/optimizer 报告也能跨会话检索复用。
     */
    private suspend fun archiveSubAgentReport(subSessionId: String, outcome: String) {
        runCatching {
            val session = sessionUseCase.getSessionById(subSessionId) ?: return@runCatching
            val messages = withContext(Dispatchers.IO) { agentMessageDao.getMessagesBySessionOnce(subSessionId) }
            val content = messages.lastOrNull {
                it.role == MessageRole.ASSISTANT.name && it.content.isNotBlank()
            }?.content.orEmpty()
            withContext(Dispatchers.IO) {
                subAgentReportCatalog.record(
                    subSessionId = subSessionId,
                    agentType = session.subagentType ?: "subagent",
                    title = session.title,
                    outcome = outcome,
                    content = content
                )
            }
        }.onFailure { e ->
            FileLogger.w(TAG, "归档子代理报告失败: $subSessionId", e)
        }
    }

    /**
     * 子代理完成/失败通知：父会话忙碌时先入队（由本轮内下一批工具结果搭车送达，见
     * [com.aicode.feature.agent.domain.workflow.StatefulAgentWorkflow]），空闲时立即注入一条系统通知消息触发新一轮。
     * 父代理据此得知子代理结束；正常完成时结果摘要已随通知送达，需完整报告再 `task(action="read")`。
     * 与 terminal 后台通知同机制。
     */
    private fun enqueueSubAgentNotification(event: SubAgentEvent) {
        viewModelScope.launch {
            val title = sessionUseCase.getSessionById(event.subSessionId)?.title ?: "子代理"
            // 摘要只在正常完成时提炼：失败/终止带的是错误原因（detail），再抽正文只会误导。
            // 读整段消息 + 解析 toolArgs 放 IO 线程：长会话的子代理消息量大，不该占主线程。
            val digest = if (event.type == SubAgentEventType.COMPLETED) {
                withContext(Dispatchers.IO) {
                    runCatching { SubAgentDigester.digest(agentMessageDao.getMessagesBySessionOnce(event.subSessionId)) }
                        .onFailure { FileLogger.w(TAG, "子代理结果摘要提取失败: ${event.subSessionId}", it) }
                        .getOrNull()
                }
            } else {
                null
            }
            notifyParentSubAgentFinished(
                parentSessionId = event.parentSessionId,
                subSessionId = event.subSessionId,
                title = title,
                outcome = if (event.type == SubAgentEventType.FAILED) {
                    NotificationOutcome.FAILED
                } else {
                    NotificationOutcome.COMPLETED
                },
                detail = event.detail.takeIf { it.isNotBlank() && event.type == SubAgentEventType.FAILED }
                    ?: gateDetailFor(event),
                resultExcerpt = digest?.excerpt,
                changedFiles = digest?.changedFiles.orEmpty()
            )
        }
    }

    /**
     * 验收门禁：绑了专家团的父会话里，qa 子代理完成即解锁；其它只读子代理仅豁免自身；
     * 实现类子代理（有写文件能力，或无定义文件的默认子代理）完成而门禁未解锁时，在完成
     * 通知的 detail 里随带验收要求（必达，不死锁流程，重派提醒上限见 WorkflowGateStore）。
     * 未绑团返回 null，行为与改动前一致。
     */
    private suspend fun gateDetailFor(event: SubAgentEvent): String? {
        // 廉价判定前置：未绑团的会话（绝大多数）不触达 DB 读与 agents 目录扫描。
        if (event.type != SubAgentEventType.COMPLETED) return null
        val subSession = sessionUseCase.getSessionById(event.subSessionId) ?: return null
        // 门禁只挂在绑了专家团的父会话下的子代理上；未绑团行为与改动前完全一致。
        val parentId = subSession.parentId ?: return null
        if (sessionUseCase.getSessionById(parentId)?.teamName?.isNotBlank() != true) return null
        val subAgentType = subSession.subagentType ?: return null
        // 默认子代理（subagentType="subagent"）没有定义文件，视为实现类（通用代理含写工具）。
        val definition = agentDefinitionRepository.findIncludingDisabled(subAgentType)
        val hasWriteTool = definition?.allowsTool("writeFile") != false
        if (hasWriteTool) {
            return workflowGateStore.reminderFor(parentId, event.subSessionId)
        }
        // 只读定义（qa/Explore/optimizer…）完成只豁免自身；解锁信号只认 qa。
        if (subAgentType == "qa") {
            workflowGateStore.markVerifiedByQa(parentId, event.subSessionId)
        }
        return null
    }

    /**
     * 主会话发给运行中/已完成子代理的消息：收件人忙碌时入队搭车，空闲时触发新一轮。
     * 与 [notifyParentSubAgentFinished] 同分发逻辑，方向相反。
     */
    private suspend fun deliverMessageToSubAgent(event: SubAgentEvent) {
        val senderTitle = sessionUseCase.getSessionById(event.parentSessionId)?.title ?: "主会话"
        deliverAgentMessage(
            recipientSessionId = event.subSessionId,
            senderSessionId = event.parentSessionId,
            senderTitle = senderTitle,
            message = event.detail,
            fromParent = true
        )
    }

    /** 子代理发给主会话的消息：同上，收件人为主会话。 */
    private suspend fun deliverMessageToParent(event: SubAgentEvent) {
        val senderTitle = sessionUseCase.getSessionById(event.subSessionId)?.title ?: "子代理"
        deliverAgentMessage(
            recipientSessionId = event.parentSessionId,
            senderSessionId = event.subSessionId,
            senderTitle = senderTitle,
            message = event.detail,
            fromParent = false
        )
    }

    /**
     * 投递一条代理间消息：收件人忙碌时入 [AgentNotificationCenter]（本轮内工具结果搭车，或整轮结束后兜底），
     * 空闲时以一条通知消息触发其新一轮。消息正文随通知一并送达，收件方无需再另行读取。
     */
    private suspend fun deliverAgentMessage(
        recipientSessionId: String,
        senderSessionId: String,
        senderTitle: String,
        message: String,
        fromParent: Boolean
    ) {
        if (message.isBlank()) return
        if (sessionUseCase.getSessionById(recipientSessionId) == null) return
        val item = PendingNotification(
            kind = AgentNotificationKind.AGENT_MESSAGE,
            sourceId = senderSessionId,
            title = senderTitle,
            outcome = NotificationOutcome.COMPLETED,
            message = message,
            fromParent = fromParent
        )
        deliverSystemEvent(recipientSessionId, item)
    }

    /**
     * 向父会话投递一条子代理结束通知：父会话忙碌时入队搭车，空闲时立即注入触发新一轮。
     * 失败与被终止都要带上原因，否则父代理只知道「没成」，还得再 read 一次才可能拿到线索。
     */
    private suspend fun notifyParentSubAgentFinished(
        parentSessionId: String,
        subSessionId: String,
        title: String,
        outcome: NotificationOutcome,
        detail: String?,
        resultExcerpt: String? = null,
        changedFiles: List<String> = emptyList()
    ) {
        val item = PendingNotification(
            kind = AgentNotificationKind.SUBAGENT,
            sourceId = subSessionId,
            title = title,
            outcome = outcome,
            detail = detail,
            resultExcerpt = resultExcerpt,
            changedFiles = changedFiles
        )
        deliverSystemEvent(parentSessionId, item)
    }

    /**
     * 后台命令（notify=true）结束后的回调。
     *
     * - 会话忙碌：入队 [agentNotificationCenter]，由本轮内下一批工具结果搭车送达（AI 当轮即可感知，
     *   省掉「等本轮结束再起一轮」的 LLM 往返）；整轮再没有工具调用时由 [flushPendingNotifications] 兜底。
     * - 会话空闲：立即以一条系统通知消息触发 Agent 新一轮。
     *
     * 兜底路径用 user 消息而非 assistant(tool_call) + tool_result 消息对：后者会与原 terminal 工具调用的
     * tool 结果在落库顺序上错位（后台回调异步触发，可能抢先于原 terminal 结果落库），导致 messages
     * 违反 OpenAI「assistant(tool_calls) → tool 结果紧跟」的配对约束，上游返回 400。user 消息无需与
     * 任何 tool_call 配对，天然不破坏顺序。通知文本带围栏说明，防止 AI 误判为用户的新指令或批准；
     * AI 据此用 terminal(read) 取回完整输出。
     *
     * 不自行 persist 通知、用 isAutoTrigger=false 走 enqueueAgentRequest 正常流程：由
     * executeAgentRequestStream 统一 persist 这条 user 消息，workflow 的 InitRequest 追加的同一条
     * UserMessage 即是它，避免重复落库或出现空占位消息。
     */
    private fun handleBackgroundCommandFinished(event: TabFinishedEvent) {
        val sessionId = event.sourceSessionId ?: return
        val jobActive = sessionJobs[sessionId]?.isActive == true
        val currentSid = _currentSessionId.value
        FileLogger.d(TAG, "handleBgFinished: eventSid=$sessionId currentSid=$currentSid jobActive=$jobActive state=${_agentStates.value[sessionId]}")
        val item = event.toPendingNotification()
        deliverSystemEvent(sessionId, item)
    }

    /**
     * 统一投递一条系统事件给指定会话：忙碌则入 [agentNotificationCenter]，由本轮内工具结果搭车送达；
     * 空闲则以一条系统通知消息触发新一轮。后台任务完成、子代理结束、代理间消息、模式切换共用此分发，
     * 避免各处重复判断忙碌/空闲。
     */
    private fun deliverSystemEvent(sessionId: String, item: PendingNotification) {
        if (sessionJobs[sessionId]?.isActive == true) {
            agentNotificationCenter.enqueue(sessionId, item)
            return
        }
        viewModelScope.launch {
            val accepted = enqueueAgentRequest(
                request = AgentNotificationFormatter.buildMessage(listOf(item)),
                projectRoot = _currentWorkspace.value,
                targetSessionId = sessionId
            )
            if (!accepted) {
                // 硬阈值暂停拦截：通知回收入中心，解除暂停后由 flushPendingNotifications 补投。
                agentNotificationCenter.enqueue(sessionId, item)
            }
        }
    }

    private fun TabFinishedEvent.toPendingNotification() = PendingNotification(
        kind = AgentNotificationKind.BACKGROUND_TASK,
        sourceId = tabId,
        title = title,
        outcome = if (exitCode == 0) NotificationOutcome.COMPLETED else NotificationOutcome.FAILED,
        command = command,
        exitCode = exitCode,
        tailOutput = tailOutput
    )

    /**
     * 本轮结束后的兜底送达：把仍留在队列里的通知合并成一条消息发送。
     * 已被工具结果搭车送达的通知此时已 ack 移除，取到空则什么都不做。
     */
    private fun flushPendingNotifications(sessionId: String) {
        // 暂停会话不 drain：通知保留在中心，解除暂停/交接后下一轮可补投，避免丢失。
        if (sessionId in pausedHandoffSessions) return
        val items = agentNotificationCenter.drain(sessionId)
        if (items.isEmpty()) return
        FileLogger.d(TAG, "flushPendingNotifications: sid=$sessionId items=${items.size} state=${_agentStates.value[sessionId]}")
        viewModelScope.launch {
            enqueueAgentRequest(
                request = AgentNotificationFormatter.buildMessage(items),
                projectRoot = _currentWorkspace.value,
                targetSessionId = sessionId
            )
        }
    }

    /**
     * 提交一条 agent 请求：空闲直接执行、忙碌入队；返回 false 表示被硬阈值暂停拦截（调用方应保留草稿）。
     */
    fun enqueueAgentRequest(
        request: String,
        modelRequest: String = request,
        currentFile: String? = null,
        selectedCode: String? = null,
        projectRoot: String = "",
        inputImages: List<AgentImage> = emptyList(),
        inputAttachments: List<AgentAttachment> = emptyList(),
        isAutoTrigger: Boolean = false,
        targetSessionId: String? = null,
        intentType: String? = null,
        persistUserMessage: Boolean = true
    ): Boolean {
        val sid = targetSessionId ?: _currentSessionId.value
        // 交接类命令直触快照：零模型调用、只读本地历史并复制剪贴板，与进行中的回合/后台
        // CLI/暂停态都不冲突（交接时机恰恰常是后台还在跑），必须赶在一切排队/忙碌判定之前
        // 放行——否则会被塞进队列既不执行也不提示，看起来就是「没反应」。（2026-11-17）
        if (sid != null && isHandoffCommand(request)) {
            runResolvedCommand(ResolvedCommand.Action(handoffCommandHandler, ""), request, sid)
            return true
        }
        // 外部引擎子会话只读：不仅聊天面板要拦，随记「发给 AI」等旁路入口也不能把消息
        // 送进内置工作流（子会话 engine=null，父会话 engine!=null）。
        if (sid != null) {
            val child = subSessionsByParent.value.values.asSequence()
                .flatten().firstOrNull { it.id == sid }
            val parent = child?.parentId?.let { pid -> sessions.value.firstOrNull { it.id == pid } }
            if (child != null && child.engine == null && parent?.engine != null) return false
        }
        // 硬阈值暂停：拒绝一切新请求（含系统通知），避免继续膨胀上下文污染项目；
        // 同时把交接面板重新亮出来（用户手动切回旧会话时告知原因与出口）。
        if (sid != null && sid in pausedHandoffSessions) {
            _handoffPrompt.value = HandoffPrompt(sid, pausedHandoffSessions.getValue(sid), paused = true)
            return false
        }
        // 「后台还有 CLI 进程在跑」也算忙碌：回合已收尾但后台子代理未结束时，CLI 进程仍存活。
        // 此时直接起新回合会被引擎判定为「另一进程正在处理同一内容」而强制截断。
        val isCurrentRunning = sid != null && (
            sid in stoppingSessions ||
                hasLiveEngineProcess(sid) ||
                SessionRunState.isRunning(
                    hasActiveSessionJob = sessionJobs[sid]?.isActive == true,
                    hasActiveCommandJob = commandJobs[sid]?.isActive == true,
                    sessionInRunningCommands = sid in _runningCommandSessions.value
                )
            )
        // 跨会话并发上限：本会话没在跑、但别的会话已占满并发数 → 同样入队等待。
        // 与「同会话排队」共用一套队列与续跑机制（processNextInQueue），只是多一个触发条件。
        val overConcurrencyLimit = sid != null && !isCurrentRunning &&
            sessionJobs.count { (otherSid, job) -> job.isActive && otherSid != sid } >= MAX_CONCURRENT_RUNNING_SESSIONS
        if (overConcurrencyLimit) FileLogger.i(TAG, "并发会话已达上限 $MAX_CONCURRENT_RUNNING_SESSIONS，请求入队: sid=$sid")
        // 外部引擎主代理忙碌时，问题/反馈类短消息交给只读旁路助手先答，主代理继续跑；
        // 任务类长消息仍走队列，避免只读子会话接了一个需要改文件的任务。
        if (isCurrentRunning && sid != null && !isAutoTrigger && sid == _currentSessionId.value &&
            currentSessionEngine.value != null && sid !in stoppingSessions &&
            subSessionsByParent.value.values.none { list -> list.any { it.id == sid } } &&
            com.aicode.feature.agent.domain.workflow.ReplySidecar.shouldHandle(request)
        ) {
            startReplySidecar(
                parentId = sid,
                request = request,
                projectRoot = projectRoot.ifEmpty { _currentWorkspace.value },
                images = inputImages,
                attachments = inputAttachments
            )
            return true
        }
        if (isCurrentRunning || overConcurrencyLimit) {
            val req = QueuedRequest(
                id = UUID.randomUUID().toString(),
                request = request,
                modelRequest = modelRequest,
                currentFile = currentFile,
                selectedCode = selectedCode,
                projectRoot = projectRoot,
                inputImages = inputImages,
                inputAttachments = inputAttachments,
                isAutoTrigger = isAutoTrigger,
                intentType = intentType,
                persistUserMessage = persistUserMessage
            )
            val currentList = _queuedRequests.value[sid] ?: emptyList()
            _queuedRequests.value = _queuedRequests.value + (sid to (currentList + req))
            // 入队后补一次调度（防御性）：队列正常由活跃 job 的完成回调消费，
            // 若存在「job 已死但占用标记未清」的边缘状态，这里兜底启动队首。
            // processNextInQueue 自带三重守卫（暂停会话/命令占用/活跃 job），
            // 正常路径下是安全的空操作；不会与其它消费入口双重消费（主线程串行 + 同步注册）。
            processNextInQueue(sid)
        } else {
            executeAgentRequestStream(
                request = request,
                modelRequest = modelRequest,
                currentFile = currentFile,
                selectedCode = selectedCode,
                projectRoot = projectRoot,
                inputImages = inputImages,
                inputAttachments = inputAttachments,
                targetSessionId = sid,
                isAutoTrigger = isAutoTrigger,
                intentType = intentType,
                persistUserMessage = persistUserMessage
            )
        }
        return true
    }

    /**
     * 本会话或其子代理会话是否仍有 CLI 进程存活。
     *
     * 后台子代理是独立会话、独立 CLI 进程：父会话回合结束后它仍可能在跑。此时若直接起新回合，
     * 引擎会因「另一进程正在处理同一会话/项目」而报错截断（用户 2026-11-16 再次反馈）。
     * 所以父会话忙碌判定必须把子会话进程也算进来。
     */
    private fun hasLiveEngineProcess(sessionId: String): Boolean {
        if (engineProcessRegistry.isActive(sessionId)) return true
        val children = subSessionsByParent.value[sessionId].orEmpty()
        return children.any { engineProcessRegistry.isActive(it.id) }
    }

    /**
     * 主代理忙碌时的只读旁路助手：建一个子会话（独立 CLI session id），用 PLAN/只读档回答，
     * 主代理继续跑。子会话会出现在侧栏父会话下，用户可点入查看。
     */
    private fun startReplySidecar(
        parentId: String,
        request: String,
        projectRoot: String,
        images: List<com.aicode.feature.agent.domain.model.AgentImage>,
        attachments: List<AgentAttachment>
    ) {
        viewModelScope.launch {
            val parent = runCatching { sessionUseCase.getSessionById(parentId) }.getOrNull()
            if (parent == null || parent.deletedAt != null) {
                enqueueAgentRequest(
                    request = request,
                    projectRoot = projectRoot,
                    inputAttachments = attachments,
                    targetSessionId = parentId
                )
                return@launch
            }
            // 只读档：Claude plan / Codex read-only / OpenCode plan；子会话语义档同时锁 PLAN。
            val planMode = com.aicode.feature.agent.domain.engine.EngineModeCatalog
                .entriesFor(parent.engine)
                .firstOrNull { it.semantic == com.aicode.feature.agent.domain.model.AgentMode.PLAN }
                ?.id
            // 解析不到只读档就不开旁路：宁可排队，也不能用一个可写档去和主代理并发改文件。
            if (planMode == null) {
                enqueueAgentRequest(
                    request = request,
                    projectRoot = projectRoot,
                    inputAttachments = attachments,
                    targetSessionId = parentId
                )
                return@launch
            }
            val childId = UUID.randomUUID().toString()
            val child = sessionUseCase.newSubSessionEntity(
                title = context.getString(R.string.chat_sidecar_title, request.take(16)),
                parentId = parentId,
                parent = parent,
                subagentType = context.getString(R.string.chat_sidecar_member_name),
                id = childId,
                mode = com.aicode.feature.agent.domain.model.AgentMode.PLAN
            ).copy(
                engine = parent.engine,
                engineMode = planMode,
                teamName = null
            )
            val created = runCatching { sessionUseCase.upsertSession(child) }.isSuccess
            if (!created) {
                enqueueAgentRequest(
                    request = request,
                    projectRoot = projectRoot,
                    inputAttachments = attachments,
                    targetSessionId = parentId
                )
                return@launch
            }
            val accepted = enqueueAgentRequest(
                request = request,
                modelRequest = com.aicode.feature.agent.domain.workflow.ReplySidecar.prompt(request),
                projectRoot = projectRoot,
                inputImages = images,
                inputAttachments = attachments,
                isAutoTrigger = true,
                targetSessionId = childId
            )
            if (accepted) {
                _runningEngineSubagents.update { it + childId }
                // 旁路回答完成后合并回主会话：主代理继续跑，用户不必切到子会话才能看到反馈。
                viewModelScope.launch {
                    withTimeoutOrNull(15_000) {
                        agentStates.first { state ->
                            state[childId] is AgentUIState.Loading || state[childId] is AgentUIState.Streaming
                        }
                    }
                    withTimeoutOrNull(30 * 60_000L) {
                        agentStates.first { state ->
                            val s = state[childId]
                            s !is AgentUIState.Loading && s !is AgentUIState.Streaming
                        }
                    }
                    _runningEngineSubagents.update { it - childId }
                    val answer = runCatching {
                        agentMessageDao.getMessagesBySessionOnce(childId)
                    }.getOrDefault(emptyList())
                        .lastOrNull { it.role == MessageRole.ASSISTANT.name && it.content.isNotBlank() }
                        ?.content
                        ?.trim()
                    val text = if (!answer.isNullOrBlank()) {
                        context.getString(R.string.chat_sidecar_inline_reply, answer.take(2000))
                    } else {
                        context.getString(R.string.chat_sidecar_inline_pointer)
                    }
                    runCatching {
                        messagePersistenceUseCase.persist(parentId, MessageRole.ASSISTANT, text)
                    }
                    // 跨会话待办合并：把子会话（子代理）的待办快照合并回父会话，父会话的任务卡
                    // 能实时看到子代理进度；子代理全部完成后父卡也满足 allDone 自动收起。
                    // 语义：只复制 subject 命中的完成态待办（改挂到父 sessionId），不搬未完成项，
                    // 避免父会话卡片被「别人的计划」污染。
                    runCatching {
                        val childTodos = todoItemDao.getBySessionOnce(childId)
                        val parentTodos = todoItemDao.getBySessionOnce(parentId)
                        val parentSubjects = parentTodos.map { it.subject }.toHashSet()
                        val now = System.currentTimeMillis()
                        val completedToMerge = childTodos
                            .filter { it.status == "COMPLETED" && it.subject in parentSubjects }
                            .map {
                                it.copy(
                                    id = "parent-$parentId-" + it.subject.hashCode(),
                                    sessionId = parentId,
                                    createdAt = now,
                                    updatedAt = now
                                )
                            }
                        if (completedToMerge.isNotEmpty()) {
                            todoItemDao.upsertAll(completedToMerge)
                            FileLogger.i(TAG, "子代理完成，合并 ${completedToMerge.size} 项已完成待办回父会话 $parentId")
                        }
                    }
                }
                android.widget.Toast.makeText(
                    context,
                    context.getString(R.string.chat_sidecar_started),
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            } else {
                // 旁路没跑起来（并发满/暂停）：清掉空子会话，原消息回落到父会话队列
                runCatching { sessionUseCase.purgeSession(childId) }
                android.widget.Toast.makeText(
                    context,
                    context.getString(R.string.chat_sidecar_failed),
                    android.widget.Toast.LENGTH_SHORT
                ).show()
                enqueueAgentRequest(
                    request = request,
                    projectRoot = projectRoot,
                    inputAttachments = attachments,
                    targetSessionId = parentId
                )
            }
        }
    }

    /** 从当前会话队列移除指定条目（队列面板删除按钮）。 */
    fun removeQueuedRequest(id: String) {
        val sid = _currentSessionId.value ?: return
        val queue = _queuedRequests.value[sid] ?: return
        _queuedRequests.value = _queuedRequests.value + (sid to queue.filterNot { it.id == id })
    }

    /**
     * 把当前会话队列中某条消息提交给子代理处理：从队列移除，复用只读旁路助手链路
     * （建子会话 + PLAN 只读档 + 派发 + 回答合并回主会话），主会话继续跑不被打断。
     */
    fun delegateQueuedToSubagent(id: String) {
        val sid = _currentSessionId.value ?: return
        val queue = _queuedRequests.value[sid] ?: return
        val req = queue.firstOrNull { it.id == id } ?: return
        _queuedRequests.value = _queuedRequests.value + (sid to queue.filterNot { it.id == id })
        android.widget.Toast.makeText(
            context,
            R.string.queue_delegate_toast,
            android.widget.Toast.LENGTH_SHORT
        ).show()
        startReplySidecar(
            parentId = sid,
            request = req.request,
            projectRoot = req.projectRoot.ifEmpty { _currentWorkspace.value },
            images = req.inputImages,
            attachments = req.inputAttachments
        )
    }

    /** 编辑当前会话队列条目的文本（队列面板编辑）。 */
    fun updateQueuedRequest(id: String, newText: String) {
        val text = newText.trim()
        if (text.isEmpty()) return
        val sid = _currentSessionId.value ?: return
        val queue = _queuedRequests.value[sid] ?: return
        _queuedRequests.value = _queuedRequests.value + (sid to queue.map { req ->
            if (req.id != id) req
            else req.copy(request = text, modelRequest = syncQueuedModelRequest(req, text))
        })
    }

    /**
     * 用编辑后的文本重建 modelRequest：无附件注入时与 request 同步；有附件注入时
     * （拼成 `request + "\n\n" + 附件清单`）只替换文本前缀、保留附件部分。
     */
    private fun syncQueuedModelRequest(req: QueuedRequest, newText: String): String {
        if (req.modelRequest == req.request) return newText
        val prefix = req.request.trimEnd()
        return if (req.modelRequest.startsWith(prefix)) {
            newText.trimEnd() + req.modelRequest.removePrefix(prefix)
        } else {
            newText
        }
    }

    /**
     * 把当前会话队列中某条消息立即插入正在运行的轮次。
     *
     * - 内置引擎：从队列移除，转成用户插话通知交给 [deliverSystemEvent]——忙碌时搭车注入
     *   本批工具结果，AI 当前轮即可感知；空闲时作为新一轮用户消息发送。
     * - 外部 CLI 引擎：一次回合一个进程、stdin 写完即关，没有「本轮内再注入」的通道，也不
     *   应打断正在跑的回合（进程内若有长工具/文件改动，杀掉会丢现场）。方案 B：把该消息标记
     *   [QueuedRequest.isPriority] 并移到队首，[processNextInQueue] 优先消费——当前回合自然
     *   结束的瞬间该消息立即接管处理，从用户视角接近「马上注意到」，且零中断风险。
     */
    fun interjectQueuedRequest(id: String) {
        val sid = _currentSessionId.value ?: return
        val queue = _queuedRequests.value[sid] ?: return
        val req = queue.firstOrNull { it.id == id } ?: return
        if (currentSessionEngine.value != null) {
            // 外部引擎：提权到队首 + 优先级标记，当前回合结束后立即接管（不杀进程）。
            val promoted = req.copy(isPriority = true)
            val updated = queue.filterNot { it.id == id }.toMutableList().apply { add(0, promoted) }
            _queuedRequests.value = _queuedRequests.value + (sid to updated)
            android.widget.Toast.makeText(
                context,
                R.string.queue_interject_queued_first,
                android.widget.Toast.LENGTH_SHORT
            ).show()
            // 空闲时立即消费（processNextInQueue 自带守卫：活跃 job 在跑会自动忽略，
            // 交给当前回合结束后的收尾回调；空闲则马上启动插队消息）。
            processNextInQueue(sid)
            return
        }
        _queuedRequests.value = _queuedRequests.value + (sid to queue.filterNot { it.id == id })
        android.widget.Toast.makeText(
            context,
            R.string.queue_interject_toast,
            android.widget.Toast.LENGTH_SHORT
        ).show()
        deliverSystemEvent(
            sid,
            PendingNotification(
                kind = AgentNotificationKind.USER_MESSAGE,
                sourceId = sid,
                title = "",
                outcome = NotificationOutcome.COMPLETED,
                message = req.request
            )
        )
    }

    /**
     * 跨会话调度：本会话收尾后，若有别的会话因「并发上限」在排队，补起一个。
     *
     * 同会话排队由 [processNextInQueue] 消费（活跃 job 的完成回调驱动）；但并发上限入队的会话
     * **没有活跃 job**，没人替它续跑。这里在任一会话收尾时统一补位，保证不饿死。
     */
    private fun processQueuesAfterSlotFreed() {
        val runningOthers = sessionJobs.count { (_, job) -> job.isActive }
        if (runningOthers >= MAX_CONCURRENT_RUNNING_SESSIONS) return
        // 按会话轮转找一个能跑的队列（跳过暂停会话），一次只补一个，避免瞬间超额
        val candidate = _queuedRequests.value.entries
            .firstOrNull { (sid, list) ->
                list.isNotEmpty() &&
                    sessionJobs[sid]?.isActive != true &&
                    sid !in pausedHandoffSessions &&
                    sid !in _runningCommandSessions.value
            } ?: return
        processNextInQueue(candidate.key)
    }

    /** 队列等待重试：3 秒后再看一次，队列清空或停止即自然结束；不常驻轮询。 */
    private fun scheduleQueueRetry(sessionId: String) {
        if (queueRetryJobs[sessionId]?.isActive == true) return
        queueRetryJobs[sessionId] = viewModelScope.launch(Dispatchers.IO) {
            delay(3_000)
            queueRetryJobs.remove(sessionId)
            processNextInQueue(sessionId)
        }
    }

    private fun processNextInQueue(sessionId: String) {
        // 旧 CLI 进程尚未真正退出时绝不启动下一轮，否则同会话两份 --resume 并行。
        if (sessionId in stoppingSessions) return
        val queue = _queuedRequests.value[sessionId] ?: return
        // 后台子代理仍在跑的残留 CLI：排队等待它自然退出，不截断、不抢跑。
        if (hasLiveEngineProcess(sessionId)) {
            FileLogger.i(TAG, "后台 CLI（含子代理）仍在运行，队列等待: sid=$sessionId")
            scheduleQueueRetry(sessionId)
            return
        }
        // 跨进程会话锁：其它 App 进程/上个进程的 CLI 仍占着会话时同样只等待。
        // 外部引擎在真正 spawn 前还会再确认一次（见 executeAgentRequestStream）。
        // 非挂起上下文：从已加载的会话列表取 engine，避免 suspend 调用。
        val sessionIsExternal = sessions.value.firstOrNull { it.id == sessionId }?.engine != null
        if (sessionIsExternal && engineSessionLock.isHeldByOther(sessionId)) {
            FileLogger.i(TAG, "会话锁被其它进程占用，队列等待: sid=$sessionId")
            scheduleQueueRetry(sessionId)
            return
        }
        // 消费闸门（规则见 SessionRunState.shouldConsumeQueue），四类情况都不消费：
        // - 已有活跃 job（可能是本次收尾前由通知合并/flush 等入口启动的）：避免队列被
        //   多个收尾入口重复消费、同一会话并发跑两个 job。传给 isOwnJob 的是「是否已被
        //   某个活跃 job 接管」的取反——有 job 在跑就说明会话已被接管，本轮不该再消费；
        // - 暂停会话：保留待发请求，交接后用户到新会话重新发起；
        // - 斜杠命令执行期：动作类命令内联跑、不注册 sessionJobs，此时消费会与命令并行
        //   启动 agent 回合（同会话状态竞态）；命令 finally 收尾时会自行接续队列；
        // - 队列为空：无事可做。
        val takenOverByActiveJob = sessionJobs[sessionId]?.isActive == true
        // 跨会话并发上限：本会话虽空闲，但其它会话已占满名额时不能启动，留给补位入口。
        val overConcurrencyLimit =
            sessionJobs.count { (otherSid, job) -> job.isActive && otherSid != sessionId } >=
                MAX_CONCURRENT_RUNNING_SESSIONS
        if (!SessionRunState.shouldConsumeQueue(
                isOwnJob = !takenOverByActiveJob,
                queuedCount = queue.size,
                paused = sessionId in pausedHandoffSessions,
                commandRunning = sessionId in _runningCommandSessions.value,
                overConcurrencyLimit = overConcurrencyLimit
            )
        ) return
        // 优先消费 isPriority 的强制插队消息（方案 B：外部引擎不杀进程，
        // 当前回合结束后第一条就是它）；无优先级标记则按 FIFO 队首。
        val next = queue.firstOrNull { it.isPriority } ?: queue.firstOrNull() ?: return
        val consumedRemaining = queue.filterNot { it.id == next.id }
        _queuedRequests.value = _queuedRequests.value + (sessionId to consumedRemaining)
        executeAgentRequestStream(
            request = next.request,
            modelRequest = next.modelRequest,
            currentFile = next.currentFile,
            selectedCode = next.selectedCode,
            projectRoot = next.projectRoot,
            inputImages = next.inputImages,
            inputAttachments = next.inputAttachments,
            targetSessionId = sessionId,
            isAutoTrigger = next.isAutoTrigger,
            intentType = next.intentType,
            persistUserMessage = next.persistUserMessage
        )
    }

    /**
     * 执行斜杠命令：先把命令文本作为用户消息落库（进入对话上下文），再按类型派发——
     * 内置命令走本地动作，技能则把其正文作为本轮指令触发 agent 回合。
     * 执行期间标记为命令占用（防新消息并行执行），结束后接续队列中排队的下一条。
     */
    private fun runResolvedCommand(resolved: ResolvedCommand, input: String, sessionId: String) {
        val job = viewModelScope.launch {
            _runningCommandSessions.value = _runningCommandSessions.value + sessionId
            try {
                messagePersistenceUseCase.persist(sessionId, MessageRole.USER, input)
                sessionUseCase.touch(sessionId, messagePersistenceUseCase.nextTimestamp())
                when (resolved) {
                    is ResolvedCommand.Action -> resolved.handler.execute(this@AIAgentViewModel, resolved.args)
                    is ResolvedCommand.SkillCommand -> runSkill(resolved.skill, resolved.args)
                }
            } finally {
                _runningCommandSessions.value = _runningCommandSessions.value - sessionId
                processNextInQueue(sessionId)
            }
        }
        commandJobs[sessionId] = job
        job.invokeOnCompletion { commandJobs.remove(sessionId, job) }
    }

    fun executeAgentRequestStream(
        request: String,
        modelRequest: String = request,
        currentFile: String? = null,
        selectedCode: String? = null,
        projectRoot: String = "",
        inputImages: List<AgentImage> = emptyList(),
        inputAttachments: List<AgentAttachment> = emptyList(),
        targetSessionId: String? = null,
        isAutoTrigger: Boolean = false,
        /** 本条用户消息的类型标签键（仅 USER 行落库）；模型侧瞬态说明由调用方并入 modelRequest。 */
        intentType: String? = null,
        persistUserMessage: Boolean = true,
        /** 子代理等场景：已预设会话标题，跳过首条消息的标题推导/生成，保留预设标题。 */
        skipTitleUpdate: Boolean = false
    ): Job = viewModelScope.launch {
        val sessionId = targetSessionId ?: ensureSession()
        if (sessionId.isBlank()) {
            FileLogger.w(TAG, "工作区未就绪，跳过请求")
            return@launch
        }
        // 外部引擎：跨进程会话锁。同会话已有回合在跑（含上个 App 进程遗留的 CLI）时
        // **只排队等待**，绝不杀进程——用户明确要求发消息不得打断后台任务。
        val isExternalEngine = sessionUseCase.getSessionById(sessionId)?.engine != null
        if (isExternalEngine && !engineSessionLock.tryAcquire(sessionId)) {
            FileLogger.i(TAG, "同会话已有引擎回合在跑，消息排队: sid=$sessionId")
            val queued = QueuedRequest(
                id = UUID.randomUUID().toString(),
                request = request,
                modelRequest = modelRequest,
                currentFile = currentFile,
                selectedCode = selectedCode,
                projectRoot = projectRoot,
                inputImages = inputImages,
                inputAttachments = inputAttachments,
                isAutoTrigger = isAutoTrigger,
                intentType = intentType,
                persistUserMessage = persistUserMessage
            )
            _queuedRequests.value = _queuedRequests.value +
                (sessionId to (listOf(queued) + (_queuedRequests.value[sessionId] ?: emptyList())))
            scheduleQueueRetry(sessionId)
            return@launch
        }
        if (isExternalEngine) {
            // 回合结束（含取消/失败）自动释放锁；进程被杀时由下一进程按 pid 判陈旧锁。
            coroutineContext[Job]?.invokeOnCompletion { engineSessionLock.release(sessionId) }
        }
        // 意图纠正埋点：用户在上一轮 AI 回复后又发一条消息，且与上一轮用户消息高度相似
        // （重述/改口/重发）→ 记一次纠正信号。只看相邻两条，不做语义判断，低成本且不误伤普通追问。
        if (persistUserMessage && !isAutoTrigger && !request.startsWith("/")) {
            recordIntentCorrectionIfAny(sessionId, request)
        }
        // 硬阈值暂停兜底：排队消费/直调等所有执行入口在此统一拒绝（队列保留不丢）。
        // 放行 /compress：暂停的会话往往正是最需要压缩的，压缩成功后自动解除暂停。
        // 放行 /handoff 与「准备交接」：暂停的会话用户常需要直接快照交接走人。
        if (sessionId in pausedHandoffSessions &&
            !request.trim().startsWith("/compress") &&
            !request.trim().startsWith("/handoff") &&
            request.trim() != HANDOFF_PHRASE
        ) {
            _handoffPrompt.value = HandoffPrompt(sessionId, pausedHandoffSessions.getValue(sessionId), paused = true)
            return@launch
        }
        // 「准备交接」/「/handoff」：直触快照交接，不进入模型回合（enqueueAgentRequest
        // 入口已提前放行；此处兜底覆盖直调路径）。
        if (isHandoffCommand(request)) {
            runResolvedCommand(ResolvedCommand.Action(handoffCommandHandler, ""), request, sessionId)
            return@launch
        }
        // 命令分流：命中斜杠命令（内置命令或技能）时，不走 agent workflow，直接执行命令操作
        // （命令文本已作为用户消息落库，进入对话上下文）。不注册 sessionJobs，
        // 因此 isRunning 保持 false，/compress 等命令内部的自检可以正常工作。
        if (request.startsWith("/")) {
            slashCommandRegistry.resolve(request)?.let { command ->
                runResolvedCommand(command, request, sessionId)
                return@launch
            }
        }
        // 兼容历史会话：若会话尚未持久化绑定 providerId/model，发消息时将其固化，避免后续默认模型变动影响已有会话。
        // CLI 引擎会话跳过：其 model 是 CLI 侧模型名（providerId 恒空），回填会把用户选的 CLI 模型覆盖成内置默认（发版 qa P0-1）
        val currentSession = sessionUseCase.getSessionById(sessionId)
        if (currentSession != null && currentSession.engine == null && (currentSession.providerId.isNullOrBlank() || currentSession.model.isNullOrBlank())) {
            val defaultProviderId = defaultModelSettingsRepository.getDefaultProviderId().takeIf { it.isNotBlank() }
            val defaultModel = defaultModelSettingsRepository.getDefaultModel().takeIf { it.isNotBlank() }
            if (defaultProviderId != null && defaultModel != null) {
                sessionUseCase.updateProviderModel(sessionId, defaultProviderId, defaultModel)
            }
        }

        coroutineContext[Job]?.let { sessionJobs[sessionId] = it }
        FileLogger.d(TAG, "stream start: sid=$sessionId prevState=${_agentStates.value[sessionId]} isAutoTrigger=$isAutoTrigger")
        // 本轮开始即清除「中断」标记；若进程在此后被杀，记录会留在磁盘供下次识别。
        _interruptedSessions.update { it - sessionId }
        runCatching { sessionRunStateStore.markRunning(sessionId, request) }
        // 本轮改动文件收集器：「AI 忘了调 changelog」是账本长期空着的根因，这里从工具调用
        // 客观收集被写过的文件，回合结束时自动补一条账本，不依赖模型自觉。
        turnChangedFiles.clear()
        turnLedgerRecorded = false
        setAgentState(sessionId, AgentUIState.Streaming)
        acquireKeepalive()

        // 声明在 try 外：finally 需要据此判断本轮是否正常完成，决定是否续跑 goal。
        var turnSucceeded = false
        // 本轮是否处于 goal 自主循环（用于「打断即暂停」）与本轮是否有活动（用于空回合熔断）。
        var goalActiveAtTurn = false
        var turnHadActivity = false
        val isGoalTurn = !persistUserMessage
        // 本轮由外部引擎派生、尚未回报的子代理会话：引擎异常退出/取消时据此一并收尾，
        // 避免侧栏留下「有任务、无结果」的半截子会话。声明在 try 外，catch 收尾要用。
        val pendingEngineSubagents = LinkedHashSet<String>()
        // 本轮派生过的子代理（含已结束的）：finally 统一从「运行中」集合移除，
        // 即使桥接漏发 Finished 也不会让侧栏永远转圈。
        val spawnedEngineSubagents = HashSet<String>()
        // 本轮已收尾的外部子代理：同一会话只落一次报告、只发一次回执（桥接的 Failed
        // 兜底与随后的 Finished 事件可能成对到达，重复收尾会覆盖归档、重复打扰父会话）。
        val closedEngineSubagents = HashSet<String>()
        try {
            var failed = false
            // 必须在插入本次用户消息之前读取历史：workflow 会自己 add(userRequest)，避免重复。
            val historyStartedNs = System.nanoTime()
            FileLogger.memoryCheckpoint(
                TAG,
                "history.start",
                details = "operation=$historyStartedNs requestChars=${request.length} attachments=${inputAttachments.size}"
            )
            val history = messagePersistenceUseCase.buildHistory(sessionId, SessionUseCase.PENDING_TOOL_MARKER)
            FileLogger.memoryCheckpoint(
                TAG,
                "history.ready",
                elapsedMs = (System.nanoTime() - historyStartedNs) / 1_000_000,
                details = "operation=$historyStartedNs messages=${history.size}"
            )
            val isFirst = history.isEmpty()

            val userMsgId = UUID.randomUUID().toString()
            if (!persistUserMessage) {
                // 目标续跑等内部轮次：不落库、不建检查点，仅把指令作为本轮用户消息发给模型。
            } else if (!isAutoTrigger) {
                messagePersistenceUseCase.persist(sessionId, MessageRole.USER, request, id = userMsgId,
                    attachments = inputAttachments, intentType = intentType)
                checkpointManager.createCheckpoint(sessionId, userMsgId, request)
                if (isFirst && !skipTitleUpdate) {
                    sessionUseCase.updateTitle(sessionId, sessionUseCase.deriveTitle(request))
                    // 后台异步用 LLM 生成更贴切的标题替换临时标题；失败/取不到时保留临时标题
                    viewModelScope.launch {
                        agentWorkflow.generateTitle(sessionId, request)?.let { sessionUseCase.updateTitle(sessionId, it) }
                    }
                }
            } else {
                messagePersistenceUseCase.persist(sessionId, MessageRole.USER, modelRequest, id = userMsgId,
                    attachments = inputAttachments)
            }
            messagePersistenceUseCase.invalidateHistory(sessionId)
            sessionUseCase.touch(sessionId, messagePersistenceUseCase.nextTimestamp())

            val sessionEntity = sessionUseCase.getSessionById(sessionId)
            val sessionDomain = sessionEntity?.toDomain()
            // 语义轴（权限门禁、PLAN 拦截、子代理继承）由引擎原生档位派生：外部引擎下 mode 列
            // 可能落后于 engineMode，以原生档位为准；内置引擎两者同源。
            val mode = sessionDomain?.engineMode
                ?.let { EngineModeCatalog.semantic(sessionDomain.engine, it) }
                ?: sessionDomain?.mode
                ?: AgentMode.BUILD
            // 子会话的 subagentType 存的是自定义 agent 名；能查到定义时提示词与工具集都按它组装。
            // 定义来自目录扫描（远程模式经 SFTP），故切到 IO，避免阻塞主线程。
            val agentDefinition = withContext(Dispatchers.IO) {
                sessionEntity?.takeIf { it.parentId != null }
                    ?.subagentType
                    ?.let { agentDefinitionRepository.findIncludingDisabled(it) }
            }

            val agentContext = AgentContext(
                currentFile = currentFile,
                selectedCode = selectedCode,
                projectRoot = projectRoot,
                language = currentFile?.let { detectLanguage(it) },
                history = history,
                inputImages = inputImages,
                sessionId = sessionId,
                inputMessageId = userMsgId,
                lastInputTokens = sessionEntity?.lastInputTokens ?: 0,
                teamName = sessionEntity?.teamName,
                mode = mode,
                modeBeforePlan = sessionDomain?.modeBeforePlan,
                goal = sessionDomain?.goal,
                goalStatus = sessionDomain?.goalStatus,
                reasoningEffort = sessionDomain?.reasoningEffort?.apiValue,
                agentDefinition = agentDefinition,
                currentUserRequest = request
            )

            val allTools = toolRegistry.getAvailableTools().let { list ->
                // 自定义子代理的允许工具清单是显式声明的，如实放行，不做 MCP 准入门。
                if (agentDefinition != null) return@let list
                // MCP 按需准入（用户反馈：MCP schema 是每轮 token 大户）：只带「本会话历史里用过」
                // 或「本轮请求点名（服务器名或工具名）」的服务器的全量工具进轮，其余服务器本轮不注入。
                // 粘性激活：历史里出现过该服务器的调用即持续放行，保证「继续」类跟进轮不丢工具。
                val serverNames = mcpManager.statuses.value.map { it.name }
                if (serverNames.isEmpty()) {
                    list
                } else {
                    val requestText = (request + "\n" + modelRequest).lowercase()
                    val historyText = history.joinToString("\n") { msg ->
                        // 拼入工具调用/工具结果名：MCP 粘性准入（历史出现过调用即持续放行）依赖它
                        when (msg) {
                            is AgentMessage.UserMessage -> msg.content
                            is AgentMessage.AssistantMessage ->
                                msg.content + "\n" + msg.toolCalls.joinToString("\n") { it.name }
                            is AgentMessage.ToolResultMessage -> "${msg.toolName}\n${msg.result}"
                            else -> ""
                        }
                    }
                    val toolsByServer = list.filter { it.name.startsWith("mcp__") }.groupBy { tool ->
                        serverNames.firstOrNull { tool.name.startsWith("mcp__${it}__") }
                    }
                    val active = serverNames.filterTo(mutableSetOf()) { server ->
                        val mentioned = requestText.contains(server.lowercase()) ||
                            toolsByServer[server].orEmpty().any { tool ->
                                val suffix = tool.name.removePrefix("mcp__${server}__")
                                suffix.isNotBlank() && requestText.contains(suffix.lowercase())
                            }
                        mentioned || historyText.contains("mcp__${server}__")
                    }
                    if (active.size == serverNames.size) list
                    else list.filterNot { tool ->
                        val server = serverNames.firstOrNull { tool.name.startsWith("mcp__${it}__") }
                        server != null && server !in active
                    }
                }
            }
            val isSub = sessionEntity?.parentId != null
            val goalActive = sessionDomain?.goalStatus == GoalStatus.ACTIVE
            goalActiveAtTurn = goalActive
            val tools = when {
                agentDefinition != null -> {
                    val allowed = agentDefinition.filterToolNames(allTools.map { it.name }).toSet()
                    allTools.filter { it.name in allowed }
                }
                isSub -> allTools.filterNot { it.name == AgentDefinition.NESTED_TOOL || it.name == "summon_team" }
                else -> allTools.filterNot { it.name == AgentDefinition.PARENT_MESSAGE_TOOL }
            }.let { list ->
                // goal 自主循环期间禁用 PLAN（其退出门禁需人工审查）；非 goal 期间不暴露 goalStatus 工具。
                if (goalActive) list.filterNot { it.name == "planMode" }
                else list.filterNot { it.name == "goalStatus" }
            }.let { list ->
                // 任务期工具准入（step-owned）：task(tools=[...]) 声明的限制只收窄不放开，
                // 支持 `mcp__server__*` 通配；未声明限制时原样返回。
                val limit = if (isSub) subAgentEventBus.stepToolLimit(sessionId) else null
                if (limit.isNullOrEmpty()) list
                else list.filter { tool -> limit.any { it == tool.name || (it.endsWith("*") && tool.name.startsWith(it.dropLast(1), ignoreCase = true)) } }
            }

            var currentReasoningStart: Long? = null
            var currentReasoningEnd: Long? = null
            fun finishReasoning() {
                val start = currentReasoningStart ?: return
                if (currentReasoningEnd == null) {
                    val end = System.currentTimeMillis()
                    currentReasoningEnd = end
                    _reasoningTimings.value = _reasoningTimings.value + (sessionId to (start to end))
                }
            }
            // 「继续」不是新任务：给引擎的请求追加断点续跑指令（落库的用户消息仍是原文）。
            val effectiveRequest = com.aicode.feature.agent.domain.workflow.ContinuationDirective
                .applyIfNeeded(modelRequest)
            // 引擎分流：CLI 桥接会话把各自 CLI 的 JSON 输出翻译成 AgentEvent，
            // 下游落库/UI/停止/队列全部复用本体链路。
            val eventFlow: Flow<AgentEvent> = engineTurnRouter.buildEventFlow(
                engine = currentSession?.engine,
                sessionId = sessionId,
                userRequest = effectiveRequest,
                projectPath = agentContext.projectRoot.takeIf { it.isNotBlank() },
                model = currentSession?.model,
                providerId = currentSession?.providerId,
                engineMode = currentSession?.engineMode,
                images = agentContext.inputImages,
                attachments = inputAttachments,
                // 首回合没有 App 侧历史 → CLI 侧也必然没有，直接 --session-id；
                // 否则会先起一个 --resume 进程、失败后再起第二个，造成固定双起。
                resume = history.isNotEmpty(),
                nativeFlow = {
                    agentWorkflow.executeEvents(
                        userRequest = effectiveRequest,
                        context = agentContext,
                        tools = tools
                    )
                }
            )

            eventFlow.collect { event ->
                when (event) {
                    is AgentEvent.AssistantDelta -> {
                        if (event.accumulated.hasVisibleContent()) {
                            finishReasoning()
                            turnHadActivity = true
                        }
                        setRetryState(sessionId, null)
                        setKeySwitchState(sessionId, null)
                        setStreamingText(sessionId, event.accumulated)
                    }
                    is AgentEvent.ReasoningDelta -> {
                        setRetryState(sessionId, null)
                        setKeySwitchState(sessionId, null)
                        if (currentReasoningStart == null) {
                            currentReasoningStart = System.currentTimeMillis()
                            currentReasoningEnd = null
                        }
                        _reasoningTimings.value = _reasoningTimings.value +
                            (sessionId to (currentReasoningStart!! to currentReasoningEnd))
                        setStreamingReasoning(sessionId, event.accumulated)
                    }
                    is AgentEvent.ToolCallPreparing -> {
                        finishReasoning()
                        // 工具名先于参数到达：让 UI 把「正在思考」换成具体场景（「正在编辑文件」）。
                        // 参数流完、工具真正开始执行后由 ToolCallStarted 清掉，改由工具行表达。
                        setPreparingTool(sessionId, event.toolName)
                    }
                    is AgentEvent.Retrying -> {
                        currentReasoningStart = null
                        currentReasoningEnd = null
                        setRetryState(sessionId, RetryState(event.attempt, event.maxRetries, event.error))
                        // 重试会从头重新流式输出：清掉已展示的正文/思维链气泡，
                        // 否则重连后思维链重新生成而旧正文残留（workflow 已同步清空累积器）。
                        setStreamingText(sessionId, null)
                        setStreamingReasoning(sessionId, null)
                        setKeySwitchState(sessionId, null)
                    }
                    is AgentEvent.KeySwitched -> {
                        currentReasoningStart = null
                        currentReasoningEnd = null
                        setKeySwitchState(sessionId, KeySwitchState(event.newIndex, event.total))
                        setStreamingText(sessionId, null)
                        setStreamingReasoning(sessionId, null)
                    }
                    is AgentEvent.RequestQueued,
                    AgentEvent.RequestStarted -> Unit
                    is AgentEvent.CompactionStarted -> {
                        currentReasoningStart = null
                        currentReasoningEnd = null
                        setRetryState(sessionId, null)
                        setKeySwitchState(sessionId, null)
                        setStreamingText(sessionId, null)
                        setStreamingReasoning(sessionId, null)
                        setCompacting(sessionId, true)
                        _compactionFailedSessions.value = _compactionFailedSessions.value - sessionId
                    }
                    AgentEvent.CompactionFinished -> {
                        setCompacting(sessionId, false)
                        // CompactionFinished 在 finally 里无条件发出（失败也会发），
                        // 只有真正成功才清掉估算事件：压缩成功后历史已替换，旧估算继续挂着会让外圈高估；
                        // 失败时保留估算，避免 lastInputTokens 为 0 的会话外圈直接熄掉、误报「已腾出」。
                        val failed = sessionId in _compactionFailedSessions.value
                        if (!failed) _contextUsages.value = _contextUsages.value - sessionId
                        _compactionFailedSessions.value = _compactionFailedSessions.value - sessionId
                    }
                    is AgentEvent.ContextUsage -> {
                        _contextUsages.value = _contextUsages.value + (sessionId to event)
                    }
                    is AgentEvent.CompactionFailed -> {
                        setCompacting(sessionId, false)
                        _compactionFailedSessions.value = _compactionFailedSessions.value + sessionId
                        // 落库为无配对的 TOOL 消息：UI 渲染失败卡片，buildHistory 回放自动丢弃，不进模型上下文。
                        messagePersistenceUseCase.persist(
                            sessionId,
                            MessageRole.TOOL,
                            event.reason,
                            toolName = COMPACTION_FAILURE_TOOL_NAME,
                            isError = true
                        )
                    }
                    is AgentEvent.VerificationReport -> {
                        // 独立验收结论：落库为无配对的 TOOL 消息（专用卡片渲染，buildHistory 回放自动丢弃）。
                        messagePersistenceUseCase.persist(
                            sessionId,
                            MessageRole.TOOL,
                            event.content,
                            toolName = VERIFICATION_REPORT_TOOL_NAME,
                            isError = false
                        )
                    }
                    is AgentEvent.BudgetStopped -> {
                        // 用户因预算用尽选择停止：落一条说明，让对话流对「为何停下」有迹可循。
                        messagePersistenceUseCase.persist(
                            sessionId,
                            MessageRole.ASSISTANT,
                            context.getString(R.string.agent_budget_stopped, event.usedTokens, event.budgetTokens)
                        )
                    }
                    is AgentEvent.SubagentSpawned -> {
                        pendingEngineSubagents += event.subSessionId
                        spawnedEngineSubagents += event.subSessionId
                        _runningEngineSubagents.update { it + event.subSessionId }
                        createEngineSubagentSession(sessionId, event)
                    }
                    is AgentEvent.SubagentFinished -> {
                        pendingEngineSubagents -= event.subSessionId
                        _runningEngineSubagents.update { it - event.subSessionId }
                        if (closedEngineSubagents.add(event.subSessionId)) {
                            finishEngineSubagentSession(sessionId, event)
                        }
                    }
                    is AgentEvent.AssistantText -> {
                        finishReasoning()
                        val reasoningDuration = currentReasoningStart?.let { start ->
                            currentReasoningEnd?.minus(start)
                        }
                        currentReasoningStart = null
                        currentReasoningEnd = null

                        // 流式收尾：在落库并触发 UI messages 更新之前，先同步清空流式状态，
                        // 避免落库消息先行发射导致 UI 出现「落库消息与流式气泡同屏并存」的时差。
                        setStreamingReasoning(sessionId, null)
                        setStreamingText(sessionId, null)
                        if (event.toolCalls.isEmpty()) {
                            setPreparingTool(sessionId, null)
                        }

                        val normalized = if (event.content.hasVisibleContent()) event.content else ""
                        val reasoning = event.reasoning.takeIf { it.hasVisibleContent() }
                        val msgId = event.messageId
                        if (reasoningDuration != null && reasoningDuration > 0) {
                            reasoningDurations[msgId] = reasoningDuration
                            reasoningDurationSessions[msgId] = sessionId
                        }
                        messagePersistenceUseCase.persist(
                            sessionId,
                            MessageRole.ASSISTANT,
                            normalized,
                            id = msgId,
                            toolCalls = event.toolCalls,
                            reasoning = reasoning,
                            signature = event.signature.ifEmpty { null },
                            thinkingBlocksJson = event.thinkingBlocksJson.ifEmpty { null },
                            attachments = event.attachments,
                            inputTokens = event.inputTokens,
                            outputTokens = event.outputTokens,
                            cachedInputTokens = event.cachedInputTokens,
                            ttfbMillis = event.ttfbMillis,
                            generationWindowMillis = event.generationWindowMillis
                        )
                        if (event.inputTokens > 0 || event.outputTokens > 0) {
                            _llmCallEvents.tryEmit(LlmCallEvent(sessionId, event.inputTokens, event.outputTokens, event.cachedInputTokens))
                            // 同步写库：工具循环下一轮 CallLlm 前会重读 lastInputTokens 判断压缩，
                            // 异步写库可能读到压缩前的旧大值导致重复触发压缩。
                            runCatching {
                                chatSessionDao.addTokenUsage(
                                    sessionId,
                                    event.inputTokens.toLong(),
                                    event.outputTokens.toLong(),
                                    event.cachedInputTokens.toLong(),
                                    event.cacheCreationTokens.toLong()
                                )
                                if (event.inputTokens > 0) {
                                    chatSessionDao.updateLastInputTokens(sessionId, event.inputTokens)
                                }
                            }
                        } else {
                            // 上游没给 token 时也透出一次 0 事件，驱动面板用兜底路径刷新，
                            // 否则最近 input/output 一直停在上一轮真实值，上游切换无感。
                            _llmCallEvents.tryEmit(LlmCallEvent(sessionId, 0, 0, 0))
                        }
                        event.persisted?.complete(Unit)
                    }
                    is AgentEvent.ToolCallStarted -> {
                        turnHadActivity = true
                        val msgId = "tool_${event.id}"
                        setStreamingText(sessionId, null)
                        setPreparingTool(sessionId, null)
                        toolArgsByMsgId[msgId] = event.argsPreview
                        messagePersistenceUseCase.persist(
                            sessionId,
                            MessageRole.TOOL,
                            "${SessionUseCase.PENDING_TOOL_MARKER} ${context.getString(R.string.agent_tool_executing, event.toolName)}",
                            id = msgId,
                            toolCallId = event.id,
                            toolName = event.toolName,
                            toolArgs = event.argsPreview,
                            isError = false
                        )
                        setRunningTool(sessionId, msgId, RunningToolOutput(msgId, "", event.toolName, event.argsPreview))
                    }
                    is AgentEvent.ToolCallProgress -> {
                        val msgId = "tool_${event.id}"
                        setRunningTool(sessionId, msgId, RunningToolOutput(
                            msgId,
                            event.accumulated,
                            event.toolName,
                            toolArgsByMsgId[msgId] ?: ""
                        ))
                    }
                    is AgentEvent.ToolCallFinished -> {
                        val msgId = "tool_${event.id}"
                        // 失败埋点：工具报错即一次任务失败信号（按工具名聚合，看哪个工具最常出错）；
                        // 命令类失败再按命令特征细分出「编译失败」，与普通任务失败分开统计。
                        if (event.isError) {
                            val isBuild = event.toolName == "execute_command" && BUILD_COMMAND_HINTS.any {
                                (event.argsPreview ?: "").contains(it, ignoreCase = true)
                            }
                            failureEventRecorder.record(
                                kind = if (isBuild) FailureEventKind.BUILD_FAILURE else FailureEventKind.TASK_FAILURE,
                                sessionId = sessionId,
                                source = event.toolName,
                                detail = event.result
                            )
                        }
                        messagePersistenceUseCase.persist(
                            sessionId,
                            MessageRole.TOOL,
                            event.result,
                            id = msgId,
                            toolCallId = event.id,
                            toolName = event.toolName,
                            toolArgs = event.argsPreview ?: toolArgsByMsgId[msgId],
                            isError = event.isError,
                            attachments = event.attachments
                        )
                        // 客观记录本轮被写过的文件（成功写入才算），供回合结束自动补账本
                        if (!event.isError) {
                            if (event.toolName == "changelog") turnLedgerRecorded = true
                            ChangedFileCollector.extractPath(event.toolName, event.argsPreview ?: toolArgsByMsgId[msgId])
                                ?.let { turnChangedFiles += it }
                        }
                        toolArgsByMsgId.remove(msgId)
                        removeRunningTool(sessionId, msgId)
                        event.persisted?.complete(Unit)
                    }
                    is AgentEvent.Failed -> {
                        failed = true
                        setCompacting(sessionId, false)
                        setAgentState(sessionId, AgentUIState.Error(describeFailure(event)))
                        // 子代理会话失败时通知父会话
                        if (isSub) {
                            archiveSubAgentReport(sessionId, outcome = "failed")
                            sessionUseCase.getSessionById(sessionId)?.parentId?.let { parentId ->
                                subAgentEventBus.emit(
                                    SubAgentEvent(
                                        subSessionId = sessionId,
                                        parentSessionId = parentId,
                                        type = SubAgentEventType.FAILED,
                                        detail = event.error
                                    )
                                )
                            }
                        }
                        // 外部引擎异常退出：本轮已派发但没等到结果的子代理一并收尾，子会话与父会话回执都不留半截
                        if (pendingEngineSubagents.isNotEmpty()) {
                            val reason = event.error.take(500)
                            // 每个 id 收尾前先从 pending 摘除：中途被取消时它已进 closed 不会二次收尾，
                            // 尚未处理的仍留在 pending 由 catch 分支统一 abandon（不漏收尾也不重复）。
                            pendingEngineSubagents.toList().forEach { id ->
                                pendingEngineSubagents.remove(id)
                                if (closedEngineSubagents.add(id)) {
                                    finishEngineSubagentSession(
                                        sessionId,
                                        AgentEvent.SubagentFinished(subSessionId = id, result = reason, isError = true)
                                    )
                                }
                            }
                        }
                    }
                    AgentEvent.Completed -> {
                        setRetryState(sessionId, null)
                        setKeySwitchState(sessionId, null)
                        setCompacting(sessionId, false)
                        // 子代理会话完成时通知父会话（异步回调）。
                        // 本轮已失败时不再发 COMPLETED：failed 归档会被 completed 覆盖，父代理会误以为子任务成功。
                        if (isSub && !failed) {
                            archiveSubAgentReport(sessionId, outcome = "completed")
                            sessionUseCase.getSessionById(sessionId)?.parentId?.let { parentId ->
                                subAgentEventBus.emit(
                                    SubAgentEvent(
                                        subSessionId = sessionId,
                                        parentSessionId = parentId,
                                        type = SubAgentEventType.COMPLETED
                                    )
                                )
                            }
                        }
                        // 外部引擎本轮正常结束但仍有子代理没回报：如实收尾（引擎异步子代理可能仍在跑）
                        if (pendingEngineSubagents.isNotEmpty()) {
                            val note = context.getString(R.string.subagent_engine_turn_ended)
                            pendingEngineSubagents.toList().forEach { id ->
                                pendingEngineSubagents.remove(id)
                                if (closedEngineSubagents.add(id)) {
                                    finishEngineSubagentSession(
                                        sessionId,
                                        AgentEvent.SubagentFinished(subSessionId = id, result = note, isError = false)
                                    )
                                }
                            }
                        }
                        // 外部引擎会话：App 从不压缩它的上下文，结论抽取改在回合结束按节奏补一次，
                        // 否则「结论」页对全程用 CLI 引擎的项目永远为空。
                        if (currentSession?.engine?.let { it in AgentEngines.ALL } == true) {
                            maybeExtractRecentConclusions(sessionId)
                        }
                        // 回合结束自动补账本：本轮确实改过文件、且模型没自己调 changelog，就补一条。
                        // 这是「账本页长期空白」的结构性修复——不再依赖模型记得记账。
                        maybeAutoRecordChange(sessionId, request, modelRequest)
                        // 仅当 App 不在前台时发 agent 完成通知（避免打扰正在看对话的用户）。
                        // 定时任务离屏实例由任务完成通知统一告知，不在此重复。
                        val inForeground = ProcessLifecycleOwner.get().lifecycle.currentState
                            .isAtLeast(Lifecycle.State.STARTED)
                        if (!suppressAgentCompletionNotification && !inForeground && agentSoundSettings.isEnabled()) {
                            showAgentCompletedNotification(modelRequest)
                        }
                    }
                    is AgentEvent.ModeChanged -> {
                        // 模式切换事件：PlanApprovalManager 已在 workflow 层面挂起等待用户批准
                        // 这里只更新 streamingText 显示
                    }
                }
            }
            turnSucceeded = true

            sessionUseCase.touch(sessionId, messagePersistenceUseCase.nextTimestamp())
            // 仅当本 job 仍持有忙状态时才置完成态：并发场景下队列/通知可能已启动新的 job
            // 并把状态改为 Streaming，不能被先结束的 job 误覆盖成 Result（按钮会提前变回发送）。
            val finishedState = _agentStates.value[sessionId]
            if (!failed && (finishedState is AgentUIState.Loading || finishedState is AgentUIState.Streaming)) {
                setAgentState(sessionId, AgentUIState.Result(WorkflowStatus.SUCCESS))
                _completedSessions.value = _completedSessions.value + sessionId
            }
            setStreamingText(sessionId, null)

        } catch (e: CancellationException) {
            val cancelledState = _agentStates.value[sessionId]
            val isOwnJob = SessionRunState.isOwnJob(sessionJobs[sessionId], coroutineContext[Job])
            FileLogger.d(TAG, "stream cancelled: sid=$sessionId isOwnJob=$isOwnJob state=$cancelledState")
            if (isOwnJob &&
                (cancelledState is AgentUIState.Loading || cancelledState is AgentUIState.Streaming)
            ) {
                setAgentState(sessionId, AgentUIState.Idle)
                _completedSessions.value = _completedSessions.value - sessionId
            }
            // goal 自主循环期间用户打断：暂停目标，避免下条消息后自动续跑（对齐 Codex「打断即暂停」）。
            if (goalActiveAtTurn) {
                viewModelScope.launch {
                    runCatching { sessionUseCase.updateGoalStatus(sessionId, GoalStatus.PAUSED) }
                }
            }
            // 取消时引擎进程被直接杀掉，不会再有子代理结果：给子会话落一条「已随主会话停止」，
            // 不留半截子会话。用户主动停止，不给父会话发完成/失败回执（避免又拉起一轮）。
            if (pendingEngineSubagents.isNotEmpty()) {
                val reason = context.getString(R.string.subagent_engine_turn_cancelled)
                val ids = pendingEngineSubagents.filterNot { it in closedEngineSubagents }.toList()
                pendingEngineSubagents.clear()
                ids.forEach { closedEngineSubagents.add(it) }
                withContext(NonCancellable) {
                    abandonEngineSubagentSessions(ids, reason)
                }
            }
            throw e
        } catch (e: Exception) {
             FileLogger.e(TAG, "executeAgentRequestStream 失败: request=$request", e)
             // 异常逃出事件流（桥自身未兜住）：同样收尾未回报的子代理，原因用真实错误
             if (pendingEngineSubagents.isNotEmpty()) {
                 val ids = pendingEngineSubagents.filterNot { it in closedEngineSubagents }.toList()
                 pendingEngineSubagents.clear()
                 ids.forEach { closedEngineSubagents.add(it) }
                 abandonEngineSubagentSessions(ids, e.toUserMessage())
             }
             setAgentState(sessionId, AgentUIState.Error(e.toUserMessage()))
             _completedSessions.value = _completedSessions.value - sessionId
        } finally {
            val isOwnJob = SessionRunState.isOwnJob(sessionJobs[sessionId], coroutineContext[Job])
            FileLogger.d(TAG, "stream finally: sid=$sessionId isOwnJob=$isOwnJob state=${_agentStates.value[sessionId]}")
            val wasStopping = sessionId in stoppingSessions
            if (isOwnJob) sessionJobs.remove(sessionId)
            // 本轮产生的外部子代理全部收口：正常完成/失败/取消都不在侧栏留「运行中」。
            _runningEngineSubagents.update { it - spawnedEngineSubagents }
            _runningTools.value = _runningTools.value - sessionId
            setStreamingText(sessionId, null)
            setStreamingReasoning(sessionId, null)
            setPreparingTool(sessionId, null)
            setCompacting(sessionId, false)
            setRetryState(sessionId, null)
            setKeySwitchState(sessionId, null)
            // 取消/失败路径不会走到 AssistantDelta 的 finishReasoning：
            // 这里把未结束的计时封口，否则思考气泡上的「正在思考（耗时 N 秒）会一直走表。
            val timing = _reasoningTimings.value[sessionId]
            if (timing != null && timing.second == null) {
                _reasoningTimings.value = _reasoningTimings.value +
                    (sessionId to (timing.first to System.currentTimeMillis()))
            }

            // 本轮未能搭车送达的后台通知：本轮结束且 job 已移除后，合并成一条发送
            flushPendingNotifications(sessionId)

            // 交接提醒：仅在本轮成功结束、无排队继续时评估（纯提示，失败静默）
            if (isOwnJob &&
                _agentStates.value[sessionId] is AgentUIState.Result &&
                _queuedRequests.value[sessionId].isNullOrEmpty()
            ) {
                maybePromptHandoff(sessionId)
            }

            // 正常完成时先回到 Idle，再处理队列；队列若有下一轮会重新设 Streaming
            val currentState = _agentStates.value[sessionId]
            if (currentState !is AgentUIState.Error && currentState !is AgentUIState.Loading && currentState !is AgentUIState.Streaming) {
                setAgentState(sessionId, AgentUIState.Idle)
            }
            // 停止场景：闸门保持到旧进程退出窗口结束，期间 flush 的通知只会入队不会起新回合；
            // 窗口结束后再解闸并消费队列，避免 SIGTERM 尚未生效就拉起第二份 --resume。
            if (wasStopping) withContext(NonCancellable) { delay(STOP_SETTLE_MS) }
            if (isOwnJob) stoppingSessions.remove(sessionId)
            if (currentState !is AgentUIState.Loading && currentState !is AgentUIState.Streaming) {
                // goal 自主循环：本轮正常完成后，若目标仍激活且预算未耗尽，追加下一轮续跑。
                if (turnSucceeded) runCatching { maybeQueueGoalContinuation(sessionId, isGoalTurn, turnHadActivity) }
                processNextInQueue(sessionId)
            }
            // 放在队列处理之后：flushPendingNotifications / processNextInQueue 会同步注册接替的 job，
            // 此时 hasRunningSessions 才能反映真实状态，不会刚释放又立即重新获取。
            // 收尾后可能有会话因并发上限在等空位：补起一个（否则它会一直排着没人接）
            processQueuesAfterSlotFreed()
            // 排除本会话自身（它已进入收尾）：并发多会话时其它会话仍在跑就继续持锁。
            if (!hasRunningSessionsInCurrentWorkspace()) {
                releaseKeepalive(excludingSessionId = sessionId)
            }
            runCatching { sessionRunStateStore.markIdle(sessionId) }
        }
    }.also { job ->
        // 同步注册 job：launch 内的 sessionJobs 赋值是异步的，finally 中 flushPendingNotifications
        // 与 processNextInQueue 会在赋值前都看到 isActive=false 而双消费启动两个 job，
        // 先结束的 job 把状态置 Idle/Result 覆盖仍在跑的 job 的 Streaming。
        if (targetSessionId != null && slashCommandRegistry.resolve(request) == null) {
            sessionJobs[targetSessionId] = job
        }
    }

    /**
     * 交接提醒评估：只在回合成功结束时调用，任何一步失败都静默（纯提示，不影响主流程）。
     * - 硬阈值（默认 93%，兑底）：暂停当前会话并自动生成接手摘要、开新会话继续（可在设置关闭）；
     *   正常情况下 70% 的自动压缩先把占用拉回，几乎不会走到这里；
     * - 软阈值（默认 50%）：最多提醒两次，建议 /compress 压缩或交接。
     */
    private suspend fun maybePromptHandoff(sessionId: String) {
        runCatching {
            // 只对根会话生效：子代理会话的上下文由父会话统一管理，不单独提醒/暂停。
            val session = sessionUseCase.getSessionById(sessionId) ?: return
            if (session.parentId != null) return
            // 外部引擎的上下文在 CLI 里，App 历史交接对它无效：自动交接只会换掉会话
            // 却让 CLI 从零开始，用户感知就是「后台跑着跑着被中断」。外部引擎一律跳过自动交接，
            // 由 CLI 自己的上下文管理；用户仍可手动 /handoff。
            if (session.engine != null) return
            val usedTokens = session.lastInputTokens
            if (usedTokens <= 0) return
            val budget = agentWorkflow.handoffInputBudget(sessionId) ?: return
            val percent = (usedTokens * 100L / budget).toInt()
            val promptPercent = generalSettingsRepository.handoffPromptPercentFlow.first()
            val action = decideHandoffAction(
                percent = percent,
                promptPercent = promptPercent,
                reminderEnabled = generalSettingsRepository.handoffPromptEnabledFlow.first(),
                autoEnabled = generalSettingsRepository.handoffAutoEnabledFlow.first(),
                autoPercent = generalSettingsRepository.handoffAutoPercentFlow.first(),
                dismissedCount = dismissedHandoffCounts[sessionId] ?: 0,
                maxReminders = MAX_HANDOFF_REMINDERS
            )
            if (action == HandoffAction.NONE) return
            // 用户选过「继续」的会话：抑制自动交接，直到占用降回提醒阈值以下再恢复资格。
            // 移除评估必须在通用路径做：抑制分支只在自动阈值以上进入，占用回落后不会再触发，
            // 若把移除条件放在抑制分支内则永不可达（qa 发现的死码）。
            if (sessionId in handoffContinuedSessions) {
                if (percent < promptPercent) {
                    handoffContinuedSessions.remove(sessionId)
                    persistHandoffState()
                } else if (action == HandoffAction.AUTO_HANDOFF) {
                    return
                }
            }
            // 挂起读取设置后复查运行状态：flush 通知可能已拉起新一轮，不能按「本轮已结束」处理。
            if (sessionJobs[sessionId]?.isActive == true) return
            if (_agentStates.value[sessionId] is AgentUIState.Streaming) return
            if (!_queuedRequests.value[sessionId].isNullOrEmpty()) return
            when (action) {
                HandoffAction.AUTO_HANDOFF -> {
                    if (sessionId in pausedHandoffSessions) return
                    pausedHandoffSessions[sessionId] = percent
                    persistHandoffState()
                    _handoffPrompt.value = HandoffPrompt(sessionId, percent, paused = true, generating = true)
                    if (!handoffToNewSession(sessionId, closePromptOnSuccess = true)) {
                        _handoffPrompt.value = HandoffPrompt(sessionId, percent, paused = true)
                    }
                }
                HandoffAction.PROMPT -> _handoffPrompt.value = HandoffPrompt(sessionId, percent)
                HandoffAction.NONE -> Unit
            }
        }.onFailure { FileLogger.w(TAG, "交接提醒评估失败", it) }
    }

    /**
     * 把交接相关会话状态落盘（异步、失败只记日志）：暂停态/抑制集合/暂不计数/空回合计数
     * 丢失会让硬阀值拦截失效或重复打扰，但都是可恢复的提示性状态，不值得阻塞主流程。
     */
    private fun persistHandoffState() {
        val snapshot = com.aicode.feature.agent.data.repository.HandoffStateRepository.State(
            paused = pausedHandoffSessions.toMap(),
            continued = handoffContinuedSessions.toList(),
            dismissedCounts = dismissedHandoffCounts.toMap(),
            goalEmptyTurns = goalEmptyTurnCounts.toMap()
        )
        viewModelScope.launch { handoffStateRepository.save(snapshot) }
    }

    /**
     * 生成接手摘要并新建「（接手）旧标题」会话继续；成功后切到新会话。
     * 失败返回 false（调用方决定面板如何恢复）。
     */
    private suspend fun handoffToNewSession(oldSessionId: String, closePromptOnSuccess: Boolean): Boolean = runCatching {
        // 快照优先：零模型调用、毫秒级；拼不出来（历史为空等）才退回全量压缩链兕底。
        val summary = runCatching { agentWorkflow.buildInstantHandoffDoc(oldSessionId) }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: agentWorkflow.buildHandoffSummary(oldSessionId)
        check(!summary.isNullOrBlank()) { "接手摘要生成失败" }
        val old = sessionUseCase.getSessionById(oldSessionId)
        checkNotNull(old) { "原会话不存在" }
        val newEntity = sessionUseCase.newSessionEntity(
            workspacePath = old.workspacePath,
            providerId = old.providerId,
            model = old.model,
            reasoningEffort = old.reasoningEffort,
            engine = old.engine
        ).copy(
            title = handoffTitle(old.title),
            // 交接不丢现场：目标、模式、专家团一并带到新会话（goal 自主循环/专家团协作不因交接中断）。
            mode = old.mode,
            goal = old.goal,
            goalStatus = old.goalStatus,
            goalTurnCount = old.goalTurnCount,
            teamName = old.teamName
        )
        sessionUseCase.upsertSession(newEntity)
        messagePersistenceUseCase.persist(newEntity.id, MessageRole.USER, CONTEXT_COMPACTION_MARKER, isCompactionMarker = true)
        messagePersistenceUseCase.persist(newEntity.id, MessageRole.ASSISTANT, summary, isContextSummary = true)
        messagePersistenceUseCase.invalidateHistory(newEntity.id)
        sessionUseCase.touch(newEntity.id, messagePersistenceUseCase.nextTimestamp())
        dismissedHandoffCounts.remove(oldSessionId)
        persistHandoffState()
        // 只清理属于旧会话的提示，避免误清期间新产生的其它会话提醒。
        if (closePromptOnSuccess && _handoffPrompt.value?.sessionId == oldSessionId) {
            _handoffPrompt.value = null
        }
        selectSession(newEntity.id)
        true
    }.getOrElse {
        FileLogger.w(TAG, "交接开新会话失败", it)
        false
    }

    /** 接手会话标题：本地化前缀，避免重复交接叠加前缀。 */
    private fun handoffTitle(original: String): String {
        val prefix = context.getString(R.string.session_handoff_title_prefix)
        return if (original.startsWith(prefix)) original else prefix + original
    }

    /** 确认交接：生成接手摘要并新建「（接手）旧标题」会话继续；失败时恢复提示卡。 */
    fun confirmHandoff() {
        val prompt = _handoffPrompt.value ?: return
        if (prompt.generating || prompt.preparingCopy) return
        _handoffPrompt.value = prompt.copy(generating = true)
        viewModelScope.launch {
            val ok = handoffToNewSession(prompt.sessionId, closePromptOnSuccess = true)
            if (!ok) {
                val current = _handoffPrompt.value
                if (current?.sessionId == prompt.sessionId) {
                    _handoffPrompt.value = current.copy(generating = false)
                }
            }
        }
    }

    /** 暂停态：把接手摘要复制到剪贴板，作为「一键可复制」的交接内容。快照优先，秒出；无快照才走压缩链。 */
    fun copyHandoffContent() {
        val prompt = _handoffPrompt.value ?: return
        if (prompt.generating || prompt.preparingCopy) return
        _handoffPrompt.value = prompt.copy(preparingCopy = true)
        viewModelScope.launch {
            val summary = runCatching { agentWorkflow.buildInstantHandoffDoc(prompt.sessionId) }.getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: runCatching { agentWorkflow.buildHandoffSummary(prompt.sessionId) }.getOrNull()
            val current = _handoffPrompt.value
            if (current?.sessionId == prompt.sessionId) {
                _handoffPrompt.value = current.copy(preparingCopy = false)
            }
            if (summary.isNullOrBlank()) {
                android.widget.Toast.makeText(
                    context, context.getString(R.string.handoff_copy_failed), android.widget.Toast.LENGTH_SHORT
                ).show()
                return@launch
            }
            val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("AiCode handoff", summary))
            android.widget.Toast.makeText(
                context, context.getString(R.string.handoff_copy_done), android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    }

    /** 暂不交接：软提醒每个会话最多两次，两次后不再打扰；硬阈值暂停态或生成中不可暂不。 */
    fun dismissHandoff() {
        val prompt = _handoffPrompt.value ?: return
        if (prompt.paused || prompt.generating || prompt.preparingCopy) return
        dismissedHandoffCounts[prompt.sessionId] = (dismissedHandoffCounts[prompt.sessionId] ?: 0) + 1
        persistHandoffState()
        _handoffPrompt.value = null
    }

    /** 用户明确选择在已暂停的会话里继续（自行承担上下文超限风险）。 */
    fun continueAfterPause() {
        val prompt = _handoffPrompt.value ?: return
        if (!prompt.paused || prompt.generating || prompt.preparingCopy) return
        pausedHandoffSessions.remove(prompt.sessionId)
        // 抑制再次自动交接：继续后占用通常仍在阈值上方，若不抑制下一轮结束又会立即暂停。
        handoffContinuedSessions.add(prompt.sessionId)
        persistHandoffState()
        _handoffPrompt.value = null
    }

    private val _teamName = MutableStateFlow<String?>(null)

    /** 当前会话召唤的专家团名；null 表示未使用专家团。 */
    val teamName: StateFlow<String?> = _teamName.asStateFlow()

    /**
     * 当前专家团的展示快照（团名 + 成员显示名），供输入栏横幅渲染；未召唤或无定义时为 null。
     *
     * 由 [teamName] 派生：团名变化才重新解析定义与译文，避免每帧读盘。
     */
    val activeTeam: StateFlow<TeamBannerUi?> = _teamName
        .map { name ->
            if (name.isNullOrBlank()) {
                _teamMemberNames.value = emptyMap()
                return@map null
            }
            val definition = teamRepository.resolve(name)
            if (definition == null) {
                _teamMemberNames.value = emptyMap()
                return@map null
            }
            buildTeamBanner(definition)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * 专家团横幅的**实时运转状态**：把当前团的成员与他们的子代理会话（运行中/已完成/待派）
     * 对上号，产出「谁在干什么、干到哪一步」的人员状态表。
     *
     * 之所以单独一条流：横幅要回答的是「团队此刻的运转」，与会话里的消息流水正交——
     * 会话按时间排列过程，横幅按成员聚合状态，二者不重复（用户明确要求内容别一样）。
     * 由 `activeTeam`（定义+成员名）× `subSessionsByParent`（子代理会话）× `agentStates`
     * （运行状态）三个流组合而成，任一变化即实时刷新。
     */
    val activeTeamRuntime: StateFlow<TeamRuntimeUi?> = kotlinx.coroutines.flow.combine(
        activeTeam,
        subSessionsByParent,
        agentStates,
        _currentSessionId
    ) { team, subsByParent, states, currentSessionId ->
        if (team == null) return@combine null
        // 本会话的子代理：这是「这个团」的活儿；没有子代理 = 全员待派。
        // 按成员定义名对齐（团队定义按文件名引用成员，而落库的 subagentType 是定义名，
        // 如 product-manager ↔ PM），映射在构造横幅时已算好，此处零 IO。
        val memberSessions = subsByParent[currentSessionId].orEmpty()
        TeamRuntimeUi(
            team = team,
            members = team.memberIds.mapIndexed { index, memberId ->
                val displayName = team.memberNames.getOrElse(index) { memberId }
                val defName = team.memberDefNames[memberId]
                // 一个成员可能被派多轮：取最近一条（subSessionsByParent 已按 updatedAt DESC）。
                val session = memberSessions.firstOrNull { s ->
                    defName != null && s.subagentType.equals(defName, ignoreCase = true)
                }
                val state = session?.let { states[it.id] }
                TeamMemberRuntimeUi(
                    name = displayName,
                    status = when {
                        state is AgentUIState.Loading || state is AgentUIState.Streaming -> TeamMemberStatus.WORKING
                        session != null -> TeamMemberStatus.DONE
                        else -> TeamMemberStatus.IDLE
                    },
                    activity = session?.title?.takeIf { it.isNotBlank() }
                )
            }
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val _teamMemberNames = MutableStateFlow<Map<String, String>>(emptyMap())

    /**
     * 当前专家团「成员标识 → 显示名」表，供侧栏子代理徽章等处查询。
     * 与 [activeTeam] 同一次解析产出，保证同一成员在各处显示同一个名字。
     */
    val teamMemberNames: StateFlow<Map<String, String>> = _teamMemberNames.asStateFlow()

    /** 组装专家团横幅数据：团名走商店译文，成员名走 [TeamMemberNaming] 统一命名。 */
    private suspend fun buildTeamBanner(definition: TeamDefinition): TeamBannerUi {
        val translations = runCatching { storeTranslationStore.all() }.getOrDefault(emptyMap())
        val translation = StoreTranslationStore.find(
            translations,
            "EXPERT:${definition.filePath?.substringAfterLast('/').orEmpty()}",
            definition.name,
            definition.description
        )
        val displayName = definition.displayName?.takeIf { it.containsCjk() }
            ?: translation?.nameZh?.takeIf { it.containsCjk() }
            ?: definition.name
        // 一次解析拿到「标识 → (定义, 显示名)」：显示名走统一命名链，定义名供实时状态与子代理会话对齐。
        val resolved = definition.members.map { memberId ->
            val def = runCatching { agentDefinitionRepository.find(memberId) }.getOrNull()
            memberId to (def to TeamMemberNaming.displayName(
                memberId = memberId,
                definition = def,
                translations = translations
            ))
        }
        val nameById = resolved.associate { (id, pair) -> id to pair.second }
        _teamMemberNames.value = nameById
        return TeamBannerUi(
            name = definition.name,
            displayName = displayName,
            // 用 map（非 mapNotNull）保持与 memberIds 一一对应，避免任一成员取不到名字时整体错位。
            memberNames = resolved.map { it.second.second },
            memberIds = resolved.map { it.first },
            memberDefNames = resolved.mapNotNull { (id, pair) -> pair.first?.name?.let { id to it } }.toMap()
        )
    }

    private val floatBallSendBridge: (String) -> Boolean = { text ->
        text.isNotBlank() && enqueueAgentRequest(text.trim())
    }

    private val floatBallOpenAppBridge: () -> Unit = {
        runCatching {
            val intent = android.content.Intent(context, com.aicode.MainActivity::class.java).apply {
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            context.startActivity(intent)
        }
    }

    /** 悬浮球「诊断」：打开 App 并直达设置 → 诊断与自测分区。 */
    private val floatBallOpenDiagnosticsBridge: () -> Unit = {
        runCatching {
            val intent = android.content.Intent(context, com.aicode.MainActivity::class.java).apply {
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(com.aicode.MainActivity.EXTRA_OPEN_DIAGNOSTICS, true)
            }
            context.startActivity(intent)
        }
    }

    /** 悬浮球「停止任务」：优先停当前会话，其次停任意运行中的 agent 回合或斜杠命令回合。返回是否真正执行。 */
    private val floatBallStopBridge: () -> Boolean = {
        val agentRunning = sessionJobs.filterValues { it.isActive }.keys
        val commandRunning = commandJobs.filterValues { it.isActive }.keys
        val target = _currentSessionId.value?.takeIf { it in agentRunning || it in commandRunning }
            ?: agentRunning.firstOrNull()
            ?: commandRunning.firstOrNull()
        if (target != null) {
            if (target in agentRunning) stopAgentSession(target) else commandJobs[target]?.cancel()
        }
        target != null
    }

    /** 悬浮球「允许/拒绝」：处理最早待决的工具授权（与通知直达同一路径，带审计）。 */
    private val floatBallApprovalBridge: (com.aicode.feature.agent.domain.permission.PermissionChoice) -> Boolean = { choice ->
        toolPermissionManager.resolveEarliest(choice, com.aicode.feature.agent.domain.permission.PermissionAuditSource.FLOAT_BALL)
    }

    init {
        // 恢复交接暂停态：「暂不」计数、已选继续的抑制集合、goal 空回合计数原本只在内存，
        // 进程被杀后原本因上下文超限而暂停的会话会恢复成可发送，拦截失效。
        viewModelScope.launch {
            val state = handoffStateRepository.load()
            if (state.paused.isNotEmpty()) pausedHandoffSessions.putAll(state.paused)
            if (state.continued.isNotEmpty()) handoffContinuedSessions.addAll(state.continued)
            if (state.dismissedCounts.isNotEmpty()) dismissedHandoffCounts.putAll(state.dismissedCounts)
            if (state.goalEmptyTurns.isNotEmpty()) goalEmptyTurnCounts.putAll(state.goalEmptyTurns)
        }
        // 跟随会话切换/冷启动/工具内绑定刷新当前专家团（单一同步点；summon_team 工具直接落库，经 DB 流反映到顶栏）
        viewModelScope.launch {
            currentSessionState.collect { session ->
                _teamName.value = session?.teamName
            }
        }
        // 悬浮球命令桥：面板「发送 / 回到 App」经此进入主会话流程（享受队列/暂停拦截等既有保护）。
        // 保留实例引用：onCleared 时仅在自己仍持有桥时才清空，避免误清新 ViewModel 的注册。
        FloatBallCommandCenter.send = floatBallSendBridge
        FloatBallCommandCenter.openApp = floatBallOpenAppBridge
        FloatBallCommandCenter.openDiagnostics = floatBallOpenDiagnosticsBridge
        FloatBallCommandCenter.stop = floatBallStopBridge
        FloatBallCommandCenter.resolveApproval = floatBallApprovalBridge
        FloatBallCommandCenter.setMode = { setSessionMode(it) }
        FloatBallCommandCenter.updateDraft = { updateInputDraft(it) }
        FloatBallCommandCenter.polishText = { polishTextExternal(it) }
        FloatBallCommandCenter.newSession = { newSession() }
        // 模型选择数据/选定由 AIChatPanel 注册（providers/modelMetadata 数据源在那里）

        // 悬浮球关键信息同步：各来源分别收集、更新快照后统一推送（避免多流 combine 的重载限制）。
        var fbTodos: List<TodoItem> = emptyList()
        var fbToolName: String? = null
        var fbPreview: String? = null
        var fbQueued = 0
        var fbSid: String? = null
        var fbPending: Pair<String?, String?>? = null
        fun pushFloatBallDetails() {
            val running = fbSid != null && SessionRunState.isRunning(
                hasActiveSessionJob = sessionJobs[fbSid]?.isActive == true,
                hasActiveCommandJob = commandJobs[fbSid]?.isActive == true,
                sessionInRunningCommands = fbSid in _runningCommandSessions.value
            )
            floatBallStateStore.syncDetails(
                activeToolName = fbToolName,
                replyPreview = fbPreview,
                todos = fbTodos,
                queuedCount = fbQueued,
                pendingKind = fbPending?.first,
                pendingTitle = fbPending?.second,
                canStop = running
            )
        }
        viewModelScope.launch {
            currentSessionTodoItems.collect { fbTodos = it; pushFloatBallDetails() }
        }
        viewModelScope.launch {
            currentSessionRunningToolName.collect { fbToolName = it; pushFloatBallDetails() }
        }
        viewModelScope.launch {
            currentSessionStreamingPreview.collect { fbPreview = it; pushFloatBallDetails() }
        }
        viewModelScope.launch {
            _currentSessionId.collect { fbSid = it; pushFloatBallDetails() }
        }
        viewModelScope.launch {
            queuedRequests.collect { queue -> fbQueued = queue.size; pushFloatBallDetails() }
        }
        viewModelScope.launch {
            combine(
                pendingToolPermission,
                pendingUserQuestion,
                pendingPlanApproval
            ) { permission, question, plan ->
                when {
                    permission != null -> "permission" to permission.toolName
                    plan != null -> "plan" to (plan.reason.ifBlank { "计划审批" })
                    question != null -> "question" to null
                    else -> null to null
                }
            }.collect { pair ->
                fbPending = pair
                pushFloatBallDetails()
            }
        }
    }

    override fun onCleared() {
        // VM 销毁（Activity 结束）时只杀本 VM 登记的会话进程：registry 是进程级单例，
        // 定时任务 worker 的 VM 也在用；无条件 killAll 会误杀用户正在跑的 CLI。
        runCatching {
            sessionJobs.keys.toList().forEach { engineProcessRegistry.kill(it) }
        }
        // 兑现未落盘的输入草稿（防抖窗口内退出时补写，最多丢 500ms 的最后几次键入）
        runCatching { flushDraftWrites() }
        // 挂起中的会话导入临时文件随 VM 销毁一并清理（viewModelScope 已不可靠，同步删）
        runCatching { pendingSessionImportFile?.delete() }
        pendingSessionImportFile = null
        pendingSessionImportTitle = null
        _sessionImportConflict.value = null
        // 投递追踪回调：按引用注销自己的处理器（qa FULL P1-3：多 VM 并存互不覆盖）
        deliveryTracker.removeExpiredHandler(deliveryExpiredHandler)
        // 退出 App 后悬浮球面板仍可能被点按：清掉指向本 VM 的桥，面板侧据此提示「请先打开 App」。
        if (FloatBallCommandCenter.send === floatBallSendBridge) FloatBallCommandCenter.send = null
        if (FloatBallCommandCenter.openApp === floatBallOpenAppBridge) FloatBallCommandCenter.openApp = null
        if (FloatBallCommandCenter.openDiagnostics === floatBallOpenDiagnosticsBridge) FloatBallCommandCenter.openDiagnostics = null
        if (FloatBallCommandCenter.stop === floatBallStopBridge) FloatBallCommandCenter.stop = null
        if (FloatBallCommandCenter.resolveApproval === floatBallApprovalBridge) FloatBallCommandCenter.resolveApproval = null
        if (FloatBallCommandCenter.setMode != null) FloatBallCommandCenter.setMode = null
        if (FloatBallCommandCenter.updateDraft != null) FloatBallCommandCenter.updateDraft = null
        if (FloatBallCommandCenter.polishText != null) FloatBallCommandCenter.polishText = null
        if (FloatBallCommandCenter.newSession != null) FloatBallCommandCenter.newSession = null
        if (FloatBallCommandCenter.modelData != null) FloatBallCommandCenter.modelData = null
        if (FloatBallCommandCenter.selectModel != null) FloatBallCommandCenter.selectModel = null
        super.onCleared()
    }

    /** 更新当前会话的专家团（null 清除）。 */
    fun setSessionTeam(name: String?) = viewModelScope.launch {
        val sid = _currentSessionId.value
        if (sid.isNullOrBlank()) return@launch
        sessionUseCase.updateTeamName(sid, name)
        _teamName.value = name
    }

    /** 专家团定义列表（供选择器展示；实时扫描，已禁用的团不出现在这里）。 */
    fun listTeams(): List<TeamDefinitionEntry> = teamRepository.listAll()

    /** 商店条目译文（专家团选择器按名称显示中文名与描述）。 */
    suspend fun teamTranslations(): Map<String, StoreTranslation> = storeTranslationStore.all()

    /**
     * 成员标识 → 显示名（供选择面板/侧栏等处复用，保证与横幅同一套命名）。
     * 见 [TeamMemberNaming]：商店译文 → 定义描述首段 → 英文标识兜底。
     */
    fun memberDisplayName(memberId: String, translations: Map<String, StoreTranslation>): String =
        TeamMemberNaming.displayName(
            memberId = memberId,
            definition = runCatching { agentDefinitionRepository.find(memberId) }.getOrNull(),
            translations = translations
        )

    fun resolveToolPermission(id: String, choice: PermissionChoice) {
        toolPermissionManager.resolve(id, choice)
    }

    fun resolveUserQuestion(id: String, answer: UserQuestionAnswer) {
        askUserQuestionManager.resolve(id, answer)
    }

    /** 停止当前工作区所有正在运行的 AI 会话并关闭所有终端标签（切换工作区前调用）。 */
    fun stopAllAndCloseTerminal() {
        stopAllAgents()
        terminalSessionManager.tabs.value.map { it.id }.forEach { terminalSessionManager.closeTab(it) }
    }

    /** 停止当前工作区所有正在运行的 AI 会话（切换工作区前调用）。 */
    fun stopAllAgents() {
        // 取消前先抓快照：cancel 后内存态即被清空，未完成工具/流式文本需落库收尾
        // （与 stopAgentSession 同语义），否则同进程内切回该会话仍显示「执行中」。
        val activeIds = sessionJobs.filterValues { it.isActive }.keys.toList()
        val stoppedStates = activeIds.mapNotNull { snapshotStoppedState(it) }
        // 停止全部：先置闸门并定向杀本 VM 的进程，避免 cancel 后旧 CLI 仍活着、
        // 下一次发送又起一份；不要 killAll（会误杀定时任务/其它 VM 的会话）。
        stoppingSessions.addAll(activeIds)
        activeIds.forEach { engineProcessRegistry.kill(it) }
        // 子代理并发槽位兜底回收：取消路径不会发完成事件，不回收会让槽位虚高（task 误报已达上限）。
        activeIds.forEach { subAgentEventBus.release(it) }
        // cancel 在 Main.immediate 上可能同步跑完旧 job 的 finally 并经 flush/队列路径注册接替 job；
        // 迭代两轮把它们一并取消，避免 clear 后出现无人持引用的游离任务。
        repeat(2) { sessionJobs.values.toList().forEach { it.cancel() } }
        sessionJobs.clear()
        // 停止全部后队列已清空；给旧进程一个退出窗口，再解除闸门，避免残留标记把后续发送永远卡在队列
        viewModelScope.launch {
            delay(STOP_SETTLE_MS)
            stoppingSessions.removeAll(activeIds.toSet())
            // 窗口内新入队的消息可能没人消费：解闸后补一次调度
            processQueuesAfterSlotFreed()
        }
        agentNotificationCenter.clearAll()
        _queuedRequests.value = emptyMap()
        goalEmptyTurnCounts.clear()
        persistHandoffState()
        _runningCommandSessions.value = emptySet()
        commandJobs.clear()
        _agentStates.value = _agentStates.value.mapValues { AgentUIState.Idle }
        _streamingTexts.value = emptyMap()
        _streamingReasonings.value = emptyMap()
        _reasoningTimings.value = emptyMap()
        _runningTools.value = emptyMap()
        _retryStates.value = emptyMap()
        // 这里是「停止全部」，job 已批量取消，排除项无意义
        releaseKeepalive(excludingSessionId = null)
        stoppedStates.forEach { state -> viewModelScope.launch { persistStoppedContent(state) } }
    }

    /**
     * 主动打断当前会话正在运行的 agent：取消协程（会一并取消挂起的网络请求与容器命令进程），
     * 并把「执行中」的工具占位行收尾为「已停止」，避免悬挂的 spinner 与孤儿记录。
     */
    fun stopAgent() {
        val sessionId = _currentSessionId.value ?: return
        stopAgentSession(sessionId)
    }

    /**
     * 停止指定会话的 AI 任务（子代理停止/用户手动停止共用）。
     * 取消 job 并把未完成的流式内容落库为「已停止」；队列下一条照常执行。
     */
    fun stopAgentSession(sessionId: String) {
        // 用户主动停止：释放跨进程会话锁，下一次发送可立即开始（进程由取消链路负责回收）。
        engineSessionLock.forceRelease(sessionId)
        val job = sessionJobs[sessionId] ?: return
        if (!job.isActive) return
        // 用户在界面上手动停止运行中的子代理：交回并发槽位并告知父代理，否则槽位泄漏到进程重启，
        // 且父代理会一直等一条永不到达的完成通知。TaskTool 的 stop/del 已在 emit(STOPPED) 时释放过，
        // 那条路径下 release 返回 false，不会重复通知。
        if (subAgentEventBus.release(sessionId)) {
            viewModelScope.launch {
                val sub = sessionUseCase.getSessionById(sessionId)
                val parentId = sub?.parentId
                if (parentId != null) {
                    notifyParentSubAgentFinished(
                        parentSessionId = parentId,
                        subSessionId = sessionId,
                        title = sub.title,
                        outcome = NotificationOutcome.STOPPED,
                        detail = "用户在界面上手动停止了这个子代理，任务未完成。"
                    )
                }
            }
        }
        val stoppedState = snapshotStoppedState(sessionId)
        val pendingNotifs = agentNotificationCenter.pendingCount(sessionId)
        FileLogger.d(TAG, "stopAgent: sid=$sessionId runningTools=${stoppedState?.runningTools?.size ?: 0} pendingPerm=${stoppedState?.pendingPermission?.id} pendingNotifs=$pendingNotifs state=${_agentStates.value[sessionId]}")
        // 先置「停止中」闸门，再取消/杀进程：期间新消息只入队、队列不消费，
        // 直到旧进程真正退出、finally 清掉闸门后才允许下一轮。
        // 连点停止幂等：闸门已在说明上一击的停止正在收尾，重入只会产生重复
        // 「已停止」消息与多余看门狗，直接忽略。
        if (!stoppingSessions.add(sessionId)) return
        engineProcessRegistry.kill(sessionId)
        // cancel() 在 Dispatchers.Main.immediate 上可能立即恢复挂起协程
        // （如 awaitApproval 的 CompletableDeferred.await），旧 job 的 finally →
        // flushPendingNotifications 在 cancel() 调用栈内同步执行并可能启动新 job。
        // 不预先清除待送通知——它们应由 finally 正常 flush 给新 job 处理。
        job.cancel()
        // 兜底解闸：旧 job 若卡在不可取消的阻塞里，15 秒后也必须让后续消息能继续，
        // 不能永久停在「停止中」只能重启 App。
        viewModelScope.launch {
            delay(STOP_WATCHDOG_MS)
            if (stoppingSessions.remove(sessionId)) {
                FileLogger.w(TAG, "停止闸门超时，强制解闸: sid=$sessionId")
                processNextInQueue(sessionId)
            }
        }
        // cancel 可能已同步执行完 finally（flush 启动了新 job 并注册到 sessionJobs），
        // 此时不能再覆盖新 job 的状态；仅当无新 job 接管时才做清理。
        if (sessionJobs[sessionId]?.isActive != true) {
            agentNotificationCenter.clear(sessionId)
            setAgentState(sessionId, AgentUIState.Idle)
        }
        _runningTools.value = _runningTools.value - sessionId
        setStreamingText(sessionId, null)
        setStreamingReasoning(sessionId, null)
        setCompacting(sessionId, false)
        setRetryState(sessionId, null)
        viewModelScope.launch {
            if (stoppedState != null) persistStoppedContent(stoppedState)
            setStreamingText(sessionId, null)
            setStreamingReasoning(sessionId, null)
            setCompacting(sessionId, false)
            setRetryState(sessionId, null)
            // 队列下一条由旧 job 的 finally 在进程退出、闸门清除后消费；
            // 这里不再立即触发，避免旧 CLI 未死就拉起第二份。
        }
    }

    /**
     * 停止收尾快照（须在 cancel 前抓取）：cancel 后内存态即被清空，未完成工具/流式文本/
     * 待授权调用需用快照落库收尾；无任何未完成状态时返回 null。
     */
    private fun snapshotStoppedState(sessionId: String): StoppedSessionState? {
        val runningTools = _runningTools.value[sessionId]?.values?.toList() ?: emptyList()
        val streamingText = _streamingTexts.value[sessionId]
        val streamingReasoning = _streamingReasonings.value[sessionId]
        val pendingPermission = toolPermissionManager.pendingForSession(sessionId)
        if (runningTools.isEmpty() && streamingText.isNullOrEmpty() &&
            streamingReasoning.isNullOrEmpty() && pendingPermission == null
        ) {
            return null
        }
        return StoppedSessionState(sessionId, runningTools, streamingText, streamingReasoning, pendingPermission)
    }

    /** 把被停止会话的未完成工具/流式文本/待授权调用落库为终态（UI 状态清理由调用方负责）。 */
    private suspend fun persistStoppedContent(state: StoppedSessionState) {
        val stoppedText = context.getString(R.string.agent_stopped_by_user)
        if (state.runningTools.isNotEmpty()) {
            // 并行执行被中止：所有未完成的工具都落库为「已停止」
            state.runningTools.forEach { running ->
                val partial = running.text.trimEnd()
                val content = if (partial.isNotEmpty()) "$partial\n\n$stoppedText" else stoppedText
                messagePersistenceUseCase.persist(
                    sessionId = state.sessionId,
                    role = MessageRole.TOOL,
                    content = content,
                    id = running.messageId,
                    toolCallId = running.messageId.removePrefix("tool_"),
                    toolName = running.toolName.ifBlank { null },
                    toolArgs = running.toolArgs.ifBlank { toolArgsByMsgId[running.messageId] },
                    isError = true
                )
                toolArgsByMsgId.remove(running.messageId)
            }
        } else if (!state.streamingText.isNullOrEmpty() || !state.streamingReasoning.isNullOrEmpty()) {
            val partial = (state.streamingText ?: "").trimEnd()
            val content = if (partial.isNotEmpty()) "$partial\n\n$stoppedText" else stoppedText
            val reasoning = state.streamingReasoning?.takeIf { it.hasVisibleContent() }
            messagePersistenceUseCase.persist(
                sessionId = state.sessionId,
                role = MessageRole.ASSISTANT,
                content = content,
                reasoning = reasoning
            )
        }
        // 授权弹窗挂起中的工具调用：awaitApproval 挂起期间 _runningTools 为空
        // （ToolCallStarted 在授权通过后才发出），但 AssistantText 已落库了带
        // tool_call 声明的 assistant 消息。不补结果会导致该 tool_call 成为
        // 孤立记录，被 buildHistory 的 validIds 交集过滤掉，AI 不知道自己曾调用过。
        if (state.pendingPermission != null) {
            val msgId = "tool_${state.pendingPermission.id}"
            messagePersistenceUseCase.persist(
                sessionId = state.sessionId,
                role = MessageRole.TOOL,
                content = stoppedText,
                id = msgId,
                toolCallId = state.pendingPermission.id,
                toolName = state.pendingPermission.toolName,
                isError = true
            )
        }
    }

    private data class StoppedSessionState(
        val sessionId: String,
        val runningTools: List<RunningToolOutput>,
        val streamingText: String?,
        val streamingReasoning: String?,
        val pendingPermission: PendingToolPermission?
    )

    // region 会话管理

    /** 新建会话；工作区里已有空会话时直接切过去复用（当前会话为空则优先），避免堆积空会话。 */
    fun newSession() = viewModelScope.launch {
        val ws = _currentWorkspace.value
        if (ws.isBlank()) return@launch
        ensureCurrentSession(ws)
    }

    /**
     * 确保有一个当前会话（与 [newSession] 同一套空会话复用判定），返回会话 id。
     * 供「新建会话并直接发入首条消息」的开箱即用入口复用。
     */
    private suspend fun ensureCurrentSession(ws: String, title: String? = null): String {
        val curId = _currentSessionId.value
        val reusableId = if (curId != null && sessionUseCase.isSessionEmpty(curId)) {
            curId
        } else {
            sessionUseCase.getEmptySessionOfWorkspace(ws)?.id
        }
        return if (reusableId != null) {
            setAgentState(reusableId, AgentUIState.Idle)
            _currentSessionId.value = reusableId
            reusableId
        } else {
            // 新会话时异步重连未连接的 MCP server，让 manageMcp 新增的配置真正生效；
            // 不阻塞会话创建——MCP 环境未就绪/超时时不能卡住「新建会话」。
            mcpManager.reconnectUnconnectedAsync()
            val created = createSession(ws)
            val s = if (title.isNullOrBlank()) created else created.copy(title = title)
            sessionUseCase.upsertSession(s)
            s.id.also { _currentSessionId.value = it }
        }
    }

    /**
     * 开箱即用入口（开发环境一键搭建等）：确保会话就绪后直接把 [request] 发入该会话。
     * 会话忙时走统一队列排队，不绕过发送纪律；被拒（如硬阈值暂停）时回调 false。
     */
    fun startSessionWithRequest(request: String, title: String? = null, onResult: (Boolean) -> Unit = {}) = viewModelScope.launch {
        val ws = _currentWorkspace.value
        if (ws.isBlank()) {
            onResult(false)
            return@launch
        }
        val sid = ensureCurrentSession(ws, title)
        // projectRoot 必须显式传：空值会让系统提示词与 CLI 引擎失去工作区上下文
        onResult(enqueueAgentRequest(request = request, projectRoot = ws, targetSessionId = sid))
    }

    fun setCurrentSessionId(id: String) {
        if (_currentSessionId.value == id) return
        _currentSessionId.value = id
    }

    fun setSessionMode(mode: AgentMode) {
        val sid = _currentSessionId.value ?: return
        // FB2：镜像到悬浮球 Hub（面板模式循环按钮显示当前模式）
        floatBallSessionHub.updateModeEngine(mode, floatBallSessionHub.state.value.voiceEngine)
        viewModelScope.launch {
            sessionUseCase.updateMode(sid, mode.name)
            // 内置引擎下原生档位与语义档位同名（BUILD/PLAN/AUTO），两列必须同步，
            // 否则引擎切到内置后仍会按旧 engineMode 派生语义。
            val engine = currentSessionState.value?.engine
            if (engine == null) sessionUseCase.updateEngineMode(sid, mode.name)
            // 工作期间切换：把新模式作为系统事件投递给运行中的 agent，本轮即时生效（见 StatefulAgentWorkflow）。
            // 空闲时无需投递——下一轮开轮会按新模式注入一次提醒。
            if (sessionJobs[sid]?.isActive == true) {
                agentNotificationCenter.enqueue(
                    sid,
                    PendingNotification(
                        kind = AgentNotificationKind.MODE_CHANGE,
                        sourceId = "user",
                        title = mode.name,
                        outcome = NotificationOutcome.COMPLETED,
                        newMode = mode
                    )
                )
            }
        }
    }

    fun setSessionReasoningEffort(effort: ReasoningEffort) {
        val sid = _currentSessionId.value ?: return
        viewModelScope.launch {
            sessionUseCase.updateReasoningEffort(sid, effort.name)
            // 同步记忆到模型级默认档位，供后续新建会话沿用
            val s = sessionUseCase.getSessionById(sid)?.toDomain()
            val pid = s?.providerId
            val model = s?.model
            if (!pid.isNullOrBlank() && !model.isNullOrBlank()) {
                modelReasoningEffortRepository.set(pid, model, effort.name)
            }
        }
    }

    fun setSessionProviderModel(providerId: String, model: String) {
        val sid = _currentSessionId.value ?: return
        viewModelScope.launch {
            sessionUseCase.updateProviderModel(sid, providerId, model)
            _contextUsages.value = _contextUsages.value - sid
            // 空会话中的选择视为「新会话默认模型」，供下次新建会话沿用
            if (sessionUseCase.isSessionEmpty(sid)) {
                defaultModelSettingsRepository.setDefaultModel(providerId, model)
            }
        }
    }

    /** 输入框 `@` 文件引用菜单状态。 */
    private val _fileMentionState = MutableStateFlow<FileMentionState>(FileMentionState.Idle)
    val fileMentionState: StateFlow<FileMentionState> = _fileMentionState.asStateFlow()

    private var fileMentionJob: Job? = null

    /**
     * 打开 `@` 菜单：当前无清单时拉取一次；一次 `@` 会话内（[dismissFileMention] 前）不重复拉取。
     */
    fun requestFileMention() {
        val current = _fileMentionState.value
        if (current is FileMentionState.Ready || current is FileMentionState.Loading) return
        fileMentionJob?.cancel()
        _fileMentionState.value = FileMentionState.Loading
        fileMentionJob = viewModelScope.launch {
            val result = fileMentionRepository.loadFiles(_currentWorkspace.value)
            _fileMentionState.value = when (result) {
                is FileMentionRepository.LoadResult.Success -> FileMentionState.Ready(result.files)
                FileMentionRepository.LoadResult.Unavailable -> FileMentionState.Unavailable
                is FileMentionRepository.LoadResult.Failed -> FileMentionState.Error(result.message)
            }
        }
    }

    /** 关闭 `@` 菜单：丢弃清单，下次打开重新拉取，保证拿到最新文件列表。 */
    fun dismissFileMention() {
        fileMentionJob?.cancel()
        fileMentionJob = null
        _fileMentionState.value = FileMentionState.Idle
    }

    /** 在已就绪的清单里匹配当前查询；未就绪返回空。 */
    fun matchFileMentions(query: String): List<String> {
        val files = (_fileMentionState.value as? FileMentionState.Ready)?.files ?: return emptyList()
        return fileMentionRepository.match(files, query)
    }

    /** 暴露给 UI：输入框 `/` 菜单展示的命令列表（内置命令 + 已启用技能）。 */
    val slashCommands: StateFlow<List<SlashCommand>> get() = slashCommandRegistry.commands

    /** 重新扫描技能并刷新命令菜单；进入 `/` 菜单时调用，反映技能的增删改。 */
    fun refreshSlashCommands() {
        viewModelScope.launch { slashCommandRegistry.refresh() }
    }

    /** /init —— 触发 agent 回合，分析代码库并生成/改进项目规则文件。 */
    override fun initProject(prompt: String) {
        val sid = _currentSessionId.value ?: return
        executeAgentRequestStream(
            request = prompt,
            projectRoot = _currentWorkspace.value,
            targetSessionId = sid,
            isAutoTrigger = true
        )
    }

    /** 技能触发 —— 把技能正文作为本轮指令执行。 */
    override fun runSkill(skill: Skill, args: String) {
        val sid = _currentSessionId.value ?: return
        executeAgentRequestStream(
            request = SlashCommandRegistry.buildSkillPrompt(skill, args),
            projectRoot = _currentWorkspace.value,
            targetSessionId = sid,
            isAutoTrigger = true
        )
    }

    /** /usage —— 以 Markdown 表格输出今日与累计的调用次数、token 用量与预估费用。 */
    override fun showUsage() {
        val sid = _currentSessionId.value ?: return
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            val todayStart = Calendar.getInstance().apply {
                timeInMillis = now
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
            val today = loadUsageSummary(todayStart)
            val allTime = loadUsageSummary(0L)
            val table = buildString {
                appendLine("| 项目 | 今日 | 累计 |")
                appendLine("|---|---|---|")
                appendLine("| 调用次数 | ${today.calls} | ${allTime.calls} |")
                // 输入总量已含缓存命中：把「新增输入」单独列出来，避免把百万级缓存读取误读成真实增量
                appendLine(
                    "| 新增输入 tokens | ${formatTokenCount((today.inputTokens - today.cachedInputTokens).coerceAtLeast(0))} " +
                        "| ${formatTokenCount((allTime.inputTokens - allTime.cachedInputTokens).coerceAtLeast(0))} |"
                )
                appendLine("| 缓存命中 tokens | ${formatTokenCount(today.cachedInputTokens)} | ${formatTokenCount(allTime.cachedInputTokens)} |")
                appendLine("| 输出 tokens | ${formatTokenCount(today.outputTokens)} | ${formatTokenCount(allTime.outputTokens)} |")
                appendLine("| 预估费用 | ${formatCostUsd(today.costUsd)} | ${formatCostUsd(allTime.costUsd)} |")
            }
            sessionUseCase.touch(sid, messagePersistenceUseCase.nextTimestamp())
            messagePersistenceUseCase.persist(sid, MessageRole.ASSISTANT, table.trimEnd(), isContextExcluded = true)
        }
    }

    /** /goal —— 管理当前会话的持续目标。 */
    override fun setSessionGoal(rawArgs: String) {
        val sid = _currentSessionId.value ?: return
        viewModelScope.launch {
            val session = sessionUseCase.getSessionById(sid) ?: return@launch
            val arg = rawArgs.trim()
            when {
                arg.isEmpty() -> persistGoalNotice(sid, goalSummary(session))
                arg.equals("clear", ignoreCase = true) || arg.equals("off", ignoreCase = true) -> clearGoal(sid)
                arg.equals("pause", ignoreCase = true) -> pauseGoal(sid)
                arg.equals("resume", ignoreCase = true) -> resumeGoal(sid)
                else -> setGoalText(sid, session, arg)
            }
        }
    }

    /** UI：暂停/恢复当前会话的 goal 自主循环。 */
    fun setGoalPaused(paused: Boolean) {
        val sid = _currentSessionId.value ?: return
        viewModelScope.launch { if (paused) pauseGoal(sid) else resumeGoal(sid) }
    }

    /** UI：清除当前会话的 goal。 */
    fun clearGoal() {
        val sid = _currentSessionId.value ?: return
        viewModelScope.launch { clearGoal(sid) }
    }

    private fun goalSummary(session: ChatSessionEntity): String {
        val goal = session.goal?.takeIf { it.isNotBlank() }
            ?: return "当前会话未设定目标。用 `/goal <目标>` 设定后，AI 会自主循环推进直到达成、受阻或预算耗尽。"
        val status = session.goalStatus
            ?.let { runCatching { GoalStatus.valueOf(it) }.getOrNull() }
            ?: GoalStatus.ACTIVE
        val statusLabel = when (status) {
            GoalStatus.ACTIVE -> "进行中"
            GoalStatus.PAUSED -> "已暂停"
            GoalStatus.COMPLETED -> "已完成"
            GoalStatus.BLOCKED -> "受阻"
            GoalStatus.EXHAUSTED -> "预算耗尽"
        }
        return "当前目标（$statusLabel，已续跑 ${session.goalTurnCount} 轮）：\n$goal"
    }

    private suspend fun setGoalText(sid: String, session: ChatSessionEntity, text: String) {
        val goalText = text.trim().take(MAX_GOAL_CHARS)
        if (goalText.isEmpty()) return
        goalEmptyTurnCounts.remove(sid)
        sessionUseCase.setGoal(sid, goalText, session.totalInputTokens, session.totalOutputTokens)
        // goal 与 PLAN 互斥：自主循环期间 PLAN 退出门禁需人工审查，故设定 goal 时若处于 PLAN 则强制退出。
        if (runCatching { AgentMode.valueOf(session.mode) }.getOrNull() == AgentMode.PLAN) {
            sessionUseCase.updateMode(sid, AgentMode.BUILD.name)
        }
        persistGoalNotice(
            sid,
            "已设定目标：$goalText\nAI 将自主循环推进，直到达成、受阻或预算耗尽（写操作仍按工具授权设置处理，PLAN 已停用）。" +
                "可随时 `/goal pause` / `/goal resume` / `/goal clear`。"
        )
        enqueueGoalTurn(sid, session.workspacePath, buildGoalPrompt(goalText, 1))
    }

    private suspend fun clearGoal(sid: String) {
        goalEmptyTurnCounts.remove(sid)
        sessionUseCase.setGoal(sid, null, 0, 0)
        persistGoalNotice(sid, "已清除当前目标。")
    }

    private suspend fun pauseGoal(sid: String) {
        val session = sessionUseCase.getSessionById(sid) ?: return
        if (session.goal.isNullOrBlank()) {
            persistGoalNotice(sid, "当前会话未设定目标。")
            return
        }
        sessionUseCase.updateGoalStatus(sid, GoalStatus.PAUSED)
        persistGoalNotice(sid, "目标已暂停。用 `/goal resume` 继续。")
    }

    private suspend fun resumeGoal(sid: String) {
        val session = sessionUseCase.getSessionById(sid) ?: return
        val goal = session.goal?.takeIf { it.isNotBlank() }
        if (goal == null) {
            persistGoalNotice(sid, "当前会话未设定目标。")
            return
        }
        sessionUseCase.updateGoalStatus(sid, GoalStatus.ACTIVE)
        // 预算基线同步重置：EXHAUSTED 后直接 resume 会沿用旧基线立即再次耗尽，
        // 以当前累计量为新起点重新计预算（轮次计数保留，可看到总续跑轮数）。
        sessionUseCase.setGoal(sid, goal, session.totalInputTokens, session.totalOutputTokens)
        persistGoalNotice(sid, "目标已恢复，继续自主循环（预算基线已重置）。")
        enqueueGoalTurn(sid, session.workspacePath, buildGoalPrompt(goal, session.goalTurnCount + 1))
    }

    /**
     * goal 自主循环续跑：本轮正常完成后调用。目标仍激活、预算未耗尽且无待跑用户消息时，
     * 追加下一轮续跑；预算触顶则置 EXHAUSTED 并提示。
     */
    private suspend fun maybeQueueGoalContinuation(sessionId: String, isGoalTurn: Boolean, hadActivity: Boolean) {
        val session = sessionUseCase.getSessionById(sessionId) ?: return
        val goal = session.goal?.takeIf { it.isNotBlank() } ?: return
        if (session.goalStatus != GoalStatus.ACTIVE.name) return
        // 用户消息优先：队列里已有待跑项时不追加续跑，等用户消息跑完再续。
        if (!_queuedRequests.value[sessionId].isNullOrEmpty()) return
        // 空回合熔断：自动续跑回合连续无进展（既无工具调用也无可见正文）达到阈值即置 BLOCKED。
        if (isGoalTurn) {
            if (hadActivity) {
                goalEmptyTurnCounts.remove(sessionId)
            } else {
                val n = (goalEmptyTurnCounts[sessionId] ?: 0) + 1
                if (n >= MAX_GOAL_EMPTY_TURNS) {
                    goalEmptyTurnCounts.remove(sessionId)
                    sessionUseCase.updateGoalStatus(sessionId, GoalStatus.BLOCKED)
                    persistGoalNotice(
                        sessionId,
                        "目标自主循环连续 $MAX_GOAL_EMPTY_TURNS 轮无进展，已置为「受阻」并停止。可 `/goal resume` 继续或 `/goal clear` 清除。"
                    )
                    return
                }
                goalEmptyTurnCounts[sessionId] = n
                // 只在计数增长时落盘：这是熔断的唯一依据，丢失会让空转从 0 重来。
                persistHandoffState()
            }
        } else if (hadActivity) {
            // 用户回合有活动也重置计数：熔断只针对「连续的」空 goal 回合，不被用户回合打断累积。
            goalEmptyTurnCounts.remove(sessionId)
        }
        val maxTurns = generalSettingsRepository.goalMaxTurns()
        val maxTokens = generalSettingsRepository.goalMaxTokens()
        val usedTokens = (session.totalInputTokens - session.goalStartInputTokens).coerceAtLeast(0) +
            (session.totalOutputTokens - session.goalStartOutputTokens).coerceAtLeast(0)
        if (session.goalTurnCount >= maxTurns || usedTokens >= maxTokens) {
            sessionUseCase.updateGoalStatus(sessionId, GoalStatus.EXHAUSTED)
            persistGoalNotice(
                sessionId,
                "目标自主循环已达预算上限（轮次上限 $maxTurns 轮 / token 预算 $maxTokens），已停止。" +
                    "可 `/goal resume` 继续或 `/goal clear` 清除。"
            )
            return
        }
        sessionUseCase.incrementGoalTurn(sessionId)
        enqueueGoalTurn(sessionId, session.workspacePath, buildGoalPrompt(goal, session.goalTurnCount + 1))
    }

    /** 把一轮 goal 续跑/启动请求交给会话：空闲则立即执行，忙则入队（用户消息优先）。不落库。 */
    private fun enqueueGoalTurn(sessionId: String, workspacePath: String, prompt: String) {
        val accepted = enqueueAgentRequest(
            request = prompt,
            modelRequest = prompt,
            projectRoot = workspacePath,
            isAutoTrigger = true,
            persistUserMessage = false,
            targetSessionId = sessionId
        )
        if (!accepted) {
            // 硬阈值暂停拦截：goal 同步置暂停，避免续跑被静默丢弃而目标仍显示「进行中」。
            viewModelScope.launch {
                sessionUseCase.updateGoalStatus(sessionId, GoalStatus.PAUSED)
                persistGoalNotice(
                    sessionId,
                    "上下文已达硬阈值、会话已暂停，目标自主循环同步暂停。完成交接后可用 `/goal resume` 继续。"
                )
            }
        }
    }

    private fun buildGoalPrompt(goal: String, turn: Int): String =
        "【目标自主循环 · 第 $turn 轮】继续推进目标：$goal\n" +
            "按系统提示中的完成审计与受阻审计规则决定是否调用 goalStatus；未达成则直接继续下一步。"

    private suspend fun persistGoalNotice(sid: String, text: String) {
        sessionUseCase.touch(sid, messagePersistenceUseCase.nextTimestamp())
        messagePersistenceUseCase.persist(sid, MessageRole.ASSISTANT, text, isContextExcluded = true)
    }

    private data class UsageSummary(
        val calls: Int,
        val inputTokens: Long,
        val outputTokens: Long,
        val cachedInputTokens: Long,
        val costUsd: Double
    )

    /**
     * 余额探测结果的短期缓存：providerId → (展示串, 查询时刻)。
     *
     * 负结果也缓存（value=null）：接口不通/没权限时状态条每次刷新都会重新探测就太吵了。
     */
    private val balanceProbeCache = mutableMapOf<String, Pair<String?, Long>>()

    /**
     * 查一次该渠道的真实余额（中转站/网关/官方支持的接口）。拿不到返回 null，调用方回落到估算。
     *
     * 配了自定义面板脚本的渠道直接返回 null——脚本是用户显式配置的来源，优先级更高，
     * 没必要再多打一次网络。
     */
    suspend fun probeProviderBalance(providerId: String): String? = withContext(Dispatchers.IO) {
        val provider = aiProviderRepository.getAllProviders().first()
            .firstOrNull { it.id == providerId } ?: return@withContext null
        if (provider.dashboardScriptPath.isNotBlank()) return@withContext null

        val now = System.currentTimeMillis()
        balanceProbeCache[providerId]?.let { (value, at) ->
            if (now - at < BALANCE_PROBE_TTL_MS) return@withContext value
        }
        val value = runCatching { providerBalanceProbe.probe(provider) }.getOrNull()
        balanceProbeCache[providerId] = value to now
        value
    }

    /**
     * 单个会话的估算花费（USD）。拿不到渠道类型或单价时按 0 计，整表失败返回 null。
     *
     * 与 [loadUsageSummary] 同口径，只是过滤条件换成 sessionId：顶栏状态条展示的是
     * 「这个会话花了多少」，而不是「某个时间窗内花了多少」。
     */
    private suspend fun computeSessionCostUsd(sessionId: String): Double? = withContext(Dispatchers.IO) {
        runCatching {
            val stats = llmCallRecordDao.getSessionModelProviderCostStats(sessionId)
            if (stats.isEmpty()) return@runCatching null
            val providerTypes = aiProviderRepository.getAllProviders().first()
                .associate { it.id to it.type }
            stats.sumOf { stat ->
                val model = stat.model ?: return@sumOf 0.0
                modelCostCalculator.costUsd(
                    providerId = stat.providerId.orEmpty(),
                    providerType = stat.providerId?.let { providerTypes[it] } ?: ProviderType.OPENAI,
                    model = model,
                    inputTokens = stat.inputTokens,
                    cachedInputTokens = stat.cachedInputTokens,
                    outputTokens = stat.outputTokens,
                    cacheCreationTokens = stat.cacheCreationTokens
                ) ?: 0.0
            }
        }.getOrNull()
    }

    /** 汇总自 [start] 起的调用次数、token 与预估费用；费用按「渠道 + 模型」分组逐组估算，才取得到自定义单价。 */
    private suspend fun loadUsageSummary(start: Long): UsageSummary = withContext(Dispatchers.IO) {
        val summary = llmCallRecordDao.getSummary(start).first()
        val providerTypes = aiProviderRepository.getAllProviders().first().associate { it.id to it.type }
        val cost = llmCallRecordDao.getModelProviderCostStats(start).first().sumOf { stat ->
            val model = stat.model ?: return@sumOf 0.0
            modelCostCalculator.costUsd(
                providerId = stat.providerId.orEmpty(),
                providerType = stat.providerId?.let { providerTypes[it] } ?: ProviderType.OPENAI,
                model = model,
                inputTokens = stat.inputTokens,
                cachedInputTokens = stat.cachedInputTokens,
                outputTokens = stat.outputTokens,
                cacheCreationTokens = stat.cacheCreationTokens
            ) ?: 0.0
        }
        UsageSummary(summary.calls, summary.inputTokens, summary.outputTokens, summary.cachedInputTokens, cost)
    }

    /** /handoff 与「准备交接」——即时拼装接手快照（零模型调用），复制到剪贴板并在会话内展示。 */
    override fun prepareHandoffSnapshot() {
        val sid = _currentSessionId.value ?: return
        viewModelScope.launch {
            val copied = copyInstantHandoffToClipboard(sid)
            if (!copied) {
                // 快照拼不出来（如历史为空）：退回全量压缩链兕底，与确认交接同一素材
                runCatching { agentWorkflow.buildHandoffSummary(sid) }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?.let { summary ->
                        copyTextToClipboard(summary)
                        Toast.makeText(context, R.string.handoff_copy_done, Toast.LENGTH_SHORT).show()
                    }
                    ?: Toast.makeText(context, R.string.handoff_copy_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** 快照交接：即时拼装接手材料并复制剪贴板；拼不出来返回 false，由调用方兕底。 */
    private suspend fun copyInstantHandoffToClipboard(sessionId: String): Boolean {
        val doc = runCatching { agentWorkflow.buildInstantHandoffDoc(sessionId) }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: return false
        copyTextToClipboard(doc)
        Toast.makeText(context, R.string.handoff_copy_done, Toast.LENGTH_SHORT).show()
        return true
    }

    private fun copyTextToClipboard(text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("AiCode handoff", text))
    }

    /** /compress —— 手动触发当前会话的上下文压缩。 */
    override fun compactCurrentSession() {
        val sid = _currentSessionId.value ?: return
        if (isRunning) return
        sessionJobs[sid]?.let { if (it.isActive) return }
        val job = viewModelScope.launch {
            setCompacting(sid, true)
            var failed = false
            try {
                val changed = agentWorkflow.compactSession(sid) { event ->
                    when (event) {
                        is AgentEvent.CompactionStarted -> setCompacting(sid, true)
                        AgentEvent.CompactionFinished -> {
                            setCompacting(sid, false)
                            // CompactionFinished 在 finally 里无条件发出（失败也会发）：
                            // 只有真正成功才清掉估算事件，失败时保留，避免外圈熄掉误报「已腾出」。
                            if (!failed) _contextUsages.value = _contextUsages.value - sid
                        }
                        is AgentEvent.CompactionFailed -> {
                            failed = true
                            setCompacting(sid, false)
                            // 与自动压缩一致：落库无配对的 TOOL 消息渲染失败卡片，buildHistory 回放丢弃。
                            messagePersistenceUseCase.persist(
                                sessionId = sid,
                                role = MessageRole.TOOL,
                                content = event.reason,
                                toolName = COMPACTION_FAILURE_TOOL_NAME,
                                isError = true
                            )
                        }
                        else -> {}
                    }
                }
                // 压缩成功时 marker 分隔线 + 摘要卡片已提供反馈，不再落库重复的提示气泡；
                // 仅「无需压缩」（head 为空/无可压缩内容）时给出一条提示。
                if (!failed && !changed) {
                    messagePersistenceUseCase.persist(
                        sessionId = sid,
                        role = MessageRole.ASSISTANT,
                        content = context.getString(R.string.agent_context_no_compaction)
                    )
                }
                // 暂停兑底的会话：压缩成功即解除暂停，用户无需再点「继续」。
                if (!failed && changed && pausedHandoffSessions.remove(sid) != null) {
                    handoffContinuedSessions.add(sid)
                    persistHandoffState()
                    if (_handoffPrompt.value?.sessionId == sid) _handoffPrompt.value = null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLogger.e(TAG, "手动压缩失败: session=$sid", e)
                messagePersistenceUseCase.persist(
                    sessionId = sid,
                    role = MessageRole.ASSISTANT,
                    content = context.getString(R.string.agent_compaction_failed, e.message)
                )
            } finally {
                setCompacting(sid, false)
                // 压缩是异步流程，结束后接续队列中排队的下一条
                processNextInQueue(sid)
            }
        }
        sessionJobs[sid] = job
    }

    /** 用户批准计划，唤醒 workflow 继续在 BUILD 模式执行。 */
    fun approvePlanAndBuild() {
        planApprovalManager.resolve(PlanApprovalChoice.APPROVE)
    }

    /** 用户选择继续反馈，唤醒 workflow 回滚到 PLAN 模式。 */
    fun refinePlan() {
        planApprovalManager.resolve(PlanApprovalChoice.REFINE)
    }

    /** 预算面板：用户选择后回传决策，唤醒 workflow 继续执行或停止本轮任务。 */
    fun resolveBudgetApproval(id: String, choice: BudgetApprovalChoice) {
        budgetApprovalManager.resolve(id, choice)
    }

    fun selectSession(id: String) {
        if (_currentSessionId.value == id) return
        _currentSessionId.value = id
    }

    // ── 回收站（软删会话的恢复 / 彻底删除 / 逾期清理）──────────────

    /** 当前工作区回收站里的会话，按删除时间倒序。 */
    val trashedSessions: StateFlow<List<ChatSession>> = _currentWorkspace
        .flatMapLatest { path ->
            if (path.isBlank()) flowOf(emptyList())
            else chatSessionDao.getTrashedSessionsByWorkspace(path)
                .map { list -> list.map { it.toDomain() } }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** 从回收站恢复整组会话（父会话与子代理会话一起回列表）。 */
    fun restoreSession(id: String) = viewModelScope.launch {
        sessionUseCase.restoreSession(id)
    }

    /** 从回收站彻底删除整组会话：消息与待办随库删，检查点由这里连库带文件清掉。 */
    fun purgeSession(id: String) = viewModelScope.launch {
        forgetSessions(sessionUseCase.purgeSession(id))
    }

    /** 清空当前工作区的回收站。 */
    fun emptyTrash() = viewModelScope.launch {
        forgetSessions(sessionUseCase.purgeTrashOfWorkspace(_currentWorkspace.value))
    }

    /** 彻底删除后收尾：清检查点（库 + 快照文件）与各内存态，避免残留指向已删会话的状态。 */
    private suspend fun forgetSessions(ids: List<String>) {
        if (ids.isEmpty()) return
        ids.forEach { checkpointManager.clearSessionCheckpoints(it) }
        ids.forEach { sid -> clearSessionRuntimeState(sid) }
        persistHandoffState()
        if (_currentSessionId.value in ids) {
            val ws = _currentWorkspace.value
            _currentSessionId.value = if (ws.isBlank()) null
            else sessionUseCase.getFirstSessionOfWorkspace(ws)?.id ?: createAndUpsertSession(ws)
        }
    }

    fun deleteSessions(ids: Set<String>) = viewModelScope.launch {
        if (ids.isEmpty()) return@launch
        val allDeletedIds = mutableSetOf<String>()
        ids.forEach { id ->
            val deletedSession = sessionUseCase.getSessionById(id)
            if (deletedSession?.parentId != null) {
                subAgentEventBus.release(id)
            }
            // 软删（入回收站）：只给会话行打标记，消息/检查点/日志保留，恢复期内可完整恢复
            allDeletedIds.addAll(sessionUseCase.deleteSession(id))
        }

        allDeletedIds.forEach { sid -> clearSessionRuntimeState(sid) }
        persistHandoffState()

        if (_currentSessionId.value in allDeletedIds) {
            val ws = _currentWorkspace.value
            if (ws.isBlank()) {
                _currentSessionId.value = null
            } else {
                val remaining = sessionUseCase.getFirstSessionOfWorkspace(ws)
                if (remaining != null) {
                    _currentSessionId.value = remaining.id
                } else {
                    _currentSessionId.value = createAndUpsertSession(ws)
                }
            }
        }
    }

    fun deleteSession(id: String) = viewModelScope.launch {
        // 删掉运行中的子代理时先取它的父会话与标题（删库后就取不到了），稍后告知父代理。
        // 删的是父会话时无需通知（父会话本身也没了），但级联删掉的子会话仍要交回并发槽位。
        val deletedSession = sessionUseCase.getSessionById(id)
        val stoppedSubAgent = deletedSession?.takeIf { it.parentId != null && subAgentEventBus.release(id) }

        // 软删（入回收站）：不动消息与检查点，恢复时才能整组回来
        val deletedIds = sessionUseCase.deleteSession(id)

        deletedIds.forEach { sid -> clearSessionRuntimeState(sid) }
        persistHandoffState()

        if (_currentSessionId.value in deletedIds) {
            val ws = _currentWorkspace.value
            if (ws.isBlank()) {
                _currentSessionId.value = null
            } else {
                val remaining = sessionUseCase.getFirstSessionOfWorkspace(ws)
                if (remaining != null) {
                    _currentSessionId.value = remaining.id
                } else {
                    _currentSessionId.value = createAndUpsertSession(ws)
                }
            }
        }

        stoppedSubAgent?.let { sub ->
            notifyParentSubAgentFinished(
                parentSessionId = sub.parentId!!,
                subSessionId = sub.id,
                title = sub.title,
                outcome = NotificationOutcome.STOPPED,
                detail = "用户删除了这个子代理会话，任务未完成，其对话记录已不可读取。"
            )
        }
    }

    // Checkpoint Rewind 选中的目标消息 id
    private val _targetRewindMessageId = MutableStateFlow<String?>(null)
    val targetRewindMessageId: StateFlow<String?> = _targetRewindMessageId.asStateFlow()

    /**
     * 最近一次「回滚代码」因文件已被其他会话/用户改过而跳过的文件清单（逻辑路径）。
     *
     * 用一次性状态而不是事件流：UI 消费后调用 [clearRewindConflicts] 置空，避免重组时重复提示。
     */
    private val _rewindConflicts = MutableStateFlow<List<String>>(emptyList())
    val rewindConflicts: StateFlow<List<String>> = _rewindConflicts.asStateFlow()

    /** UI 已展示过冲突提示，清空以免重复弹。 */
    fun clearRewindConflicts() {
        _rewindConflicts.value = emptyList()
    }

    fun openRewindMenu(messageId: String) {
        _targetRewindMessageId.value = messageId
    }

    fun dismissRewindMenu() {
        _targetRewindMessageId.value = null
    }

    fun executeRewindOption(
        messageId: String,
        option: RewindOption,
        onFillPrompt: (String, List<AgentAttachment>) -> Unit
    ) = viewModelScope.launch {
        val sessionId = _currentSessionId.value ?: return@launch
        dismissRewindMenu()

        // 1. 停止当前正在运行的 Agent 任务及后续排队
        _queuedRequests.value = _queuedRequests.value + (sessionId to emptyList())
        agentNotificationCenter.clear(sessionId)
        val runningJob = sessionJobs[sessionId]
        if (runningJob != null && runningJob.isActive) {
            runningJob.cancelAndJoin()
        }
        sessionJobs.remove(sessionId)

        // 2. 重置会话运行、流式与检查点状态
        setAgentState(sessionId, AgentUIState.Idle)
        _runningTools.value = _runningTools.value - sessionId
        setStreamingText(sessionId, null)
        setStreamingReasoning(sessionId, null)
        setCompacting(sessionId, false)
        _contextUsages.value = _contextUsages.value - sessionId
        _compactionFailedSessions.value = _compactionFailedSessions.value - sessionId
        setRetryState(sessionId, null)
        checkpointManager.setActiveCheckpointId(sessionId, null)

        val checkpoint = checkpointDao.getCheckpointBySessionAndMessage(sessionId, messageId)
        val targetMsgEntity = agentMessageDao.getMessageById(messageId) ?: return@launch
        if (targetMsgEntity.isCompactionMarker || targetMsgEntity.isContextSummary) return@launch
        val attachments = targetMsgEntity.toUIMessage().attachments

        when (option) {
            RewindOption.RESTORE_CODE_AND_CONVERSATION -> {
                if (checkpoint != null) {
                    val result = checkpointManager.restoreCodeToCheckpoint(sessionId, checkpoint.id)
                    _rewindConflicts.value = result.skipped
                }
                messagePersistenceUseCase.rewindConversation(sessionId, targetMsgEntity.timestamp)
                withContext(Dispatchers.Main) { onFillPrompt(targetMsgEntity.content, attachments) }
            }
            RewindOption.RESTORE_CONVERSATION -> {
                messagePersistenceUseCase.rewindConversation(sessionId, targetMsgEntity.timestamp)
                withContext(Dispatchers.Main) { onFillPrompt(targetMsgEntity.content, attachments) }
            }
            RewindOption.RESTORE_CODE -> {
                if (checkpoint != null) {
                    val result = checkpointManager.restoreCodeToCheckpoint(sessionId, checkpoint.id)
                    _rewindConflicts.value = result.skipped
                }
            }
        }
    }

    /** 重命名会话标题。仅更新 title，不改 updatedAt，列表顺序保持不变。 */
    fun renameSession(id: String, newTitle: String) = viewModelScope.launch {
        val trimmed = newTitle.trim()
        if (trimmed.isEmpty()) return@launch
        sessionUseCase.updateTitle(id, trimmed)
    }

    /** 置顶/取消置顶会话。置顶后排在列表最前（置顶分组），不改 updatedAt。 */
    fun togglePinSession(id: String) = viewModelScope.launch {
        val pinned = sessions.value.find { it.id == id }?.isPinned ?: return@launch
        sessionUseCase.updatePinned(id, !pinned)
    }

    /** 导出单个会话为无密码备份格式（tar.gz），流式写入 [output]（调用方打开，本方法负责关闭）。成功回调 true，失败回调 false。 */
    fun exportSession(sessionId: String, output: OutputStream, onResult: (Boolean) -> Unit) = viewModelScope.launch {
        try {
            backupManager.exportSession(sessionId, output)
            onResult(true)
        } catch (e: Exception) {
            FileLogger.e("AIAgentViewModel", "exportSession failed", e)
            onResult(false)
        } finally {
            runCatching { output.close() }
        }
    }

    /** 导入单会话包的结果；NOT_SESSION_PACKAGE 表示选到的不是单会话导出包（全量备份/加密包应走备份页）；BUSY 表示已有导入在进行。 */
    enum class SessionImportResult { SUCCESS, FAILED, NOT_SESSION_PACKAGE, BUSY }

    /** 同标题冲突待选时的会话标题；null = 无挂起的冲突。UI 据此弹「覆盖/另存副本」。 */
    private val _sessionImportConflict = MutableStateFlow<String?>(null)
    val sessionImportConflict: StateFlow<String?> = _sessionImportConflict.asStateFlow()

    /** 导入互斥：从发起直到冲突确认/取消的整个周期持锁，防止并发导入互相覆盖单槽临时文件。 */
    private val sessionImportMutex = kotlinx.coroutines.sync.Mutex()

    private var pendingSessionImportFile: File? = null
    private var pendingSessionImportTitle: String? = null

    /**
     * 从 SAF Uri 导入单会话包（exportSession 产物，无密码）。包内会话与本地同 id 时视为恢复直接
     * upsert 覆盖；同标题不同 id 时挂起等用户选「覆盖/另存副本」（见 [confirmSessionImport]）；
     * 其余情况正常新增。加密包/全量备份归为 [SessionImportResult.NOT_SESSION_PACKAGE]。
     */
    fun importSession(uri: Uri, onResult: (SessionImportResult) -> Unit) = viewModelScope.launch {
        if (!sessionImportMutex.tryLock()) {
            onResult(SessionImportResult.BUSY)
            return@launch
        }
        try {
            val prepared = withContext(Dispatchers.IO) {
                // 加密备份带 AICODEBK 魔数：聊天入口不收（导出的单会话包永无密码），避免把密文当损坏文件报错
                val peek = context.contentResolver.openInputStream(uri)
                if (peek != null) {
                    val magic = peek.use { stream ->
                        val head = ByteArray(8)
                        val n = stream.read(head)
                        if (n == 8) head else ByteArray(0)
                    }
                    if (String(magic, Charsets.US_ASCII) == "AICODEBK") return@withContext null
                }
                val input = context.contentResolver.openInputStream(uri)
                    ?: error(context.getString(R.string.backup_read_failed))
                try {
                    backupManager.prepareImport(input, null)
                } finally {
                    runCatching { input.close() }
                }
            }
            if (prepared == null) {
                onResult(SessionImportResult.NOT_SESSION_PACKAGE)
                clearPendingSessionImport()
                return@launch
            }
            pendingSessionImportFile = prepared
            val preview = withContext(Dispatchers.IO) {
                prepared.inputStream().use { backupManager.previewImport(it, null) }
            }
            val p = preview.getOrThrow()
            val id = p.sessionId
            val title = p.sessionTitle
            if (id == null || title == null) {
                // 全量备份或旧版导出包：聊天入口不收，避免从聊天页误覆盖全量数据
                onResult(SessionImportResult.NOT_SESSION_PACKAGE)
                clearPendingSessionImport()
                return@launch
            }
            val localSessions = sessions.value
            if (localSessions.any { it.id == id } || localSessions.none { it.title.trim() == title.trim() }) {
                onResult(if (runSessionImport(prepared)) SessionImportResult.SUCCESS else SessionImportResult.FAILED)
                clearPendingSessionImport()
            } else {
                pendingSessionImportTitle = title
                _sessionImportConflict.value = title
            }
        } catch (e: Exception) {
            FileLogger.e("AIAgentViewModel", "importSession failed", e)
            // 旧版加密格式无魔数，openTar 报错文案含「加密备份」字样，同样归为引导去备份页
            val encrypted = e.message?.contains("加密备份") == true
            onResult(if (encrypted) SessionImportResult.NOT_SESSION_PACKAGE else SessionImportResult.FAILED)
            clearPendingSessionImport()
        }
    }

    /** 同标题冲突后用户的选择：覆盖=旧同名会话入回收站后导入；副本=直接导入共存。 */
    fun confirmSessionImport(overwrite: Boolean, onResult: (SessionImportResult) -> Unit) {
        val prepared = pendingSessionImportFile ?: return
        val title = pendingSessionImportTitle
        // 同步置空作重入闸：双击「覆盖」只生效第一次
        pendingSessionImportFile = null
        _sessionImportConflict.value = null
        viewModelScope.launch {
            val success = runCatching {
                if (overwrite) {
                    // 软删入回收站（可恢复），导入的新会话取而代之；等待软删完成再导入，
                    // 避免旧会话恰为当前会话时，导入完成后用户被切到新推出的空会话
                    sessions.value.filter { it.title.trim() == title?.trim() }
                        .map { deleteSession(it.id) }.joinAll()
                }
                runSessionImport(prepared)
            }.getOrElse { e ->
                FileLogger.e("AIAgentViewModel", "confirmSessionImport failed", e)
                false
            }
            onResult(if (success) SessionImportResult.SUCCESS else SessionImportResult.FAILED)
            clearPendingSessionImport(prepared)
        }
    }

    /** 取消同标题冲突的导入，丢弃已解包的临时文件。 */
    fun cancelSessionImport() {
        clearPendingSessionImport()
    }

    private suspend fun runSessionImport(prepared: File): Boolean {
        val result = withContext(Dispatchers.IO) {
            prepared.inputStream().use { backupManager.import(it, null, null) }
        }
        result.onFailure { FileLogger.e("AIAgentViewModel", "importSession restore failed", it) }
        return result.isSuccess
    }

    /** 清理导入中间态并释放导入互斥锁（仅 onCleared 等无锁路径可能未持锁，unlock 异常吞掉）。 */
    private fun clearPendingSessionImport(prepared: File? = null) {
        _sessionImportConflict.value = null
        pendingSessionImportTitle = null
        val file = prepared ?: pendingSessionImportFile
        pendingSessionImportFile = null
        if (file != null) {
            viewModelScope.launch(Dispatchers.IO + NonCancellable) { file.delete() }
        }
        runCatching { sessionImportMutex.unlock() }
    }

    private suspend fun ensureSession(): String {
        _currentSessionId.value?.let { return it }
        val ws = _currentWorkspace.value
        if (ws.isBlank()) return ""
        val id = sessionUseCase.getFirstSessionOfWorkspace(ws)?.id ?: createAndUpsertSession(ws)
        _currentSessionId.value = id
        return id
    }

    /** 新建会话并落库，返回 id。 */
    private suspend fun createAndUpsertSession(workspacePath: String): String {
        val s = createSession(workspacePath)
        sessionUseCase.upsertSession(s)
        return s.id
    }

    /**
     * 定时任务运行（Worker 离屏调用）：在工作区新建预设标题与运行模式的会话，返回会话 id。
     * 标题带「⏰」前缀与执行时间，与普通会话区分（见 scheduled-ai-task-plan §2.4）。
     */
    suspend fun createScheduledRunSession(workspacePath: String, title: String, runMode: AgentMode): String {
        val s = createSession(workspacePath).copy(title = title, mode = runMode.name)
        sessionUseCase.upsertSession(s)
        return s.id
    }

    /** 会话最近一轮是否成功完成（定时任务 Worker 读取运行结果用）。 */
    fun scheduledRunSucceeded(sessionId: String): Boolean = sessionId in _completedSessions.value

    // region 定时任务（会话侧创建与管理）

    /**
     * 创建一条 AI 定时任务（轻量型入口）。[schedule] 为 null 表示待排期（设置页可补配）。
     * 返回创建的任务，供 UI 弹提示（含排期描述）。
     */
    fun createScheduledAiTask(
        name: String,
        prompt: String,
        runMode: AgentMode,
        categories: Set<com.aicode.feature.schedule.domain.ScheduledAuthCategory>,
        schedule: com.aicode.feature.schedule.domain.TaskSchedule?
    ): com.aicode.feature.schedule.domain.ScheduledTask {
        val task = com.aicode.feature.schedule.domain.ScheduledTask(
            id = UUID.randomUUID().toString(),
            name = name.ifBlank { sessionUseCase.deriveTitle(prompt) },
            type = com.aicode.feature.schedule.domain.ScheduledTaskType.AI_TASK,
            prompt = prompt.trim(),
            runMode = runMode.name,
            authCategories = categories.toList(),
            workspacePath = _currentWorkspace.value,
            schedule = schedule ?: com.aicode.feature.schedule.domain.TaskSchedule(
                mode = com.aicode.feature.schedule.domain.ScheduleMode.UNSET
            )
        )
        viewModelScope.launch {
            scheduledTaskRepository.upsert(task)
            com.aicode.feature.schedule.domain.TaskScheduling.schedule(context, task)
        }
        return task
    }

    /**
     * 把当前审批面板中的计划排期为定时 Plan（「定时执行…」确认后调用）：
     * 存档计划正文并以 REFINE 解除本轮的审查挂起（会话留在 PLAN 模式，不立即施工）。
     */
    fun scheduleCurrentPlan(
        name: String,
        planText: String,
        categories: Set<com.aicode.feature.schedule.domain.ScheduledAuthCategory>,
        schedule: com.aicode.feature.schedule.domain.TaskSchedule?
    ): com.aicode.feature.schedule.domain.ScheduledTask? {
        // 计划正文缺失（审批状态已变化等边界）：不创建任务，静默跳过
        if (planText.isBlank()) return null
        val task = com.aicode.feature.schedule.domain.ScheduledTask(
            id = UUID.randomUUID().toString(),
            name = name.ifBlank { sessionUseCase.deriveTitle(planText) },
            type = com.aicode.feature.schedule.domain.ScheduledTaskType.AI_PLAN,
            planText = planText,
            sourceSessionId = _currentSessionId.value,
            runMode = AgentMode.BUILD.name,
            authCategories = categories.toList(),
            workspacePath = _currentWorkspace.value,
            schedule = schedule ?: com.aicode.feature.schedule.domain.TaskSchedule(
                mode = com.aicode.feature.schedule.domain.ScheduleMode.UNSET
            )
        )
        viewModelScope.launch {
            scheduledTaskRepository.upsert(task)
            com.aicode.feature.schedule.domain.TaskScheduling.schedule(context, task)
        }
        planApprovalManager.resolve(PlanApprovalChoice.REFINE)
        return task
    }

    /**
     * 「定时 Plan」面板的「准备计划」：切到 PLAN 模式（复用空会话或新建），
     * 把目标预填入输入草稿，由用户聊完计划后在审批面板排期。
     */
    fun startPlanDraftingSession(goal: String) {
        viewModelScope.launch {
            if (_currentWorkspace.value.isBlank()) return@launch
            val curId = _currentSessionId.value
            val targetId = if (curId != null && sessionUseCase.isSessionEmpty(curId)) {
                sessionUseCase.updateMode(curId, AgentMode.PLAN.name)
                curId
            } else {
                val sid = createAndUpsertSession(_currentWorkspace.value)
                sessionUseCase.updateMode(sid, AgentMode.PLAN.name)
                _currentSessionId.value = sid
                sid
            }
            _inputDrafts.value = _inputDrafts.value + (targetId to goal)
        }
    }

    // endregion

    /**
     * 创建新会话并按「新会话默认模型」绑定 provider/model；未设置默认时回退全局 active provider。
     * 所有新建会话的入口（冷启动、新建、删除兜底、ensureSession）都走这里。
     */
    private suspend fun createSession(workspacePath: String): ChatSessionEntity {
        val providerId = defaultModelSettingsRepository.getDefaultProviderId().takeIf { it.isNotBlank() }
        val model = defaultModelSettingsRepository.getDefaultModel().takeIf { it.isNotBlank() }
        val effort = if (providerId != null && model != null) {
            modelReasoningEffortRepository.get(providerId, model) ?: ReasoningEffort.MEDIUM.name
        } else {
            ReasoningEffort.MEDIUM.name
        }
        // 新会话默认引擎（引擎切换）：空串 = 本体内置工作流
        val engine = defaultModelSettingsRepository.getDefaultEngine().takeIf { it.isNotBlank() }
        return sessionUseCase.newSessionEntity(
            workspacePath = workspacePath,
            providerId = providerId,
            model = model,
            reasoningEffort = effort,
            engine = engine
        )
    }

    // endregion

    fun updateMessageContent(messageId: String, newContent: String) = viewModelScope.launch {
        try {
            messagePersistenceUseCase.updateContent(messageId, newContent)
        } catch (e: Exception) {
            FileLogger.e(TAG, "更新消息失败", e)
        }
    }

    fun deleteMessage(messageId: String) = viewModelScope.launch {
        try {
            messagePersistenceUseCase.deleteMessage(messageId)
        } catch (e: Exception) {
            FileLogger.e(TAG, "删除消息失败", e)
        }
    }

    private fun detectLanguage(filePath: String): String {
        return when (filePath.substringAfterLast(".").lowercase()) {
            "kt", "kotlin" -> "kotlin"
            "java" -> "java"
            "dart" -> "dart"
            "py" -> "python"
            "js" -> "javascript"
            "ts" -> "typescript"
            "tsx" -> "typescript"
            "jsx" -> "javascript"
            "go" -> "go"
            "rs" -> "rust"
            else -> "text"
        }
    }
}
