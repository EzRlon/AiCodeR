package com.aicode.feature.agent.presentation

import androidx.compose.runtime.Immutable
import com.aicode.feature.agent.domain.model.AgentImage
import com.aicode.feature.agent.domain.model.GoalStatus
import com.aicode.feature.agent.domain.provider.RetryErrorInfo
import com.aicode.feature.workspace.domain.FileEntry
import kotlinx.serialization.Serializable

/**
 * 侧边栏文件树的根节点：工作区根与当前容器根各一个。
 * 根节点不可重命名/删除，只能在其下新建。
 */
@Immutable
sealed interface FileTreeRoot {
    /** 根节点显示名。 */
    val label: String

    /** 工作区根：显示名固定为 `workspace`，对应容器路径 `~/workspace`。 */
    data object Workspace : FileTreeRoot {
        override val label: String = "workspace"
    }

    /**
     * 当前容器根，对应容器内 `/`。
     * 图标与「容器与镜像」列表一致：[osId] 识别到系统时用该系统 logo，
     * 未识别时 [remote] 为真用服务器图标、为假用硬盘图标。
     */
    data class Container(
        override val label: String,
        val osId: String?,
        val remote: Boolean
    ) : FileTreeRoot
}

/**
 * 侧边栏文件树的一个可见节点（已按展开状态扁平化，携带 [depth] 供 UI 缩进）。
 * 从工作区根与当前容器根就地展开：只有 [FileBrowseState.Success] 里出现的节点才是当前可见的。
 */
@Immutable
data class FileTreeNode(
    val entry: FileEntry,
    /** 容器绝对路径（如 `~/workspace/app/src`、`/etc/apk`）；根节点为其根路径（`~/workspace`、`/`）。 */
    val path: String,
    /** 缩进层级：根为 0，其直接子项为 1，依此类推。 */
    val depth: Int,
    /** 根节点信息；非根节点为 null。 */
    val root: FileTreeRoot? = null,
    /** 目录是否已展开；非目录恒为 false。 */
    val isExpanded: Boolean,
    /** 展开该目录时读取子项失败（如权限不足）；工作区根读取失败走 [FileBrowseState.Error]。 */
    val hasError: Boolean = false,
    /** 已展开但子项尚未就绪（后台补齐中）：UI 在该行显示等待动画。 */
    val isLoading: Boolean = false,
    /** 被工作区根 .gitignore 命中：UI 以橙色弱化显示（类 VSCode）。 */
    val ignored: Boolean = false
)

/** 文件浏览剪切板：一次只能持有一项，复制或剪切后待粘贴。 */
@Immutable
data class BrowseClipboard(
    /** 源条目所在目录路径。 */
    val sourcePath: String,
    /** 源条目显示名（UI 提示用）。 */
    val sourceName: String,
    /** 是否剪切（粘贴成功后删除源）。 */
    val isCut: Boolean
)

/** 单轮工作流的最终结果状态（供 [AgentUIState.Result] 使用）。 */
enum class WorkflowStatus {
    SUCCESS, PARTIAL_SUCCESS, FAILED, CANCELLED
}

sealed class AgentUIState {
    object Idle : AgentUIState()
    object Loading : AgentUIState()
    object Streaming : AgentUIState()
    data class Result(val status: WorkflowStatus) : AgentUIState()
    data class Error(val message: String) : AgentUIState()
}

/** 侧边栏「文件」Tab 的文件树读取状态。远程模式走 SFTP/exec，读取可能失败或较慢，故区分三态。 */
sealed interface FileBrowseState {
    data object Loading : FileBrowseState
    data class Success(val nodes: List<FileTreeNode>) : FileBrowseState
    data class Error(val detail: String?) : FileBrowseState
}

/** 一条聊天记录搜索命中：会话标题 + 消息片段，供侧边栏结果行展示。 */
@Immutable
data class ChatSearchHit(
    val sessionId: String,
    val sessionTitle: String,
    val messageId: String,
    /** 命中词为中心的正文片段（已折叠换行空白，两端按需加省略号）。 */
    val snippet: String,
    val timestamp: Long
)

