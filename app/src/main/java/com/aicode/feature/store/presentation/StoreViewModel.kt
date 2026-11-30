package com.aicode.feature.store.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aicode.R
import com.aicode.core.util.FileLogger
import com.aicode.core.util.containsCjk
import com.aicode.feature.agent.domain.mcp.McpConfigRepository
import com.aicode.feature.agent.domain.skill.SkillRepository
import com.aicode.feature.settings.data.repository.LanguageSettingsRepository
import com.aicode.feature.store.data.HttpStatusException
import com.aicode.feature.store.data.StoreApiClient
import com.aicode.feature.store.data.StoreCatalogCache
import com.aicode.feature.store.data.StoreItem
import com.aicode.feature.store.data.StoreOrigin
import com.aicode.feature.store.data.StoreSourceFilter
import com.aicode.feature.store.data.StoreSource
import com.aicode.feature.store.data.StoreSourceConfig
import com.aicode.feature.store.data.CmSkill
import com.aicode.feature.store.data.CmSkillsResponse
import com.aicode.feature.store.data.StoreKind
import com.aicode.feature.store.data.EngineTarget
import com.aicode.feature.store.data.PluginStoreItem
import com.aicode.feature.store.data.TeamStoreItem
import com.aicode.feature.store.data.StoreTranslation
import com.aicode.feature.store.data.StoreTranslationService
import com.aicode.feature.store.data.StoreTranslationStore
import com.aicode.feature.store.data.nextCursorOrNull
import com.aicode.feature.store.data.localizedAgainst
import com.aicode.feature.store.data.storeTranslationKey
import com.aicode.feature.store.data.storeTranslationSourceHash
import com.aicode.feature.store.data.toStoreItem
import com.aicode.feature.store.domain.ScanResult
import com.aicode.feature.store.domain.EnginePluginInstaller
import com.aicode.feature.store.domain.StoreInstallScanner
import com.aicode.feature.store.domain.EngineTargetInstaller
import com.aicode.feature.store.domain.StoreInstaller
import com.aicode.feature.store.domain.SkillInstallPlan
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 扫描命中后挂起的安装：携带完成安装所需的全部数据，确认后无需重新下载。
 * [key] 用于安装中状态与扫描结论缓存，[title] 展示在确认弹窗。
 */
sealed class PendingScanGate {
    abstract val scan: ScanResult
    abstract val key: String
    abstract val title: String

    /** 安装目标引擎：null = 内置引擎；非 null = 外部引擎官方目录。 */
    abstract val target: EngineTarget?

    /** [target] 为 null 表示内置引擎安装；非 null 表示装到对应外部引擎官方目录。 */
    data class Skill(
        val plan: SkillInstallPlan,
        override val target: EngineTarget? = null
    ) : PendingScanGate() {
        override val scan: ScanResult get() = plan.scan
        override val key: String get() = plan.item.id
        override val title: String get() = plan.item.name
    }

    data class Mcp(
        val item: StoreItem,
        override val scan: ScanResult,
        override val target: EngineTarget? = null
    ) : PendingScanGate() {
        override val key: String get() = item.id
        override val title: String get() = item.name
    }

    data class Team(
        val plan: TeamInstallPlan,
        override val target: EngineTarget? = null
    ) : PendingScanGate() {
        override val scan: ScanResult get() = plan.scan
        override val key: String get() = plan.item.fileName
        override val title: String get() = plan.item.name
    }
}

/**
 * 专家团安装计划：内容已就绪、扫描已出结论，确认后直接写盘。
 * [agents] 为（目标文件名，正文）；builtin = 成员名，online = 清洗后的定义名。
 */
data class TeamInstallPlan(
    val item: TeamStoreItem,
    val scan: ScanResult,
    val teamText: String,
    val agents: List<Pair<String, String>>
)

/** 商店页 UI 状态。 */
data class StoreUiState(
    val tab: StoreKind = StoreKind.SKILL,
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val error: String? = null,
    /** 当前列表（浏览模式）；搜索时替换为搜索结果。 */
    val items: List<StoreItem> = emptyList(),
    val query: String = "",
    val searching: Boolean = false,
    /** 是否还有下一页（技能=分页 / MCP=cursor）。 */
    val hasMore: Boolean = false,
    /** 已安装条目 id 集合（技能=名称小写；MCP=配置名）。 */
    val installedIds: Set<String> = emptySet(),
    /** 正在安装的条目 id；null 表示空闲。 */
    val installingId: String? = null,
    /** 一次性提示消息（UI 消费后调 [consumeMessage]）。 */
    val message: String? = null,
    /** 条目 key（[storeTranslationKey]）→ 中文翻译（界面上双语展示用；仅在中文界面下生成）。 */
    val translations: Map<String, StoreTranslation> = emptyMap(),
    /** 正在后台翻译（列表顶部显示提示行）。 */
    val translating: Boolean = false,
    /** 翻译失败（默认模型不可用/返回异常）：提示行带重试入口，避免静默回退英文。 */
    val translationFailed: Boolean = false,
    /** 内置专家团（团队包）列表（EXPERT tab）。 */
    val teams: List<TeamStoreItem> = emptyList(),
    /** 扫描命中后挂起的安装（非空时展示确认 / 警示弹窗）；确认或取消后置回 null。 */
    val pendingScan: PendingScanGate? = null,
    /** 条目 key → 最近一次安装前安全扫描结论（详情弹层「安全扫描」区块展示）。 */
    val lastScans: Map<String, ScanResult> = emptyMap(),
    /** 引擎插件列表（PLUGIN tab）。 */
    val plugins: List<PluginStoreItem> = emptyList(),
    /** 来源筛选：全部/官方/社区（技能与插件 tab）。 */
    val sourceFilter: StoreSourceFilter = StoreSourceFilter.ALL,
    /** 插件引擎筛选：null = 全部。 */
    val pluginEngineFilter: EngineTarget? = null,
    /** 插件已安装的引擎组合（key = 插件 id，value = 已装的引擎集合）。 */
    val installedPluginEngines: Map<String, Set<EngineTarget>> = emptyMap(),
    /** MCP 条目在外置引擎的已装组合（key = 条目 id，value = 已装的引擎集合；内置已装看 [installedIds]）。 */
    val installedMcpEngines: Map<String, Set<EngineTarget>> = emptyMap()
)

/**
 * 在线商店：技能（claudemarket.ai）与 MCP 服务器（官方 Registry）浏览 / 搜索 / 安装。
 *
 * 安装走 [StoreInstaller]（安装 ≠ 启用，默认禁用到用户显式启用）；已装状态与本地
 * 技能/ MCP 配置实时对齐（每次列表加载与安装完成后刷新）。
 */