/** 侧边栏聊天记录搜索状态：当前关键词与命中的扁平结果（按时间倒序）。 */
@Immutable
data class ChatSearchState(
    val query: String = "",
    val loading: Boolean = false,
    val hits: List<ChatSearchHit> = emptyList()
)

/**
 * 单次 LLM 请求完成事件（含当次消耗的 Token）。
 */
@Immutable
data class LlmCallEvent(
    val sessionId: String,
    val inputTokens: Int,
    val outputTokens: Int,
    val cachedTokens: Int = 0,
    val timestamp: Long = System.currentTimeMillis()
)

/**
 * 网络请求重试状态（仅用于 UI 实时展示「正在重试 (N/M)...」提示）。
 * [error] 为触发重试的错误摘要，UI 据此展示具体原因（如 429/500/网络断开）。
 * 与 [AgentUIState] 解耦：重试是 Streaming 的子状态，不改变顶层 agent 状态机。
 */
@Immutable
data class RetryState(val attempt: Int, val maxRetries: Int, val error: RetryErrorInfo? = null)

@Immutable
data class RequestQueueState(val requestsAhead: Int)

/**
 * 多 Key 自动切换状态（仅用于 UI 实时展示「已切换到第 N/M 个 Key」提示）。
 * 只在切换后重发前短暂存在，重新出内容或本轮结束即清除。
 */
@Immutable
data class KeySwitchState(val newIndex: Int, val total: Int)

@Immutable
data class AgentUIMessage(
    val id: String,
    val role: MessageRole,
    val content: String,
    val timestamp: Long = System.currentTimeMillis(),
    val attachments: List<AgentAttachment> = emptyList(),
    // 仅 TOOL 消息：渲染用，不参与上下文回放。
    val toolName: String? = null,
    // 仅 TOOL 消息：本次调用传入的参数（JSON 文本），渲染「执行的指令」用。
    val toolArgs: String? = null,
    val isError: Boolean = false,
    // 仅 ASSISTANT 消息：本轮模型的思考过程，渲染为可折叠「思考过程」气泡；无则为 null。
    val reasoning: String? = null,
    // 上下文压缩内部锚点：不显示用户气泡，渲染为压缩分隔线。
    val isCompactionMarker: Boolean = false,
    // 上下文压缩生成的摘要消息：渲染为可展开的压缩摘要卡片，颜色与工具调用区分。
    val isContextSummary: Boolean = false,
    // 上下文压缩失败记录（TOOL 消息）：渲染为可展开的失败卡片，展示失败原因。
    val isCompactionFailure: Boolean = false,
    // 后台任务完成通知：参与模型上下文但不显示为普通用户气泡，渲染为轻量提示条。
    val isBackgroundNotification: Boolean = false,
    // 收尾独立验收报告（TOOL 消息）：渲染为可展开的验收卡片，回放不进模型上下文。
    val isVerificationReport: Boolean = false,
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    // 仅 ASSISTANT 消息：本次调用输入中命中服务端缓存的 token 数，气泡下方据此算缓存命中率。
    val cachedInputTokens: Int = 0,
    // 仅 USER 消息：消息类型标签键（如 "bug_fix"）；null=未分类。渲染为气泡小徽章。
    val intentType: String? = null,
    // 仅 ASSISTANT 消息：首包与生成窗口毫秒，气泡下方耗时徽章与 Token 统计图表使用。
    val ttfbMillis: Int? = null,
    val generationWindowMillis: Int? = null
)

@Immutable
@Serializable
data class AgentAttachment(
    val fileName: String,
    val containerPath: String,
    val localPath: String,
    val mimeType: String,
    val sizeBytes: Long,
    val isImage: Boolean
)

/** 权威定义在 domain 层（[com.aicode.feature.agent.domain.model.MessageRole]），此处保留 typealias
 *  免改 UI 层既有 import，同时让 domain/data 不再反向依赖 presentation。 */
typealias MessageRole = com.aicode.feature.agent.domain.model.MessageRole

/**
 * 后台任务完成通知的固定前缀。既是
 * [com.aicode.feature.agent.domain.notification.AgentNotificationFormatter] 生成通知消息时的起首文本，
 * 也是 UI 层识别此类消息（不渲染为普通用户气泡）的依据。改这里需同步两边。
 */
const val BACKGROUND_NOTIFICATION_PREFIX = "[系统通知 - 非用户输入]"

/**
 * 上下文压缩失败记录的 TOOL 消息 toolName。既是落库时的标记，也是 UI 识别失败卡片的依据；
 * 该消息无配对 toolCallId，[MessagePersistenceUseCase.buildHistory] 回放时会自动丢弃，不进入模型上下文。
 */
const val COMPACTION_FAILURE_TOOL_NAME = "上下文压缩"

/**
 * 独立验收报告的 TOOL 消息 toolName。既是落库时的标记，也是 UI 识别验收卡片的依据；
 * 该消息无配对 toolCallId，[MessagePersistenceUseCase.buildHistory] 回放时会自动丢弃，不进入模型上下文。
 */
const val VERIFICATION_REPORT_TOOL_NAME = "独立验收"

/**
 * 一次会话消息查询的结果快照。
 * - [sessionId]：这批消息所属会话；null 表示当前还没有解析出会话（冷启动中）。
 * - [messages]：已过滤、可直接渲染的消息列表。
 * - [loaded]：是否已经从数据库读到该会话的数据，用以区分「加载中」与「空会话」。
 */
@Immutable
data class ChatMessagesState(
    val sessionId: String?,
    val messages: List<AgentUIMessage>,
    val loaded: Boolean,
    val hasMore: Boolean = false,
    val isLoadingMore: Boolean = false
)

/**
 * 「不出墨」的码点：虽非空白、也不属格式(Cf)/控制(Cc)，却渲染为零宽或纯空白。
 * 关键是 Hangul filler 一族——它们的 Unicode 类别是 Lo(其他字母)，所以**任何按类别判定的
 * 方案都抓不到**，必须显式列举。这是上一版「只过滤 Cf/Cc」修复失效的真正原因：部分模型在
 * 纯工具调用轮次吐出 U+3164 等填充字符，每调一次工具就漏出一个空气泡。
 */
internal val BLANK_GLYPH_CODE_POINTS: Set<Char> = setOf(
    0x115F, 0x1160, 0x3164, 0xFFA0, // Hangul filler（Lo，零宽，按类别抓不到）
    0x2800,                         // Braille pattern blank（So，纯空点）
    0x034F,                         // 组合用字位连接符 CGJ
    0x17B4, 0x17B5,                 // Khmer 固有元音（零宽）
    0x2060, 0xFEFF,                 // 词连接符 / BOM（Cf，冗余兜底）
    0x200B, 0x200C, 0x200D,         // 零宽空格 / ZWNJ / ZWJ（Cf，冗余兜底）
).mapTo(HashSet()) { it.toChar() }

/**
 * 文本是否含「可见(出墨)」内容。判定 = 至少有一个字符既非空白、又不属不可见类别(Cf/Cc/代理)、
 * 也不在 [BLANK_GLYPH_CODE_POINTS] 黑名单内。比 [CharSequence.isBlank] 严格得多：
 * 后者只把 whitespace 当空，会让零宽/填充字符漏出空白气泡。
 * 这是「是否渲染助手气泡」的唯一关门，持久化归一化与各渲染/过滤层共用它，改此一处即全链路生效。
 * 注意：保留代理对(emoji 等)与普通可见字符；零宽连接符 ZWJ 只在「整条文本是否为空」上当空，
 * 不会从展示文本里被剔除，故 emoji 连字序列不受影响。
 */
fun CharSequence.hasVisibleContent(): Boolean {
    var i = 0
    while (i < length) {
        val ch = get(i)
        if (!ch.isWhitespace() && ch.category != CharCategory.FORMAT &&
            ch.category != CharCategory.CONTROL && ch !in BLANK_GLYPH_CODE_POINTS
        ) {
            // 代理区划（emoji 所在补全平面）仅在成对的合法高/低代理时算可见，孤立或残缺代理仍判空
            if (ch.category != CharCategory.SURROGATE) return true
            if (Character.isHighSurrogate(ch) && i + 1 < length && Character.isLowSurrogate(get(i + 1))) return true
        }
        i++
    }
    return false
}