@HiltViewModel
class StoreViewModel @Inject constructor(
    private val api: StoreApiClient,
    private val installer: StoreInstaller,
    private val skillRepository: SkillRepository,
    private val mcpConfig: McpConfigRepository,
    private val translationService: StoreTranslationService,
    private val translationStore: StoreTranslationStore,
    private val catalogCache: StoreCatalogCache,
    private val scanner: StoreInstallScanner,
    private val languageSettings: LanguageSettingsRepository,
    private val fileAccess: com.aicode.feature.workspace.domain.FileAccessProvider,
    private val sourceConfig: StoreSourceConfig,
    private val pluginInstaller: EnginePluginInstaller,
    private val engineInstaller: EngineTargetInstaller,
    baseClient: okhttp3.OkHttpClient,
    @param:ApplicationContext private val context: android.content.Context
) : ViewModel() {

    /** 商店在线源专用客户端（市场目录/在线专家团安装）：带超时，失败静默。 */
    private val storeClient: okhttp3.OkHttpClient = baseClient.newBuilder()
        .readTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
        .callTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    private companion object {
        const val PAGE_SIZE = 20
        const val MCP_PAGE_SIZE = 50
        const val MCP_SEARCH_LIMIT = 50
        const val TAG = "StoreViewModel"
        /** 在线专家团市场（wshobson/agents，MIT）：经 gh-proxy 镜像访问。 */
        const val GH_PROXY = "https://gh-proxy.com/"
        const val MARKET_URL = GH_PROXY + "https://raw.githubusercontent.com/wshobson/agents/main/.claude-plugin/marketplace.json"

        /** 引擎官方插件市场（结构化 marketplace.json，与 wshobson 同格式）。 */
        const val OFFICIAL_CLAUDE_MARKET_URL =
            GH_PROXY + "https://raw.githubusercontent.com/anthropics/claude-plugins-official/main/.claude-plugin/marketplace.json"
        const val OFFICIAL_CODEX_MARKET_URL =
            GH_PROXY + "https://raw.githubusercontent.com/openai/plugins/main/.agents/plugins/marketplace.json"
        const val PLUGIN_API_BASE = GH_PROXY + "https://api.github.com/repos/wshobson/agents/contents/"

        /** DSH 开放市场（DeepSeek/dsh 生态社区索引，官方 index.json 格式）。 */
        const val DSHOPEN_INDEX_URL = "https://dshopen.org/index.json"
    }

    private val _state = MutableStateFlow(StoreUiState())
    val state: StateFlow<StoreUiState> = _state.asStateFlow()

    private var page = 1
    private var mcpCursor: String? = null

    /** MCP 首页之后是否已翻页：后台刷新仅在本值为 false 时替换列表，避免覆盖用户已加载的页。 */
    private var mcpAdvanced = false

    /** 翻译任务：单 Job 串行，列表重新加载时取消旧任务重开（见 [kickTranslation]）。 */
    private var translationJob: Job? = null

    /** 已配置的商店源（含启用状态）；UI 用于展示来源与设置页。 */
    val sources: StateFlow<List<StoreSource>> = sourceConfig.sources

    init {
        viewModelScope.launch { sourceConfig.load() }
        loadTab(StoreKind.SKILL)
        // 输入即搜：MCP 走服务端搜索（Registry search 参数），输入停顿 400ms 自动搜索，
        // 免去「必须点放大镜/回车」才搜；技能/专家/插件由搜索框显式触发 + 客户端实时过滤。
        viewModelScope.launch {
            _state
                .map { it.query to it.tab }
                .distinctUntilChanged()
                .collectLatest { (query, tab) ->
                    if (tab == StoreKind.MCP && query.isNotBlank()) {
                        delay(400)
                        search(fromSubmit = false)
                    }
                }
        }
    }

    fun setTab(tab: StoreKind) {
        if (_state.value.tab == tab) return
        _state.value = StoreUiState(tab = tab)   // 重置列表与搜索
        loadTab(tab)
    }

    /** 来源筛选（官方/社区/全部）：纯展示过滤，不触发重新拉取。 */
    fun setSourceFilter(filter: StoreSourceFilter) {
        _state.update { it.copy(sourceFilter = filter) }
    }

    fun updateQuery(query: String) {
        _state.update { it.copy(query = query) }
    }

    /**
     * 执行搜索：技能走 claudemarket 全库搜索，MCP 走官方 Registry 的 search 参数（服务端筛选）。
     * [fromSubmit]：true = 搜索框放大镜/回车显式触发（短词给提示），false = 输入停顿自动触发（静默）。
     */
    fun search(fromSubmit: Boolean = true) {
        val q = _state.value.query.trim()
        if (q.isBlank()) {
            // 清空搜索回到浏览
            page = 1
            loadTab(_state.value.tab)
            return
        }
        when (_state.value.tab) {
            StoreKind.MCP -> {
                // 官方 Registry 要求 search 至少 3 个字符（少于会回 422 Unprocessable）。
                // 短词不发请求、列表保持浏览态不变；显式提交时给提示，输入过程自动触发静默。
                if (q.length < 3) {
                    _state.update { it.copy(searching = false, error = null) }
                    if (fromSubmit) {
                        _state.update { it.copy(message = context.getString(R.string.store_error_mcp_search_too_short)) }
                    }
                    return
                }
                searchMcp(q)
                return
            }
            // 专家团 / 插件：无服务端搜索 API，客户端在 UI 层对已加载列表按 q 过滤；
            // query 非空时保持浏览列表不变（过滤由 TeamsList/PluginList 实时执行），
            // 这里不触发网络请求，仅清掉一次性的 loading 状态。
            StoreKind.EXPERT, StoreKind.PLUGIN -> {
                _state.update { it.copy(searching = false, error = null) }
                return
            }
            StoreKind.SKILL -> Unit
        }
        viewModelScope.launch {
            _state.update { it.copy(searching = true, error = null, loading = true) }
            val result = api.search(q)
            result.fold(
                onSuccess = { resp ->
                    val skills = resp.results.filter { it.type == "skill" }.map {
                        StoreItem(
                            id = it.url.substringAfterLast('/'),
                            kind = StoreKind.SKILL,
                            name = it.name,
                            description = it.description,
                            category = it.category,
                            popularity = it.popularity,
                            detailUrl = it.url
                        )
                    }
                    if (skills.isEmpty()) {
                        // 搜索无匹配：保留浏览列表不被清空（用户「一搜列表就没了」的痛点），
                        // 用一次性提示说明明确原因：claudemarket 是英文市场，中文词通常搜不到。
                        _state.update { it.copy(loading = false, searching = false, error = null) }
                        if (fromSubmit) {
                            _state.update { it.copy(message = context.getString(R.string.store_error_search_no_result)) }
                        }
                        return@fold
                    }
                    _state.update { it.copy(items = skills, loading = false, searching = false, hasMore = false) }
                    refreshInstalled()
                    kickTranslation()
                },
                onFailure = { e ->
                    _state.update {
                        it.copy(loading = false, searching = false, error = e.storeErrorMessage(R.string.store_error_search))
                    }
                }
            )
        }
    }

    fun loadMore() {
        val s = _state.value
        if (s.loading || s.loadingMore || !s.hasMore || s.searching) return
        when (s.tab) {
            StoreKind.SKILL -> loadSkills(nextPage = true)
            StoreKind.MCP -> loadMcp(next = true)
            StoreKind.EXPERT -> Unit
            StoreKind.PLUGIN -> Unit
        }
    }

    private fun loadTab(tab: StoreKind) {
        when (tab) {
            StoreKind.SKILL -> loadSkills(nextPage = false)
            StoreKind.MCP -> loadMcp(next = false)
            StoreKind.EXPERT -> loadTeams()
            StoreKind.PLUGIN -> loadPlugins()
        }
    }

    private fun loadSkills(nextPage: Boolean) {
        viewModelScope.launch {
            if (nextPage) {
                _state.update { it.copy(loadingMore = true) }
                val target = page + 1
                // 翻页继续走默认源（缓存结构仍按单源 DTO 存），聚合只作用于首页
                api.listSkills(page = target, limit = PAGE_SIZE).fold(
                    onSuccess = { resp ->
                        if (_state.value.tab != StoreKind.SKILL) return@fold
                        page = target
                        val incoming = resp.results.map { it.toStoreItem() }
                        _state.update {
                            it.copy(
                                items = it.items + incoming,
                                loading = false,
                                loadingMore = false,
                                hasMore = incoming.size >= PAGE_SIZE
                            )
                        }
                        refreshInstalled()
                        kickTranslation()
                    },
                    onFailure = { e ->
                        if (_state.value.tab != StoreKind.SKILL) return@fold
                        _state.update {
                            it.copy(loading = false, loadingMore = false, error = e.storeErrorMessage(R.string.store_error_load))
                        }
                    }
                )
                return@launch
            }
            // 首页：目录缓存秒出，网络后台刷新替换（stale-while-revalidate）
            page = 1
            val cached = catalogCache.readSkills()
            if (cached != null) {
                val items = cached.results.map { it.toStoreItem() }
                _state.update {
                    it.copy(items = items, loading = false, error = null, searching = false, hasMore = items.size >= PAGE_SIZE)
                }
                refreshInstalled()
                kickTranslation()
            } else {
                _state.update { it.copy(loading = true, error = null, searching = false) }
            }
            val fresh = fetchSkillsAggregated(PAGE_SIZE)
            if (fresh.skills.isNotEmpty()) {
                catalogCache.saveSkills(
                    CmSkillsResponse(count = fresh.skills.size, total = fresh.skills.size, results = fresh.skills)
                )
                // 守卫：切 tab / 已翻页 / 搜索中（搜索结果不能被浏览列表冲掉）
                if (_state.value.tab != StoreKind.SKILL || page != 1 ||
                    _state.value.searching || _state.value.query.isNotBlank()) return@launch
                val incoming = fresh.skills.map { it.toStoreItem().withSource(it.source) }
                _state.update {
                    it.copy(items = incoming, loading = false, loadingMore = false, hasMore = false)
                }
                refreshInstalled()
                kickTranslation()
            } else if (_state.value.items.isEmpty()) {
                _state.update {
                    it.copy(
                        loading = false,
                        loadingMore = false,
                        // 用聚合里带回的真实原因：以前这里恒报「请检查网络」，
                        // 而实际原因常常是上游的限流/安全校验，用户会被引去查网络。
                        error = fresh.failure?.storeErrorMessage(R.string.store_error_load)
                            ?: context.getString(R.string.store_error_load)
                    )
                }
            } else {
                _state.update { it.copy(loading = false, loadingMore = false) }
            }
        }
    }

    /**
     * 多源聚合拉取技能：所有启用源并发请求各自首页，同 slug 高优先级源胜出，
     * 单源失败静默降级为仅其它源的结果；全部失败返回空列表。
     * 结果保留为 [CmSkill]（缓存序列化需要），来源信息写入其 source 字段供展示层转换。
     */
    /** 多源聚合的结果：条目本身，外加「全部失败时」的失败原因。 */
    private data class SkillsAggregate(
        val skills: List<CmSkill>,
        val failure: Throwable?
    )

    private suspend fun fetchSkillsAggregated(limit: Int): SkillsAggregate = coroutineScope {
        val srcs = sourceConfig.enabledSources()
        if (srcs.isEmpty()) return@coroutineScope SkillsAggregate(emptyList(), null)
        val deferred = srcs.map { src ->
            async {
                if (src.id == "mcp-registry") return@async null
                if (src.official && src.engine != null) {
                    // 引擎官方 GitHub 目录型技能源：列出技能目录，逐个读 SKILL.md 简介
                    val skills = fetchOfficialGithubSkills(src)
                    return@async Triple(src, skills.getOrNull(), skills.exceptionOrNull())
                }
                val result = api.listSkills(
                    page = 1,
                    limit = limit,
                    baseUrl = src.baseUrl.takeIf { src.id != "claudemarket" }
                )
                val skills = result.getOrNull()?.results?.map { r ->
                    // 来源信息借用 CmSkill.source 字段传递（原值仅作上游出处，展示层不依赖）
                    r.copy(source = src.id)
                }
                Triple(src, skills, result.exceptionOrNull())
            }
        }
        val all = deferred.awaitAll().filterNotNull()
        val pairs = all.mapNotNull { (src, skills, _) -> skills?.let { src to it } }
        // 全部失败时保留一个原因：界面据此区分「被安全校验拦截」和「网络真的不通」。
        // 只取第一个失败样本即可，多源同时失败时提示不需要罗列每个源。
        val failure = all.firstNotNullOfOrNull { it.third }
        if (pairs.isEmpty()) return@coroutineScope SkillsAggregate(emptyList(), failure)
        // 高优先级源先入，同 slug 保留先见者
        val bySlug = LinkedHashMap<String, CmSkill>()
        for ((_, skills) in pairs.sortedByDescending { it.first.priority }) {
            for (s in skills) bySlug.putIfAbsent(s.slug, s)
        }
        SkillsAggregate(bySlug.values.toList(), null)
    }

    /** 按源 id 回填来源展示字段与渠道性质；内置/未知源回原样。 */
    private fun StoreItem.withSource(sourceId: String): StoreItem {
        val src = sourceConfig.sources.value.firstOrNull { it.id == sourceId } ?: return this
        return copy(
            sourceId = src.id,
            sourceName = src.name,
            sourceTrusted = src.trusted,
            origin = when {
                src.official -> StoreOrigin.OFFICIAL
                src.builtIn -> StoreOrigin.COMMUNITY
                else -> StoreOrigin.CUSTOM
            },
            engineOrigin = src.engine
        )
    }

    /**
     * 引擎官方 GitHub 目录型技能源（anthropics/skills、openai/skills）：
     * 目录 API 列技能 → 逐个顺序读 SKILL.md 取 frontmatter 简介（不并发，避免限流）。
     */
    private suspend fun fetchOfficialGithubSkills(src: StoreSource): Result<List<CmSkill>> = runCatching {
        val m = Regex("https://github\\.com/([^/]+)/([^/]+)").find(src.baseUrl)
            ?: throw IllegalStateException("官方源地址不合法：${src.baseUrl}")
        val owner = m.groupValues[1]
        val repo = m.groupValues[2].removeSuffix(".git")
        // 技能目录约定在仓库 skills/ 子目录下；无该目录时回退仓库根。
        val dirs = api.listGithubSkillDirs(owner, repo, ref = "main", path = "skills")
            .recoverCatching { api.listGithubSkillDirs(owner, repo, ref = "main", path = "").getOrThrow() }
            .getOrThrow()
        dirs.filter { it.type == "dir" }.map { dir ->
            val raw = api.fetchText(
                "https://raw.githubusercontent.com/$owner/$repo/main/${dir.path}/SKILL.md",
                maxBytes = 256 shl 10
            ).getOrNull()
            CmSkill(
                slug = dir.name,
                name = dir.name,
                description = raw?.let(::skillMarkdownDescription).orEmpty(),
                category = "官方技能",
                source = src.id,
                author = src.name,
                repoUrl = "https://github.com/$owner/$repo/tree/main/${dir.path}"
            )
        }
    }

    /** 解析 SKILL.md YAML frontmatter 的 description（单行或折叠多行块，截 300 字）。 */
    private fun skillMarkdownDescription(md: String): String? {
        if (!md.startsWith("---")) return null
        val end = md.indexOf("\n---", 3)
        if (end < 0) return null
        val lines = md.substring(3, end).lines()
        val idx = lines.indexOfFirst { it.startsWith("description:") }
        if (idx < 0) return null
        val first = lines[idx].removePrefix("description:").trim().trim('"', '\'')
        val sb = StringBuilder(first)
        for (line in lines.subList(idx + 1, lines.size)) {
            val t = line.trim()
            if (t.isBlank()) break
            if (t.contains(": ") && !t.startsWith("-") && !t.startsWith(">")) break
            sb.append(' ').append(t.removePrefix("-").removePrefix(">").trim())
        }
        val text = sb.toString().trim()
        return text.takeIf { it.isNotBlank() }?.take(300)
    }

    fun toggleSource(id: String, enabled: Boolean) {
        viewModelScope.launch { sourceConfig.setEnabled(id, enabled) }
    }

    fun removeSource(id: String) {
        viewModelScope.launch { sourceConfig.remove(id) }
    }

    fun addSource(source: StoreSource) {
        viewModelScope.launch { sourceConfig.add(source) }
    }

    /** MCP Registry 服务端搜索（只取一页，不接翻页）。 */
    private fun searchMcp(q: String) {
        viewModelScope.launch {
            _state.update { it.copy(searching = true, error = null, loading = true) }
            api.listMcpServers(limit = MCP_SEARCH_LIMIT, search = q).fold(
                onSuccess = { resp ->
                    if (_state.value.tab != StoreKind.MCP) return@fold
                    val items = resp.servers.map { it.server.toStoreItem() }.distinctBy { it.id }
                    mcpCursor = null
                    mcpAdvanced = true
                    _state.update {
                        it.copy(items = items, loading = false, searching = false, hasMore = false)
                    }
                    refreshInstalled()
                    kickTranslation()
                },
                onFailure = { e ->
                    if (_state.value.tab != StoreKind.MCP) return@fold
                    _state.update {
                        it.copy(loading = false, searching = false, error = e.storeErrorMessage(R.string.store_error_search))
                    }
                }
            )
        }
    }

    private fun loadMcp(next: Boolean) {
        viewModelScope.launch {
            if (next) {
                _state.update { it.copy(loadingMore = true) }
                mcpAdvanced = true
                api.listMcpServers(cursor = mcpCursor, limit = MCP_PAGE_SIZE).fold(
                    onSuccess = { resp ->
                        if (_state.value.tab != StoreKind.MCP) return@fold
                        mcpCursor = resp.nextCursorOrNull()
                        val incoming = resp.servers.map { it.server.toStoreItem() }
                        // 去重：MCP Registry 可能返回重复 name，导致 LazyColumn key 冲突
                        val dedupedIncoming = incoming.distinctBy { it.id }
                        _state.update {
                            it.copy(
                                items = (it.items + dedupedIncoming).distinctBy { item -> item.id },
                                loading = false,
                                loadingMore = false,
                                hasMore = mcpCursor != null
                            )
                        }
                        refreshInstalled()
                        kickTranslation()
                    },
                    onFailure = { e ->
                        if (_state.value.tab != StoreKind.MCP) return@fold
                        // 翻页失败回置守卫：仍在飞的首页刷新结果不应被丢弃
                        mcpAdvanced = false
                        _state.update {
                            it.copy(loading = false, loadingMore = false, error = e.storeErrorMessage(R.string.store_error_load))
                        }
                    }
                )
                return@launch
            }
            // 首页：目录缓存秒出，网络后台刷新替换（stale-while-revalidate）
            mcpCursor = null
            mcpAdvanced = false
            val cached = catalogCache.readMcp()
            if (cached != null) {
                mcpCursor = cached.nextCursorOrNull()
                val items = cached.servers.map { it.server.toStoreItem() }.distinctBy { it.id }
                _state.update {
                    it.copy(items = items, loading = false, error = null, searching = false, hasMore = mcpCursor != null)
                }
                refreshInstalled()
                kickTranslation()
            } else {
                _state.update { it.copy(loading = true, error = null, searching = false) }
            }
            api.listMcpServers(cursor = null, limit = MCP_PAGE_SIZE).fold(
                onSuccess = { resp ->
                    catalogCache.saveMcp(resp)
                    // 守卫：切 tab / 已翻页 / 搜索中（搜索结果不能被浏览列表冲掉）
                    if (_state.value.tab != StoreKind.MCP || mcpAdvanced ||
                        _state.value.searching || _state.value.query.isNotBlank()) return@fold
                    mcpCursor = resp.nextCursorOrNull()
                    val incoming = resp.servers.map { it.server.toStoreItem() }
                    val dedupedIncoming = incoming.distinctBy { it.id }
                    _state.update {
                        it.copy(items = dedupedIncoming, loading = false, loadingMore = false, hasMore = mcpCursor != null)
                    }
                    refreshInstalled()
                    kickTranslation()
                },
                onFailure = { e ->
                    if (_state.value.tab != StoreKind.MCP) return@fold
                    _state.update {
                        if (it.items.isEmpty()) {
                            it.copy(loading = false, loadingMore = false, error = e.storeErrorMessage(R.string.store_error_load))
                        } else {
                            it.copy(loading = false, loadingMore = false)
                        }
                    }
                }
            )
        }
    }

    /** 安装当前 tab 的条目：[target] 为 null 装到内置引擎，非 null 装到对应外部引擎官方目录。 */
    fun install(item: StoreItem, target: EngineTarget? = null) {
        if (_state.value.installingId != null || _state.value.pendingScan != null) return
        if (target != null) {
            val reason = engineInstaller.unsupportedReason(item, target)
            if (reason != null) {
                _state.update { it.copy(message = reason) }
                return
            }
        }
        viewModelScope.launch {
            _state.update { it.copy(installingId = item.id) }
            try {
                when (item.kind) {
                    StoreKind.SKILL -> {
                        val plan = installer.planSkillInstall(item)
                        recordScan(plan.item.id, plan.scan)
                        resolveGate(PendingScanGate.Skill(plan, target)) {
                            if (target == null) {
                                val installed = installer.commitSkillInstall(plan)
                                linkTranslation(item.storeTranslationKey(), "SKILL:${installed.lowercase()}")
                                "已安装技能「$installed」（默认未启用，可在技能页开启）"
                            } else {
                                val installed = engineInstaller.installSkill(plan)
                                "已安装技能「$installed」（~/.claude/skills/$installed，各引擎经桥工具可用）"
                            }
                        }
                    }
                    StoreKind.MCP -> {
                        val scan = installer.scanMcp(item)
                        recordScan(item.id, scan)
                        resolveGate(PendingScanGate.Mcp(item, scan, target)) {
                            if (target == null) {
                                val name = installer.installMcp(item)
                                linkTranslation(item.storeTranslationKey(), "MCP:$name")
                                "已添加 MCP 服务器「$name」（默认未启用，可在 MCP 页开启）"
                            } else {
                                val name = engineInstaller.installMcp(item, target)
                                "已添加 MCP 服务器「$name」到 ${target.label} 配置"
                            }
                        }
                    }
                    StoreKind.EXPERT -> {
                        FileLogger.w(TAG, "install() 收到专家条目，已忽略")
                        _state.update { it.copy(installingId = null, message = "专家请在内置专家页安装") }
                    }
                    StoreKind.PLUGIN -> {
                        FileLogger.w(TAG, "install() 收到插件条目，已忽略")
                        _state.update { it.copy(installingId = null, message = "插件请在内置插件页按引擎安装") }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(installingId = null, message = e.message ?: "安装失败") }
            }
        }
    }

    /** PASS 直接装（用户无感）；WARN/BLOCK 挂起等待用户确认（[onConfirm] 在确认后执行）。 */
    private suspend fun resolveGate(gate: PendingScanGate, onConfirm: suspend () -> String) {
        if (gate.scan is ScanResult.Pass) {
            _state.update { it.copy(installingId = null, message = onConfirm()) }
            refreshInstalled()
        } else {
            _state.update { it.copy(installingId = null, pendingScan = gate) }
        }
    }

    /** 用户在扫描弹窗确认「继续安装」：从挂起态取回数据直接落盘（不重新下载）。 */
    fun confirmPendingScan() {
        val gate = _state.value.pendingScan ?: return
        _state.update { it.copy(pendingScan = null, installingId = gate.key) }
        viewModelScope.launch {
            try {
                var teamInstalled = false
                val msg = when (gate) {
                    is PendingScanGate.Skill -> {
                        if (gate.target == null) {
                            val installed = installer.commitSkillInstall(gate.plan)
                            linkTranslation(gate.plan.item.storeTranslationKey(), "SKILL:${installed.lowercase()}")
                            "已安装技能「$installed」（默认未启用，可在技能页开启）"
                        } else {
                            val installed = engineInstaller.installSkill(gate.plan)
                            "已安装技能「$installed」（~/.claude/skills/$installed，各引擎经桥工具可用）"
                        }
                    }
                    is PendingScanGate.Mcp -> {
                        if (gate.target == null) {
                            val name = installer.installMcp(gate.item)
                            linkTranslation(gate.item.storeTranslationKey(), "MCP:$name")
                            "已添加 MCP 服务器「$name」（默认未启用，可在 MCP 页开启）"
                        } else {
                            val name = engineInstaller.installMcp(gate.item, gate.target)
                            "已添加 MCP 服务器「$name」到 ${gate.target.label} 配置"
                        }
                    }
                    is PendingScanGate.Team -> {
                        if (gate.target == null) {
                            teamInstalled = withContext(Dispatchers.IO) { commitTeam(gate.plan) }
                            if (teamInstalled) {
                                context.getString(R.string.store_expert_installed_toast, gate.plan.item.name)
                            } else {
                                context.getString(R.string.store_expert_install_failed)
                            }
                        } else {
                            engineInstaller.installTeam(gate.plan.item.name, gate.plan.agents)
                            teamInstalled = true
                            "已安装专家团「${gate.plan.item.name}」到 ${gate.target.label}（~/.claude/agents）"
                        }
                    }
                }
                _state.update { s ->
                    s.copy(
                        installingId = null,
                        message = msg,
                        teams = if (gate is PendingScanGate.Team && teamInstalled) {
                            s.teams.map {
                                if (it.fileName == gate.plan.item.fileName) it.copy(installed = true) else it
                            }
                        } else {
                            s.teams
                        }
                    )
                }
                refreshInstalled()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(installingId = null, message = e.message ?: "安装失败") }
            }
        }
    }

    /** 用户在扫描弹窗取消：丢弃挂起的安装（已下载内容一并丢弃，下次安装重新走完整流程）。 */
    fun dismissPendingScan() {
        _state.update { it.copy(pendingScan = null) }
    }

    private fun recordScan(key: String, scan: ScanResult) {
        _state.update { it.copy(lastScans = it.lastScans + (key to scan)) }
    }

    fun consumeMessage() {
        _state.update { it.copy(message = null) }
    }

    /** 加载专家团：内置团队（本地 assets）与上次在线市场缓存立即展示，在线市场后台刷新替换。 */
    fun loadTeams() {
        viewModelScope.launch {
            val builtin = withContext(Dispatchers.IO) { parseBuiltinTeams() }
            // 上次在线市场缓存立即合并；安装状态以本地现状为准（缓存可能是安装前存的）
            val cachedOnline = catalogCache.readOnlineTeams().orEmpty().map { team ->
                team.copy(installed = runCatching {
                    val path = if (team.online) "~/.aicode/teams/${team.name}.md" else "~/.aicode/teams/${team.fileName}"
                    fileAccess.exists(path)
                }.getOrDefault(false))
            }
            _state.update { it.copy(teams = builtin + cachedOnline) }
            // 专家团条目一并进翻译管线（用户反馈：专家团名称/描述此前不翻译）
            kickTranslation()
            // 在线市场刷新：失败或空结果保持缓存展示（上游字段漂移时 0 条不是真实状态），成功才替换
            val online = withContext(Dispatchers.IO) { fetchOnlineTeams() }
            if (_state.value.tab != StoreKind.EXPERT) return@launch
            if (!online.isNullOrEmpty()) {
                catalogCache.saveOnlineTeams(online)
                _state.update { it.copy(teams = builtin + online) }
                kickTranslation()
            }
        }
    }

    /**
     * 加载引擎插件：内置清单（assets/plugin_catalog.json）立即展示，随后按各引擎 `plugin list`
     * 回填已安装状态。已安装判定调引擎自己的 CLI，不读其插件目录。
     */
    fun loadPlugins() {
        viewModelScope.launch {
            val builtin = withContext(Dispatchers.IO) { parsePluginCatalog() }
            _state.update { it.copy(plugins = builtin) }
            kickTranslation()

            // 引擎官方插件市场（anthropics/claude-plugins-official、openai/plugins）：
            // 与内置清单合并展示，同 id 内置优先；拉取失败保持内置清单。
            val official = withContext(Dispatchers.IO) { fetchOfficialMarketplacePlugins() }
            if (official.isNotEmpty()) {
                _state.update { s ->
                    val merged = official.filter { o -> s.plugins.none { it.id == o.id } } + s.plugins
                    s.copy(plugins = merged.sortedBy { it.name.lowercase() })
                }
            }

            // DSH 开放市场（dshopen，DeepSeek/dsh 生态社区索引）：同 id 去重，失败不干扰已有清单
            val dshOpen = withContext(Dispatchers.IO) { fetchDshOpenPlugins() }
            if (dshOpen.isNotEmpty()) {
                _state.update { s ->
                    val merged = dshOpen.filter { o -> s.plugins.none { it.id == o.id } } + s.plugins
                    s.copy(plugins = merged.sortedBy { it.name.lowercase() })
                }
            }

            val installedByEngine = withContext(Dispatchers.IO) {
                EngineTarget.entries.associateWith { target ->
                    runCatching { pluginInstaller.listInstalled(target) }.getOrDefault(emptySet())
                }
            }
            if (_state.value.tab != StoreKind.PLUGIN) return@launch
            _state.update { s ->
                s.copy(
                    installedPluginEngines = s.plugins.associate { item ->
                        item.id to item.engines.filter { target ->
                            installedByEngine[target].orEmpty().any { it.contains(item.name) }
                        }.toSet()
                    }
                )
            }
        }
    }

    fun setPluginEngineFilter(target: EngineTarget?) {
        _state.update { it.copy(pluginEngineFilter = target) }
    }

    /** 安装插件到指定引擎：命令失败时把引擎输出带回 UI，不静默失败。 */
    fun installPlugin(item: PluginStoreItem, target: EngineTarget) {
        if (_state.value.installingId != null) return
        viewModelScope.launch {
            _state.update { it.copy(installingId = item.id, error = null) }
            runCatching { pluginInstaller.install(item, target) }.fold(
                onSuccess = {
                    _state.update { s ->
                        s.copy(
                            installingId = null,
                            installedPluginEngines = s.installedPluginEngines.toMutableMap().apply {
                                put(item.id, get(item.id).orEmpty() + target)
                            }
                        )
                    }
                },
                onFailure = { e ->
                    _state.update { it.copy(installingId = null, error = e.message ?: "安装失败") }
                }
            )
        }
    }

    fun uninstallPlugin(item: PluginStoreItem, target: EngineTarget) {
        viewModelScope.launch {
            _state.update { it.copy(installingId = item.id, error = null) }
            runCatching { pluginInstaller.uninstall(item, target) }.fold(
                onSuccess = {
                    _state.update { s ->
                        s.copy(
                            installingId = null,
                            installedPluginEngines = s.installedPluginEngines.toMutableMap().apply {
                                put(item.id, get(item.id).orEmpty() - target)
                            }
                        )
                    }
                },
                onFailure = { e ->
                    _state.update { it.copy(installingId = null, error = e.message ?: "卸载失败") }
                }
            )
        }
    }

    /**
     * 拉取引擎官方插件市场（Claude 官方 anthropics/claude-plugins-official、
     * Codex 官方 openai/plugins，均为 marketplace.json 结构化格式）：
     * 顺序拉取（限流约束），单边失败不影响另一边；条目带官方来源标记。
     */
    private fun fetchOfficialMarketplacePlugins(): List<PluginStoreItem> {
        val specs = listOf(
            Triple(
                OFFICIAL_CLAUDE_MARKET_URL,
                EngineTarget.CLAUDE_CODE,
                "anthropics/claude-plugins-official"
            ),
            Triple(OFFICIAL_CODEX_MARKET_URL, EngineTarget.CODEX, "openai/plugins")
        )
        val out = ArrayList<PluginStoreItem>()
        for ((url, engine, repo) in specs) {
            runCatching {
                val request = okhttp3.Request.Builder().url(url).build()
                storeClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) return@runCatching
                    val root = org.json.JSONObject(resp.body?.string().orEmpty())
                    val marketName = root.optString("name").takeIf { it.isNotBlank() } ?: repo.substringAfter('/')
                    val arr = root.optJSONArray("plugins") ?: return@runCatching
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val name = obj.optString("name").takeIf { it.isNotBlank() } ?: continue
                        out.add(
                            PluginStoreItem(
                                id = "$repo/$name",
                                name = name,
                                description = obj.optString("description"),
                                version = obj.optString("version"),
                                engines = listOf(engine),
                                installRef = "$name@$marketName",
                                marketplaceSource = repo,
                                marketplaceName = marketName,
                                origin = StoreOrigin.OFFICIAL,
                                engineOrigin = engine.cli
                            )
                        )
                    }
                }
            }.onFailure { e -> FileLogger.w(TAG, "官方插件市场拉取失败：$repo", e) }
        }
        return out
    }

    /**
     * DSH 开放市场（dshopen index.json）：dsh 生态社区插件索引，官方 index.json 格式。
     * installRef 直接用 npm 包名（dsh plugin add 转发 pnpm add 安装，无需 marketplace 步骤）。
     */
    private fun fetchDshOpenPlugins(): List<PluginStoreItem> {
        val out = ArrayList<PluginStoreItem>()
        runCatching {
            val request = okhttp3.Request.Builder().url(DSHOPEN_INDEX_URL).build()
            storeClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching
                val root = org.json.JSONObject(resp.body?.string().orEmpty())
                val arr = root.optJSONArray("plugins") ?: return@runCatching
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val name = obj.optString("name").takeIf { it.isNotBlank() } ?: continue
                    val titleObj = obj.optJSONObject("title")
                    val display = titleObj?.optString("zh")?.takeIf { it.isNotBlank() }
                        ?: titleObj?.optString("en")?.takeIf { it.isNotBlank() }
                        ?: name
                    val version = obj.optJSONArray("versions")?.optJSONObject(0)
                        ?.optString("version").orEmpty()
                    val labels = obj.optJSONObject("metadata")?.optJSONArray("labels")
                        ?.let { a -> (0 until a.length()).mapNotNull { idx -> if (a.isNull(idx)) null else a.optString(idx) } }
                        .orEmpty()
                    val desc = buildString {
                        append(obj.optString("description"))
                        if (labels.isNotEmpty()) {
                            if (isNotEmpty()) append("\n")
                            append(labels.joinToString(" · "))
                        }
                    }
                    out.add(
                        PluginStoreItem(
                            id = "dshopen/$name",
                            name = display,
                            description = desc,
                            version = version,
                            engines = listOf(EngineTarget.DEEPSEEK),
                            installRef = name,
                            marketplaceSource = null,
                            marketplaceName = null,
                            origin = StoreOrigin.COMMUNITY,
                            engineOrigin = "deepseek"
                        )
                    )
                }
            }
        }.onFailure { e -> FileLogger.w(TAG, "DSH 开放市场拉取失败", e) }
        return out
    }

    /** 一键装到全部适用引擎：逐个串行安装（限流约束），汇总结果到消息栏。 */
    fun installPluginToAll(item: PluginStoreItem) {
        if (_state.value.installingId != null) return
        if (item.engines.size < 2) return
        viewModelScope.launch {
            _state.update { it.copy(installingId = item.id, error = null) }
            val results = item.engines.map { target ->
                val ok = runCatching { pluginInstaller.install(item, target) }
                    .fold(onSuccess = { true }, onFailure = { false })
                target to ok
            }
            val okTargets = results.filter { it.second }.map { it.first.label }
            val failTargets = results.filterNot { it.second }.map { it.first.label }
            val installedSet = results.filter { it.second }.map { it.first }.toSet()
            _state.update { s ->
                s.copy(
                    installingId = null,
                    installedPluginEngines = s.installedPluginEngines.toMutableMap().apply {
                        put(item.id, get(item.id).orEmpty() + installedSet)
                    },
                    message = buildString {
                        append("装到全部完成：")
                        append(if (okTargets.isEmpty()) "无成功" else "成功 ${okTargets.joinToString("、")}")
                        if (failTargets.isNotEmpty()) append("；失败 ${failTargets.joinToString("、")}")
                    }
                )
            }
        }
    }

    /** 内置插件清单：assets/plugin_catalog.json（字段：id/name/description/engines/installRef/marketplace）。 */
    private fun parsePluginCatalog(): List<PluginStoreItem> = runCatching {
        val text = context.assets.open("plugin_catalog.json").bufferedReader().use { it.readText() }
        val arr = org.json.JSONObject(text).optJSONArray("plugins") ?: return@runCatching emptyList()
        val out = ArrayList<PluginStoreItem>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id").takeIf { it.isNotBlank() } ?: continue
            val engineNames = obj.optJSONArray("engines") ?: continue
            val engines = (0 until engineNames.length()).mapNotNull { idx ->
                when (engineNames.optString(idx)) {
                    "claude_code" -> EngineTarget.CLAUDE_CODE
                    "codex" -> EngineTarget.CODEX
                    "opencode" -> EngineTarget.OPENCODE
                    "deepseek" -> EngineTarget.DEEPSEEK
                    else -> null
                }
            }
            if (engines.isEmpty()) continue
            out.add(
                PluginStoreItem(
                    id = id,
                    name = obj.optString("name", id),
                    description = obj.optString("description"),
                    version = obj.optString("version"),
                    engines = engines,
                    installRef = obj.optString("installRef", id),
                    marketplaceSource = obj.optString("marketplaceSource").takeIf { it.isNotBlank() },
                    marketplaceName = obj.optString("marketplaceName").takeIf { it.isNotBlank() }
                )
            )
        }
        out.sortedBy { it.name.lowercase() }
    }.getOrElse { e ->
        FileLogger.w(TAG, "加载插件清单失败", e)
        emptyList()
    }

    /** 解析内置专家团（assets/teams 团队包 frontmatter）；已安装 = ~/.aicode/teams 存在同名文件。 */
    private fun parseBuiltinTeams(): List<TeamStoreItem> = runCatching {
        context.assets.list("teams").orEmpty()
            .filter { it.endsWith(".md") }
            .mapNotNull { file ->
                val text = context.assets.open("teams/$file")
                    .bufferedReader().use { it.readText() }
                val name = Regex("(?m)^name:\\s*(.+)$").find(text)
                    ?.groupValues?.get(1)?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val desc = Regex("(?m)^description:\\s*(.+)$").find(text)
                    ?.groupValues?.get(1)?.trim().orEmpty()
                val nameZh = Regex("(?m)^nameZh:\\s*(.+)$").find(text)
                    ?.groupValues?.get(1)?.trim()
                    ?.takeIf { it.containsCjk() }
                val memberText = Regex("(?m)^members:\\s*\\[(.+?)]\\s*$").find(text)
                    ?.groupValues?.get(1).orEmpty()
                val members = memberText.split(',')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                TeamStoreItem(
                    fileName = file,
                    name = name,
                    description = desc,
                    members = members,
                    displayName = nameZh,
                    installed = runCatching {
                        fileAccess.exists("~/.aicode/teams/$file")
                    }.getOrDefault(false)
                )
            }.sortedBy { it.name.lowercase() }
    }.getOrElse { e ->
        FileLogger.w(TAG, "加载内置专家团失败", e)
        emptyList()
    }

    /** 拉取在线专家团市场清单（Claude Code 插件市场格式）；失败返回 null（调用方保持缓存展示）。 */
    private fun fetchOnlineTeams(): List<TeamStoreItem>? = runCatching {
        val request = okhttp3.Request.Builder().url(MARKET_URL).build()
        storeClient.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) return@runCatching null
            val root = org.json.JSONObject(resp.body?.string().orEmpty())
            val arr = root.optJSONArray("plugins") ?: return@runCatching null
            val plugins = ArrayList<TeamStoreItem>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val name = obj.optString("name").takeIf { it.isNotBlank() } ?: continue
                val source = obj.optString("source")
                if (!source.startsWith("./")) continue // 仅本地插件（外部条目无法保证可下载）
                plugins.add(
                    TeamStoreItem(
                        fileName = "online-$name.md",
                        name = name,
                        description = obj.optString("description"),
                        members = emptyList(),
                        installed = runCatching {
                            fileAccess.exists("~/.aicode/teams/$name.md")
                        }.getOrDefault(false),
                        online = true,
                        pluginBase = source.removePrefix("./")
                    )
                )
            }
            plugins.sortedBy { it.name.lowercase() }
        }
    }.getOrElse { e ->
        FileLogger.w(TAG, "拉取在线专家团市场失败", e)
        null
    }

    /** 安装专家团：[target] 为 null 装到内置引擎，Claude Code 装到官方 agents 目录，其余引擎不支持。 */
    fun installTeam(item: TeamStoreItem, target: EngineTarget? = null) {
        if (_state.value.installingId != null || _state.value.pendingScan != null) return
        if (target != null && target != EngineTarget.CLAUDE_CODE) {
            _state.update { it.copy(message = "${target.label} 官方暂不支持专家团定义，请在内置引擎安装") }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(installingId = item.fileName) }
            try {
                val plan = withContext(Dispatchers.IO) { prepareTeamPlan(item) }
                recordScan(item.fileName, plan.scan)
                if (plan.scan is ScanResult.Pass) {
                    if (target == null) {
                        val ok = withContext(Dispatchers.IO) { commitTeam(plan) }
                        _state.update { s ->
                            s.copy(
                                installingId = null,
                                teams = s.teams.map {
                                    if (it.fileName == item.fileName && ok) it.copy(installed = true) else it
                                },
                                message = if (ok) {
                                    context.getString(R.string.store_expert_installed_toast, item.name)
                                } else {
                                    context.getString(R.string.store_expert_install_failed)
                                }
                            )
                        }
                    } else {
                        engineInstaller.installTeam(item.name, plan.agents)
                        _state.update { s ->
                            s.copy(
                                installingId = null,
                                teams = s.teams.map {
                                    if (it.fileName == item.fileName) it.copy(installed = true) else it
                                },
                                message = "已安装专家团「${item.name}」到 ${target.label}（~/.claude/agents）"
                            )
                        }
                    }
                } else {
                    _state.update {
                        it.copy(installingId = null, pendingScan = PendingScanGate.Team(plan, target))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLogger.w(TAG, "安装专家团失败: ${item.name}", e)
                _state.update {
                    it.copy(installingId = null, message = e.message ?: "安装失败，请重试")
                }
            }
        }
    }

    /** 专家团安装第一阶段：收齐将写入的全部文本（内置读 assets / 在线下载），过安全扫描。 */
    private suspend fun prepareTeamPlan(item: TeamStoreItem): TeamInstallPlan {
        val (teamText, agents) = if (item.online) prepareOnlineTeam(item) else prepareBuiltinTeam(item)
        val scan = scanner.scanTexts(
            listOf("团队定义 ${item.fileName}" to teamText) +
                agents.map { (name, text) -> "成员 $name" to text }
        )
        return TeamInstallPlan(item, scan, teamText, agents)
    }

    /** 专家团安装第二阶段：把计划中的内容写盘（内置成员不覆盖已有定义）。 */
    private suspend fun commitTeam(plan: TeamInstallPlan): Boolean = runCatching {
        val teamPath = if (plan.item.online) {
            // name/成员名均来自远端不可信源（市场 JSON 经镜像），含路径分隔符即可写出目录外
            val safeTeam = safeName(plan.item.name) ?: return@runCatching false
            "~/.aicode/teams/$safeTeam.md"
        } else {
            "~/.aicode/teams/${plan.item.fileName}"
        }
        fileAccess.writeFile(teamPath, plan.teamText)
        plan.agents.forEach { (member, text) ->
            val safeMember = safeName(member) ?: return@forEach
            if (!fileAccess.exists("~/.aicode/agents/$safeMember.md")) {
                fileAccess.writeFile("~/.aicode/agents/$safeMember.md", text)
            }
        }
        // 译文按「商店键」写入，安装后本地按文件名查：迁移一份，设置页与专家团弹窗才能显示中文
        linkTranslation(plan.item.storeTranslationKey(), "EXPERT:${teamPath.substringAfterLast('/')}")
        true
    }.getOrElse { e ->
        FileLogger.w(TAG, "安装专家团失败", e)
        false
    }

    /** 安装完成后把商店条目的译文迁到本地条目键（失败不影响安装，界面回退原文）。 */
    private suspend fun linkTranslation(fromKey: String, toKey: String) {
        runCatching { translationStore.migrate(fromKey, toKey) }
            .onFailure { FileLogger.w(TAG, "迁移条目译文失败：$fromKey → $toKey", it) }
    }

    /** 远端提供的名称在拼进盘上路径前统一安全化：只留字母/数字/汉字/空格/._-，剔除分隔符与首部点号。 */
    private fun safeName(raw: String): String? {
        val cleaned = raw.filter { it.isLetterOrDigit() || it in "-_. " }.trim()
        return cleaned.takeIf { it.isNotEmpty() && !it.startsWith(".") }
    }

    /** 内置团队：读团队定义与成员专家 assets 原文（已存在则不覆盖的逻辑在 [commitTeam]）。 */
    private fun prepareBuiltinTeam(item: TeamStoreItem): Pair<String, List<Pair<String, String>>> {
        val teamText = context.assets.open("teams/${item.fileName}")
            .bufferedReader().use { it.readText() }
        val agents = item.members.mapNotNull { member ->
            runCatching {
                context.assets.open("agents/$member.md").bufferedReader().use { it.readText() }
            }.getOrNull()?.let { member to it }
        }
        return teamText to agents
    }

    /**
     * 在线团队（wshobson/agents 插件）安装内容准备：列出插件 agents 目录 → 逐个下载并清洗
     * frontmatter（外部工具名与本地不一致，剔除 tools/model 行，默认全工具由权限引擎兜底）→
     * 生成可直接召唤的团队定义。写盘动作在扫描确认后由 [commitTeam] 执行。
     */
    private suspend fun prepareOnlineTeam(item: TeamStoreItem): Pair<String, List<Pair<String, String>>> {
        val base = item.pluginBase ?: throw IllegalStateException("该团队缺少插件目录信息")
        val files = fetchAgentFiles(base) ?: throw IllegalStateException("读取插件目录失败")
        if (files.isEmpty()) throw IllegalStateException("插件中没有成员定义")
        val agents = ArrayList<Pair<String, String>>()
        for ((fileName, downloadUrl) in files) {
            val text = downloadText(downloadUrl) ?: continue
            val cleaned = sanitizeExternalAgent(text)
            val defName = safeName(
                Regex("(?m)^name:\\s*(.+)$").find(cleaned)?.groupValues?.get(1)?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: fileName.removeSuffix(".md")
            ) ?: continue
            agents.add(defName to cleaned)
        }
        if (agents.isEmpty()) throw IllegalStateException("成员定义下载失败")

        // 本地化纪律：在线团队来自英文市场，安装时必须把团队名/描述和成员描述落成中文，
        // 不能依赖「商店页翻译缓存碰巧存在」——缓存丢失或离线时团队卡会退回英文。
        // 翻译失败不阻断安装，但团队描述使用明确的中文兜底，绝不写回英文摘要。
        val teamItem = StoreItem(
            id = item.fileName,
            kind = StoreKind.EXPERT,
            name = item.name,
            description = item.description,
            category = "",
            popularity = 0L,
            detailUrl = ""
        )
        val memberItems = agents.map { (name, text) ->
            StoreItem(
                id = "agent:$name",
                kind = StoreKind.EXPERT,
                name = name,
                description = frontmatterDescription(text),
                category = "",
                popularity = 0L,
                detailUrl = ""
            )
        }
        val fresh = runCatching { translationService.translateBatch(listOf(teamItem) + memberItems) }
            .getOrElse { e ->
                FileLogger.w(TAG, "在线专家团安装翻译失败: ${item.name}", e)
                emptyMap()
            }
        val cache = runCatching { translationStore.all() }.getOrDefault(emptyMap())
        fun translationOf(key: String) = fresh[key] ?: cache[key]

        val teamTranslation = translationOf(teamItem.storeTranslationKey())
        val nameZh = teamTranslation?.nameZh?.takeIf { it.containsCjk() }
            ?: item.name.takeIf { it.containsCjk() }
            ?: context.getString(R.string.store_team_localized_name_fallback, item.name)
        val description = teamTranslation?.descriptionZh?.takeIf { it.containsCjk() }
            ?: item.description.takeIf { it.containsCjk() }
            ?: context.getString(R.string.store_team_localized_fallback, agents.size)

        val localizedAgents = agents.map { (name, text) ->
            val desc = translationOf("EXPERT:agent:$name")?.descriptionZh?.takeIf { it.containsCjk() }
            if (desc == null) name to text else name to replaceFrontmatterDescription(text, desc)
        }
        val team = buildString {
            appendLine("---")
            appendLine("name: ${item.name}")
            nameZh?.let { appendLine("nameZh: $it") }
            appendLine("description: ${description.replace('\n', ' ').take(500)}")
            appendLine("members: [${localizedAgents.map { it.first }.joinToString(", ")}]")
            appendLine("---")
            appendLine("你是「${item.name}」专家团的团长。可派发的成员子代理：${localizedAgents.map { it.first }.joinToString("、")}（用 task 工具，agent 参数填成员名）。")
            appendLine("收到任务后先判断涉及哪些环节，再决定派谁与顺序；派活时写清目标、已知上下文、边界与期望产出（成员看不到你与用户的对话）；成员回报后整合结果并向用户交付。")
        }
        return team to localizedAgents
    }

    /** 取 agent 定义 frontmatter 里的 description（用于成员名本地化），缺失返回空串。 */
    private fun frontmatterDescription(text: String): String =
        Regex("(?m)^description:\\s*(.+)$").find(text)?.groupValues?.get(1)?.trim().orEmpty()

    /** 用中文译文替换 agent 定义 frontmatter 里的 description 行；没有该行时原样返回。 */
    private fun replaceFrontmatterDescription(text: String, description: String): String {
        // 译文里的 $ / \ 不能被当成正则替换串解释
        val replacement = Regex.escapeReplacement("description: ${description.replace('\n', ' ')}")
        return Regex("(?m)^description:\\s*(.+)$").replaceFirst(text, replacement)
    }

    /** GitHub contents API 列插件 agents 目录；raw 直链统一改走 gh-proxy 镜像（国内可直连）。 */
    private fun fetchAgentFiles(pluginBase: String): List<Pair<String, String>>? = runCatching {
        val request = okhttp3.Request.Builder().url(PLUGIN_API_BASE + pluginBase + "/agents").build()
        storeClient.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) return@runCatching null
            val arr = org.json.JSONArray(resp.body?.string().orEmpty())
            val files = ArrayList<Pair<String, String>>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val name = obj.optString("name")
                if (!name.endsWith(".md")) continue
                val url = obj.optString("download_url").takeIf { it.isNotBlank() } ?: continue
                files.add(name to (GH_PROXY + url))
            }
            files
        }
    }.getOrNull()

    private fun downloadText(url: String): String? = runCatching {
        val request = okhttp3.Request.Builder().url(url).build()
        storeClient.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) return@runCatching null
            resp.body?.string()?.takeIf { it.isNotBlank() }
        }
    }.getOrNull()

    /** 清洗外部 agent 定义：剔除 tools/model/color 行（工具名与本地不一致，保留会造成空白名单）。 */
    private fun sanitizeExternalAgent(text: String): String {
        if (!text.startsWith("---")) return text
        val end = text.indexOf("\n---", 3)
        if (end < 0) return text
        val frontmatter = text.substring(3, end)
            .lines()
            .filterNot {
                val t = it.trimStart()
                t.startsWith("tools:") || t.startsWith("model:") || t.startsWith("color:")
            }
            .joinToString("\n")
        return "---" + frontmatter + "\n---" + text.substring(end + 4)
    }

    /**
     * 触发列表翻译（后台行为，不阻塞加载）：取消旧任务后单 Job 串行执行。
     * 界面语言非中文直接跳过；缓存命中的条目先载入 state，未命中的按批翻译后落缓存。
     */
    private fun kickTranslation() {
        translationJob?.cancel()
        _state.update { it.copy(translationFailed = false) }
        // LAZY + 赋值后再 start：确保协程体执行时 translationJob 已是本任务，finally 的当前任务判定才可靠
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                if (isChineseUi()) translatePendingItems()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLogger.w(TAG, "商店翻译任务异常", e)
                _state.update { it.copy(translationFailed = true) }
            } finally {
                // 已被新任务取代时不复位，避免踩掉新任务的 translating 状态
                if (translationJob === coroutineContext[Job]) {
                    _state.update { it.copy(translating = false) }
                }
            }
        }
        translationJob = job
        job.start()
    }

    /** 翻译失败提示行的重试入口。 */
    fun retryTranslation() {
        if (translationJob?.isActive == true) return
        kickTranslation()
    }

    private suspend fun translatePendingItems() {
        // 技能/MCP 列表 + 专家团 + 引擎插件（映射为 StoreItem 共用同一缓存键体系）
        val candidates = _state.value.items + _state.value.teams.map { team ->
            StoreItem(
                id = team.fileName,
                kind = StoreKind.EXPERT,
                name = team.name,
                description = team.description,
                category = "",
                popularity = 0L,
                detailUrl = ""
            )
        } + _state.value.plugins.map { plugin ->
            StoreItem(
                id = plugin.id,
                kind = StoreKind.PLUGIN,
                name = plugin.name,
                description = plugin.description,
                category = "",
                popularity = 0L,
                detailUrl = ""
            )
        }
        // 缓存先载入 state：已有译文立即可见。但必须先按当前源文校正——
        // 早期免费翻译把中文源文回译成英文摘要写进了缓存，直接合并会让商店页继续显示脏值。
        val cached = translationStore.all()
        val corrected = if (cached.isEmpty()) {
            cached
        } else {
            val byKey = candidates.associateBy { it.storeTranslationKey() }
            cached.mapValues { (key, translation) ->
                byKey[key]?.let { translation.localizedAgainst(it.name, it.description) } ?: translation
            }
        }
        if (corrected != cached) translationStore.putAll(corrected)
        _state.update { it.copy(translations = it.translations + corrected) }
        val pending = candidates.filter { item ->
            val entry = corrected[item.storeTranslationKey()]
            entry == null || entry.sourceHash != item.storeTranslationSourceHash()
        }
        if (pending.isEmpty()) return
        _state.update { it.copy(translating = true) }
        var allFailed = true
        for (batch in pending.chunked(StoreTranslationService.MAX_BATCH_SIZE)) {
            val result = runCatching { translationService.translateBatch(batch) }
                .getOrElse { e ->
                    if (e is CancellationException) throw e
                    FileLogger.w(TAG, "商店翻译批次失败", e)
                    emptyMap()
                }
            if (result.isEmpty()) continue
            allFailed = false
            translationStore.putAll(result)
            _state.update { it.copy(translations = it.translations + result) }
        }
        _state.update { it.copy(translationFailed = allFailed) }
    }

    /** 界面语言是否为中文：用户显式选择按 tag 判断，跟随系统时看系统语言。 */
    private suspend fun isChineseUi(): Boolean {
        val tag = languageSettings.snapshot()
        return if (tag.isNullOrBlank()) Locale.getDefault().language == "zh" else tag.startsWith("zh")
    }

    /**
     * 把网络异常转成用户可读提示：429 按服务端 `Retry-After` 给出「N 秒后重试」，
     * 其余保留原始 message，缺失时用 [fallbackRes] 兜底。
     */
    private fun Throwable.storeErrorMessage(fallbackRes: Int): String {
        if (this is HttpStatusException) {
            // 安全校验拦截排在最前：它同样返回 429，但「稍后重试」和「检查网络」都不解决问题，
            // 必须如实告诉用户是服务端在拦，别再让他去排查自己的网络。
            if (challenge) return context.getString(R.string.store_error_blocked)
            if (code == 429) {
                val seconds = retryAfterMillis?.let { ((it + 999L) / 1000L).toInt() }
                return if (seconds != null && seconds > 0) {
                    context.getString(R.string.store_error_rate_limited, seconds)
                } else {
                    context.getString(R.string.store_error_rate_limited_later)
                }
            }
        }
        return message ?: context.getString(fallbackRes)
    }

    /** 刷新「已安装」集合：本地技能名（忽略大小写）+ 本地 MCP 配置名。 */
    /** 从 [target] 卸载 MCP 条目（幂等）；内置引擎的卸载在 MCP 页完成。 */
    fun uninstallMcpFrom(item: StoreItem, target: EngineTarget) {
        if (_state.value.installingId != null) return
        viewModelScope.launch {
            _state.update { it.copy(installingId = item.id) }
            try {
                engineInstaller.uninstallMcp(installer.sanitizeMcpName(item), target)
                _state.update { it.copy(message = "已从 ${target.label} 移除 MCP「${item.name}」") }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(message = e.message ?: "卸载失败") }
            } finally {
                _state.update { it.copy(installingId = null) }
                refreshInstalled()
            }
        }
    }

    private fun refreshInstalled() {
        viewModelScope.launch {
            val skillNames = runCatching {
                skillRepository.listAllSkills().map { it.skill.name.lowercase() }.toSet()
            }.getOrDefault(emptySet())
            val mcpNames = runCatching {
                mcpConfig.getGlobalServers().map { it.name }.toSet()
            }.getOrDefault(emptySet())
            // 外置引擎已装 MCP：各引擎一条 grep 命令探测官方配置，按条目 id 归档
            val engineMcpNames = runCatching { engineInstaller.probeMcpEngines() }
                .getOrDefault(emptyMap())
            _state.update { s ->
                val installed = s.items.mapNotNull { item ->
                    when (item.kind) {
                        StoreKind.SKILL -> if (item.name.lowercase() in skillNames) item.id else null
                        StoreKind.MCP -> if (installer.sanitizeMcpName(item) in mcpNames) item.id else null
                        StoreKind.EXPERT -> null
                        StoreKind.PLUGIN -> null
                    }
                }.toSet()
                val mcpEngines = s.items.filter { it.kind == StoreKind.MCP }.associate { item ->
                    val name = installer.sanitizeMcpName(item)
                    item.id to engineMcpNames.filterValues { name in it }.keys
                }.filterValues { it.isNotEmpty() }
                s.copy(installedIds = installed, installedMcpEngines = mcpEngines)
            }
        }
    }
}