/**
 * 运行中工具的实时累积输出。仅存内存、不落库：用于在该工具消息气泡里实时叠加显示
 * 命令逐行 stdout；命令结束后清空，最终完整结果走正常 persist 落库。
 */
@Immutable
data class RunningToolOutput(val messageId: String, val text: String, val toolName: String = "", val toolArgs: String = "")

data class QueuedRequest(
    val id: String,
    val request: String,
    val modelRequest: String = request,
    val currentFile: String?,
    val selectedCode: String?,
    val projectRoot: String,
    val inputImages: List<AgentImage> = emptyList(),
    val inputAttachments: List<AgentAttachment> = emptyList(),
    val isAutoTrigger: Boolean = false,
    /** 消息类型标签键（仅 USER 行）：入队时保留，执行前随清草稿后仍能随请求落库。 */
    val intentType: String? = null,
    /** 是否把本轮用户消息落库；goal 续跑等内部轮次置 false，避免污染会话历史。 */
    val persistUserMessage: Boolean = true,
    /**
     * 强制插队标记（方案 B）：外部 CLI 引擎一次回合一个进程、不打断当前回合，把该消息
     * 标为优先，[processNextInQueue] 在当前回合结束后第一时间消费它（优先于 FIFO）。
     */
    val isPriority: Boolean = false
)

/** 会话级持续目标（goal）的 UI 快照：文本、状态与已续跑轮数。 */
@Immutable
data class SessionGoalUi(
    val text: String,
    val status: GoalStatus,
    val turnCount: Int
)

/**
 * 当前会话已召唤专家团的 UI 快照：供输入栏横幅展示「用的是哪个团、有谁」。
 *
 * [displayName] 优先取商店译文名，[memberNames] 是各成员的显示名（见 TeamMemberNaming），
 * 一处解析、多处复用，保证横幅、选择面板、消息流显示同一个名字。
 */
@Immutable
data class TeamBannerUi(
    /** 团标识（db 里的 teamName）。 */
    val name: String,
    /** 展示名（译文优先，缺省退回标识）。 */
    val displayName: String,
    /** 成员显示名列表（顺序与定义一致）。 */
    val memberNames: List<String>,
    /**
     * 成员标识列表（`TeamDefinition.members` 原样，顺序一致）——实时状态匹配用。
     * 与 [memberNames] 一一对应，但保真：显示名可能重名，标识不会。
     */
    val memberIds: List<String> = emptyList(),
    /**
     * 成员标识 → 子代理定义名（`AgentDefinition.name`）。
     *
     * 为什么两个都留：团队定义按**文件名**引用成员（`members: [product-manager]`），
     * 而派发时落库的 `subagentType` 是**定义名**（`PM`）——两侧名字不同，必须先把标识
     * 解析成定义名才能与子代理会话对上号。解析在构造横幅时一次算好（那里本就要查定义），
     * 组合流里零 IO。
     */
    val memberDefNames: Map<String, String> = emptyMap()
)

/** 专家团成员的实时运转状态（横幅人员状态表用）。 */
enum class TeamMemberStatus {
    /** 有子代理会话正在运行（Loading/Streaming）。 */
    WORKING,

    /** 有子代理会话且已结束（本轮已完成）。 */
    DONE,

    /** 尚未派活。 */
    IDLE
}

/** 横幅里单个成员的实时状态行。 */
data class TeamMemberRuntimeUi(
    /** 成员显示名（与横幅、侧栏同源）。 */
    val name: String,
    val status: TeamMemberStatus,
    /** 正在干的活（子代理会话标题）；未派活为 null。 */
    val activity: String?
)

/**
 * 专家团横幅的实时运转快照：团 + 各成员状态。
 * 与会话内容正交——会话是过程流水，这里是人员状态表。
 */
data class TeamRuntimeUi(
    val team: TeamBannerUi,
    val members: List<TeamMemberRuntimeUi>
) {
    /** 正在干活的成员数。 */
    val workingCount: Int get() = members.count { it.status == TeamMemberStatus.WORKING }

    /** 已完成（本轮有产出且已结束）的成员数。 */
    val doneCount: Int get() = members.count { it.status == TeamMemberStatus.DONE }
}
