import axios from 'axios'
import type { ChatRequest, LogDirResult, RuntimeInfo, RuntimeReadyInfo, ChatResponse, DiscoverResult, InterruptedTurn, McpOverview, McpImportResult, McpToggleResult, MemoryFileState, ModelProfile, ModelProfilesResponse, ModelProviderDto, ModelProtocol, SharedMemoriesResponse, SharedMemoryConfig, SharedMemoryConfigInput, SharedMemoryConfigResult, ShellHistoryItem, ShellResult, ShellStatus, SkillListResponse, SkillMutationResponse, SkillInstallResult, UploadResponse, CouponStatus, CouponRecordItem, CouponRecordsResponse, CouponEnabledResult, WebToolsStatus, WebToolsResult, AutoStartStatus, AutoStartResult, NetworkStatus, NetworkModeResult, StoredPromptTemplate, PromptTemplatesResponse, PromptTemplatesSaveResult, MediaProvidersResponse, MediaProviderDto, MediaSettingsDto, MediaProviderTestResult, MediaMutationResult, SearxngSettingsDto, AgentTuningDto, LessonCandidate, TodoBatch, SessionTopic, MemoryCheckpoint, CheckpointDetail, GitRepoProbe, GitPanelData, GitDiffData, GitCommitMessageResult, GitActionResult, HooksStatus, HooksReloadResult, HooksTestResult } from '../types'

/** axios 实例：基址走 Vite 代理（/api → http://localhost:8080） */
const http = axios.create({
  baseURL: '/api/v1/himate',
  timeout: 120_000,
})

/** 本窗口 clientId（X-Client-Id 头，PLAN-MULTI-CLIENT-SESSION R2）：惰性生成并持久化，
 *  多端并发模型里作为「发起端 owner」身份凭证。存 sessionStorage：同一浏览器开多个
 *  窗口/标签各自独立身份（跨设备 + 跨窗口都唯一），窗口互为观看端走 owner 收口。 */
/** 窗口注册表（复制标签页身份分裂，2026-12-24）：
 *  localStorage 键 himate.cid-registry，windowToken → { cid, ts }。
 *  每窗口加载时生成唯一 windowToken（仅本页内存），心跳每秒刷新 ts；
 *  载入时发现「同 clientId 的他人新鲜条目」= 复制标签页（sessionStorage 被整份
 *  拷贝），强制换新 clientId。localStorage 同步可读，模块加载期即可判定。 */
const CID_REGISTRY_KEY = 'himate.cid-registry'
const CID_HEARTBEAT_MS = 1_000
const CID_STALE_MS = 3_000
const windowToken = crypto.randomUUID()

type RegistryEntry = { cid: string; ts: number }

function readRegistry(): Record<string, RegistryEntry> {
  try {
    return JSON.parse(localStorage.getItem(CID_REGISTRY_KEY) ?? '{}') as Record<string, RegistryEntry>
  } catch {
    return {}
  }
}

function writeRegistry(reg: Record<string, RegistryEntry>) {
  try {
    localStorage.setItem(CID_REGISTRY_KEY, JSON.stringify(reg))
  } catch { /* 私隐模式等写失败：退化为不注册，最多丢分裂能力不丢功能 */ }
}

/** 心跳：刷新本窗口条目 + 清理 3s 无心跳的死窗口条目（防注册表无限膨胀） */
function heartbeat() {
  const reg = readRegistry()
  const now = Date.now()
  const next: Record<string, RegistryEntry> = {}
  for (const [tok, e] of Object.entries(reg)) {
    if (tok === windowToken) continue // 本窗口稍后统一写
    if (now - e.ts > CID_STALE_MS) continue // 死窗口
    next[tok] = e
  }
  // 读缓存而非调 getClientId：getClientId 尾部调 heartbeat → heartbeat 再调 getClientId
  // 是互递归（2026-12-24 栈溢出实测）。首帧由 getClientId 首调先写缓存再首次心跳
  if (!cachedId) return // getClientId 尚未被调用（理论不可达：setInterval 首跳晚于模块加载期的拦截器首调，保守守卫）
  next[windowToken] = { cid: cachedId, ts: now }
  writeRegistry(next)
}

let cachedId: string | null = null

export function getClientId(): string {
  if (cachedId) return cachedId
  let id = sessionStorage.getItem('himate.clientId')
  if (!id) {
    id = crypto.randomUUID()
    sessionStorage.setItem('himate.clientId', id)
  } else {
    // 复制标签页检测：sessionStorage 被整份拷贝 → 两窗口同 clientId → isViewer
    // 判定（ownerId !== getClientId）永远 false，观看提示/侧栏动效/插话 owner 语义
    // 全失效。发现同 id 的其他存活窗口（新鲜心跳）时换新 id，各窗口独立身份
    const now = Date.now()
    const duplicate = Object.entries(readRegistry())
      .some(([tok, e]) => tok !== windowToken && e.cid === id && now - e.ts <= CID_STALE_MS)
    if (duplicate) {
      id = crypto.randomUUID()
      sessionStorage.setItem('himate.clientId', id)
    }
  }
  // 注册表由心跳维护（首次即写一条，供后续复制窗口探测）；缓存先行，防 heartbeat 回读
  cachedId = id
  heartbeat()
  return id
}

if (typeof window !== 'undefined' && typeof setInterval === 'function') {
  setInterval(heartbeat, CID_HEARTBEAT_MS)
  window.addEventListener('pagehide', () => {
    // 关窗即摘条目：不必等 3s 过期（多窗口频繁开关的注册表噪声更小）
    try {
      const reg = readRegistry()
      delete reg[windowToken]
      writeRegistry(reg)
    } catch { /* 忽略：心跳过期兜底 */ }
  })
}

/** token 存取（AuthGate 持久化在 localStorage，这里只读）。
 * 精确白名单而非 /auth/ 子串：PUT /auth/password（改密码）等认证后端点必须带 token；
 * 子串匹配还会误伤路径含 /auth/ 的业务接口（如 sessionId 恰为 auth）。 */
const AUTH_EXEMPT = (url?: string) =>
  !!url && ['/auth/setup', '/auth/login', '/auth/status'].some((p) => url.endsWith(p))
http.interceptors.request.use((config) => {
  const token = localStorage.getItem('himate.auth.token')
  if (token && !AUTH_EXEMPT(config.url)) {
    config.headers.Authorization = `Bearer ${token}`
  }
  // X-Client-Id 全局注入（PLAN-MULTI-CLIENT-SESSION R2）：一处覆盖所有 XHR 端点，新端点不漏；
  // 手写 fetch 的 SSE 两处（chat/stream 与 join）在 useSSE 内单独补头
  config.headers['X-Client-Id'] = getClientId()
  return config
})

/** 统一错误信息提取：优先服务端 {error:"..."} 结构，回退 HTTP 状态/网络描述。 */
http.interceptors.response.use(
  (resp) => resp,
  (err) => {
    const serverMsg = err?.response?.data?.error
    if (serverMsg) {
      err.message = serverMsg
    } else if (err?.code === 'ECONNABORTED') {
      err.message = '请求超时'
    } else if (!err?.response) {
      err.message = '无法连接服务'
    }
    // 401 = token 缺失/过期/被撤销（改密码）：清本地态并广播给 AuthGate 回登录页
    if (err?.response?.status === 401) {
      localStorage.removeItem('himate.auth.token')
      window.dispatchEvent(new CustomEvent('himate:unauthorized'))
    }
    return Promise.reject(err)
  },
)

/** 同步聊天 */
export async function chat(req: ChatRequest): Promise<ChatResponse> {
  const { data } = await http.post<ChatResponse>('/chat', req)
  return data
}

/** 文件上传 */
export async function uploadFile(file: File): Promise<UploadResponse> {
  const form = new FormData()
  form.append('file', file)
  const { data } = await http.post<UploadResponse>('/upload', form, {
    headers: { 'Content-Type': 'multipart/form-data' },
    timeout: 180_000,
  })
  return data
}

/** 归档/恢复会话（隐藏不删，可恢复）；失败静默 */
export async function setSessionArchived(sessionId: string, archived: boolean): Promise<void> {
  try {
    await http.put(`/sessions/${sessionId}/archived`, { archived })
  } catch { /* ignore */ }
}

/** 置顶/取消置顶会话（侧栏置顶分区）；失败静默 */
export async function setSessionPinned(sessionId: string, pinned: boolean): Promise<void> {
  try {
    await http.put(`/sessions/${sessionId}/pinned`, { pinned })
  } catch { /* ignore */ }
}

/** 手动触发会话记忆压缩（绕过自动阈值/冷却；会话生成中服务端拒绝，返回 ok=false + 原因） */
export async function compactSession(
  sessionId: string,
): Promise<{ ok: boolean; outcome?: string; error?: string }> {
  const { data } = await http.post(`/sessions/${sessionId}/compact`)
  return data
}

/** 健康检查 */
export async function health(): Promise<boolean> {
  try {
    const { status } = await http.get('/health')
    return status === 200
  } catch {
    return false
  }
}

export interface DependencyComponent {
  status: 'UP' | 'DOWN' | 'DISABLED'
  detail?: string
  hint?: string
}

/** 深度自检：各依赖独立探活（后端 DependencyHealthChecker） */
export async function fetchDependencyHealth(): Promise<Record<string, DependencyComponent> | null> {
  try {
    const { data } = await http.get<{ components: Record<string, DependencyComponent> }>('/health/deep')
    return data.components ?? null
  } catch {
    return null
  }
}

export interface ActiveStream {
  sessionId: string
  startedAt: number
  userMessage: string
  /** 发起端 clientId（X-Client-Id）：本端身份一致视为 owner，否则观看端（输入排队） */
  ownerId?: string
  /** 仅 includeStopped 时出现：用户已叫停的余热流（后台收尾中，锁未释放） */
  stopped?: boolean
  /** 回合类型：chat=流式对话，media=媒体生成（图/PPT/TTS，不建 hub）。
   *  媒体回合此前不进活跃列表——观看端全程错显「已处理」（PLAN-UNIFIED-RUNTIME-STATE R6.1） */
  kind?: 'chat' | 'media'
  /** 收尾期标记（2026-12-15 收尾期降级排队）：done 已发出、后端 detach 与登记表出表之间的窗口——
   *  插话一律拒绝（NO_ACTIVE_STREAM），ownerBusy 判定须排除本条目（发送落回排队链路） */
  closing?: boolean
}

/** 当前正在流式输出的会话列表（跨浏览器"聊天中"动效与自动接入）；失败返回空。
 *  includeStopped=true 时用户已叫停的余热流也列出（带 stopped 标记）——「停止后发消息」
 *  的排队重发轮询用：要等后台真正收尾（条目消失）才能重发。 */
export async function fetchActiveStreams(includeStopped = false): Promise<ActiveStream[]> {
  try {
    const { data } = await http.get<ActiveStream[]>('/chat/streams/active', {
      params: includeStopped ? { includeStopped: true } : undefined,
    })
    return Array.isArray(data) ? data : []
  } catch {
    return []
  }
}

/** 当前会话连线窗口数（调用即心跳续期：后端登记本窗口 clientId 并返回 TTL 内活跃窗口数）。
 *  失败返回 null（网络抖动保留旧值，不闪显 0）。 */
export async function fetchPresenceCount(sessionId: string): Promise<number | null> {
  try {
    const { data } = await http.get<{ count: number }>('/chat/presence', { params: { sessionId } })
    return typeof data?.count === 'number' ? data.count : null
  } catch {
    return null
  }
}

/** 取消某会话正在运行的流（停止按钮）：释放服务端会话锁并关闭订阅；失败静默（幂等） */
export async function cancelSessionStream(sessionId: string): Promise<void> {
  try {
    await http.post('/chat/stream/cancel', { sessionId })
  } catch { /* ignore */ }
}

/** 生成中插话结果：ok=false 时 error=NO_ACTIVE_STREAM（无进行中的流，前端回退普通发送） */
export interface InterjectResult {
  ok: boolean
  round?: number
  /** 插话票据 id（服务端受理时生成）：气泡与 consumed / undelivered 事件按它对账 */
  id?: string
  error?: string
}

/** 生成中插话（不打断）：注入活跃流，模型从下一轮看到；无活跃流返回 NO_ACTIVE_STREAM */
export async function interjectSession(sessionId: string, message: string): Promise<InterjectResult> {
  try {
    const { data } = await http.post<InterjectResult>('/chat/interject', { sessionId, message })
    return data
  } catch {
    return { ok: false, error: 'REQUEST_FAILED' }
  }
}

/** 拉取会话消息的服务端副本；失败返回 null（保持本地数据） */
export async function fetchSessionMessages(sessionId: string): Promise<unknown[] | null> {
  try {
    const { data } = await http.get<{ messages: unknown[] }>(`/sessions/${sessionId}/messages`)
    return Array.isArray(data.messages) ? data.messages : []
  } catch {
    return null
  }
}

/** 全量保存会话消息的服务端副本（防抖推送；失败静默，本地仍是主存储） */
export async function pushSessionMessages(sessionId: string, messages: unknown[]): Promise<void> {
  try {
    await http.put(`/sessions/${sessionId}/messages`, { messages })
  } catch { /* ignore */ }
}

/** 页面卸载时的推送（fetch keepalive：axios 在卸载中会被中断）。不等待结果。 */
export function pushSessionMessagesBeacon(sessionId: string, messages: unknown[]): void {
  try {
    const token = localStorage.getItem('himate.auth.token')
    void fetch(`/api/v1/himate/sessions/${encodeURIComponent(sessionId)}/messages`, {
      method: 'PUT',
      headers: {
        'Content-Type': 'application/json',
        ...(token ? { Authorization: `Bearer ${token}` } : {}),
      },
      body: JSON.stringify({ messages }),
      keepalive: true,
    })
  } catch {
    /* ignore */
  }
}

export interface SessionMetaDto {
  id: string
  title: string
  created_at: number
  updated_at: number
  title_source?: 'auto' | 'semantic' | 'user'
  /** 归属项目 id；null/缺省 = 未分组 */
  project_id?: string | null
  /** 归档标志（1/true = 已归档）；SQLite 返回 0/1 */
  archived?: boolean | number
  /** 置顶标志（1/true = 已置顶）；SQLite 返回 0/1 */
  pinned?: boolean | number
  /** 会话来源（服务端按渠道绑定/A2A 任务派生）：web / feishu / a2a */
  source?: 'web' | 'feishu' | 'a2a'
}

/** 服务端历史会话列表（SQLite）；失败返回空 */
export async function fetchServerSessions(): Promise<SessionMetaDto[]> {
  try {
    const { data } = await http.get<{ sessions: SessionMetaDto[] }>('/sessions')
    return Array.isArray(data.sessions) ? data.sessions : []
  } catch {
    return []
  }
}

/**
 * 新增/更新会话元数据（失败静默）；titleSource 决定服务端单向升级优先级。
 * projectId 传 undefined = 不动归属；传 null = 移出项目；传值 = 归入该项目。
 */
export async function putSessionMeta(
  sessionId: string,
  title: string,
  updatedAt: number,
  createdAt: number = updatedAt,
  titleSource: 'auto' | 'semantic' | 'user' = 'auto',
  projectId?: string | null,
): Promise<void> {
  try {
    const body: Record<string, unknown> = { title, updatedAt, createdAt, titleSource }
    if (projectId !== undefined) body.projectId = projectId
    await http.put(`/sessions/${sessionId}`, body)
  } catch { /* ignore */ }
}

// ==================== 项目（会话分组 + 工作目录） ====================

/** 项目定义；dirs 为工作目录清单（第一个是主目录=项目下会话的默认工作目录），空数组为纯分组 */
export interface ProjectDto {
  id: string
  name: string
  dirs: string[]
  env: Record<string, string>
  createdAt: number
  updatedAt: number
  sessionCount: number
  archived?: boolean
  /** 仓库信任门（ROADMAP 项 4）：true/缺省=信任，false=收紧（约定/记忆/教训不注入） */
  trusted?: boolean
}

/** 项目清单（含会话数）；失败返回空 */
export async function fetchProjects(): Promise<ProjectDto[]> {
  try {
    const { data } = await http.get<{ projects: ProjectDto[] }>('/projects')
    return Array.isArray(data.projects) ? data.projects : []
  } catch {
    return []
  }
}

/** 创建项目；失败抛错（错误信息已由拦截器提取） */
export async function createProject(
  name: string,
  dirs?: string[],
  env?: Record<string, string>,
): Promise<ProjectDto> {
  const { data } = await http.post<{ project: ProjectDto }>('/projects', {
    name,
    ...(dirs && dirs.length ? { dirs } : {}),
    ...(env && Object.keys(env).length ? { env } : {}),
  })
  return data.project
}

/** 更新项目（部分更新：显式传 null 清除字段）；失败抛错 */
export async function updateProject(
  id: string,
  patch: { name?: string; dirs?: string[] | null; env?: Record<string, string> | null },
): Promise<ProjectDto> {
  const { data } = await http.put<{ project: ProjectDto }>(`/projects/${id}`, patch)
  return data.project
}

/** 删除项目（其下会话回落未分组）；失败抛错。UI 已不暴露——语义改为归档，此 API 仅留后路 */
export async function deleteProject(id: string): Promise<void> {
  await http.delete(`/projects/${id}`)
}

/** 归档项目（隐藏不删，其下会话入口随之隐藏；可恢复）；失败抛错 */
export async function archiveProject(id: string): Promise<void> {
  await http.put(`/projects/${id}/archived`, { archived: true })
}

/** 信任门开关（收紧后约定/记忆/教训不注入 system message，README 降权）；失败抛错 */
export async function setProjectTrusted(id: string, trusted: boolean): Promise<void> {
  await http.put(`/projects/${id}/trusted`, { trusted })
}

/** 已归档项目摘要（仅 id/name/会话数）；失败返回空 */
export interface ArchivedProjectDto {
  id: string
  name: string
  sessionCount: number
}

export async function fetchArchivedProjects(): Promise<ArchivedProjectDto[]> {
  try {
    const { data } = await http.get<{ projects: ArchivedProjectDto[] }>('/projects/archived')
    return data.projects ?? []
  } catch {
    return []
  }
}

/** 恢复项目到项目列表；失败抛错 */
export async function restoreProject(id: string): Promise<void> {
  await http.put(`/projects/${id}/archived`, { archived: false })
}

// ==================== 目录浏览（项目目录选择器） ====================

export interface FsDirEntry {
  name: string
  path: string
}

export interface FsBrowseResult {
  path: string
  parent: string | null
  dirs: FsDirEntry[]
}

/** 浏览目录（path 为空=文件系统根/盘符列表）；失败返回 null（拦截器已提取错误） */
export async function fsBrowseDirs(path?: string): Promise<FsBrowseResult | null> {
  try {
    const { data } = await http.get<FsBrowseResult>('/fs/dirs', {
      params: path ? { path } : {},
    })
    return data
  } catch {
    return null
  }
}

/** 会话标题 LLM 生成（服务端落库并返回；失败返回 null，前端保持现标题） */
export async function generateSessionTitle(sessionId: string): Promise<string | null> {
  try {
    const { data } = await http.post<{ title: string }>(`/sessions/${sessionId}/title`)
    return typeof data?.title === 'string' && data.title.trim() ? data.title.trim() : null
  } catch {
    return null
  }
}

/** 回合结束后的快捷提示词推荐（LLM 单次短调用）；失败返回空数组，前端静默不显示 */
export async function suggestPrompts(
  userText: string,
  assistantText: string,
): Promise<string[]> {
  try {
    const { data } = await http.post<{ suggestions?: string[] }>(
      '/suggest-prompts',
      { userText, assistantText },
      { timeout: 20_000 },
    )
    return Array.isArray(data?.suggestions) ? data.suggestions.filter((s) => typeof s === 'string' && s.trim()) : []
  } catch {
    return []
  }
}

/** 本会话待确认教训候选（拉取为主；蒸馏是收尾后异步跑的，SSE 推不出去）。失败返空。 */
export async function fetchLessonPending(sessionId: string): Promise<LessonCandidate[]> {
  try {
    const { data } = await http.get<{ pending?: unknown[] }>(`/sessions/${sessionId}/lessons/pending`)
    return Array.isArray(data?.pending)
      ? (data.pending as LessonCandidate[]).filter((c) => c && typeof c.id === 'number')
      : []
  } catch {
    return []
  }
}

/** 会话任务清单批次读回（PLAN-TASK-RAIL：刷新/换浏览器恢复，服务端为事实源）。失败返空。 */
export async function fetchSessionTodos(sessionId: string): Promise<TodoBatch[]> {
  try {
    const { data } = await http.get<{ batches?: unknown[] }>(`/sessions/${sessionId}/todos`)
    if (!Array.isArray(data?.batches)) return []
    return (data.batches as TodoBatch[]).filter(
      (b): b is TodoBatch => !!b && Array.isArray(b.items)
    )
  } catch {
    return []
  }
}

/** 会话主题轨迹（PLAN-TOPIC-TIMELINE）：按 seq 升序返回主题段；无数据（历史会话/刚开对话）返空。
 *  不抛错——可视化是旁路能力，接口挂了也不该拖住聊天。 */
export async function fetchSessionTopics(sessionId: string): Promise<SessionTopic[]> {
  try {
    const { data } = await http.get<{ topics?: unknown[] }>(`/sessions/${sessionId}/topics`)
    if (!Array.isArray(data?.topics)) return []
    return (data.topics as SessionTopic[]).filter(
      (t): t is SessionTopic => !!t && typeof t.label === 'string'
    )
  } catch {
    return []
  }
}

/** 会话记忆压缩检查点（元数据，不含原文）：主题时间轴用来把压缩记录按时间穿插展示。
 *  不抛错——同主题轨迹，旁路能力接口挂了不影响对话。 */
export async function fetchSessionCheckpoints(sessionId: string): Promise<MemoryCheckpoint[]> {
  try {
    const { data } = await http.get<{ checkpoints?: unknown[] }>(`/sessions/${sessionId}/checkpoints`)
    if (!Array.isArray(data?.checkpoints)) return []
    return (data.checkpoints as MemoryCheckpoint[]).filter(
      (c): c is MemoryCheckpoint => !!c && typeof c.seq === 'number' && typeof c.kind === 'string'
    )
  } catch {
    return []
  }
}

/** 某个检查点的归档原文（元数据 + 移出窗口前的原始消息）；读取失败返回 null。 */
export async function fetchCheckpointDetail(sessionId: string, seq: number): Promise<CheckpointDetail | null> {
  try {
    const { data } = await http.get<CheckpointDetail>(`/sessions/${sessionId}/checkpoints/${seq}`)
    if (!data || !Array.isArray(data.messages)) return null
    return data
  } catch {
    return null
  }
}

/** 仓库探测：顶栏据此决定是否露出 Git 入口。失败一律 isRepo=false（入口不出现，不报错）。 */
export async function fetchGitRepo(sessionId: string | undefined): Promise<GitRepoProbe> {
  try {
    const { data } = await http.get<GitRepoProbe>('/git/repo', { params: { sessionId } })
    return { ok: !!data?.ok, isRepo: !!data?.isRepo, repoPath: data?.repoPath }
  } catch {
    return { ok: false, isRepo: false }
  }
}

/** Git 面板（PLAN-GIT-PANEL）：一次拉齐分支/文件/提交。失败返回 ok=false 的回执，不抛错——
 *  面板自己负责显示可操作提示（不是仓库、工具未开启都是常态分支）。 */
export async function fetchGitPanel(
  sessionId: string | undefined,
  path?: string,
): Promise<GitPanelData> {
  try {
    const { data } = await http.get<GitPanelData>('/git/panel', {
      params: { sessionId, path },
    })
    if (!data || typeof data.ok !== 'boolean') {
      return emptyGitPanel('面板返回数据格式异常')
    }
    // 后端 Map 序列化时缺失字段会是 undefined，补齐成空数组免得组件里到处判空
    return {
      ...data,
      staged: data.staged ?? [],
      unstaged: data.unstaged ?? [],
      untracked: data.untracked ?? [],
      conflicts: data.conflicts ?? [],
      commits: data.commits ?? [],
    }
  } catch (e) {
    return emptyGitPanel(e instanceof Error ? e.message : '请求失败')
  }
}

/** 面板的空/错状态：ok=false 且四组清单为空，组件统一按「无数据 + 提示」渲染。 */
function emptyGitPanel(error: string): GitPanelData {
  return {
    ok: false,
    error,
    staged: [],
    unstaged: [],
    untracked: [],
    conflicts: [],
    commits: [],
  }
}

/** 单文件 diff：点开文件才拉，避免整库 diff 一次灌进前端。 */
export async function fetchGitDiff(
  sessionId: string | undefined,
  file: string,
  scope: 'staged' | 'unstaged',
  path?: string,
): Promise<GitDiffData> {
  try {
    const { data } = await http.get<GitDiffData>('/git/diff', {
      params: { sessionId, file, scope, path },
    })
    return data ?? { ok: false, error: 'diff 返回为空' }
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '请求失败' }
  }
}

/** 暂存 / 取消暂存勾选的文件。 */
export async function gitStageFiles(
  sessionId: string | undefined,
  files: string[],
  mode: 'stage' | 'unstage',
  path?: string,
): Promise<GitActionResult> {
  try {
    const { data } = await http.post<GitActionResult>('/git/stage', { sessionId, files, mode, path })
    return data ?? { ok: false, error: '空回执' }
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '请求失败' }
  }
}

/** 自动生成提交信息：后端读暂存区清单 + staged diff 让默认模型写一条中文 commit 信息。
 *  模型思考关、只拿摘要，超时给 60s；失败回 ok=false 由界面提示，不抛错。 */
export async function generateGitCommitMessage(
  sessionId: string | undefined,
  path?: string,
): Promise<GitCommitMessageResult> {
  try {
    const { data } = await http.post<GitCommitMessageResult>(
      '/git/commit-message',
      { sessionId, path },
      { timeout: 60_000 },
    )
    return data ?? { ok: false, error: '空回执' }
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '请求失败' }
  }
}

/** 提交暂存区。 */
export async function gitCommitStaged(
  sessionId: string | undefined,
  message: string,
  path?: string,
): Promise<GitActionResult> {
  try {
    const { data } = await http.post<GitActionResult>('/git/commit', { sessionId, message, path })
    return data ?? { ok: false, error: '空回执' }
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '请求失败' }
  }
}

/** 推送当前分支：走网络，超时放宽到 300s（与后端 push 超时同口径，120s 不够首推大仓库）。 */
export async function gitPushBranch(
  sessionId: string | undefined,
  remote?: string,
  path?: string,
): Promise<GitActionResult> {
  try {
    const { data } = await http.post<GitActionResult>(
      '/git/push',
      { sessionId, remote, path },
      { timeout: 300_000 },
    )
    return data ?? { ok: false, error: '空回执' }
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '请求失败' }
  }
}

/** 采纳教训候选（scope 可覆盖蒸馏误判）。返回落盘去向说明；失败/已处置返回 null。 */
export async function adoptLesson(
  id: number,
  scope?: 'project' | 'global',
): Promise<string | null> {
  try {
    const { data } = await http.post<{ status: string; outcome?: string }>(
      '/lessons/adopt',
      scope ? { id, scope } : { id },
      { timeout: 30_000 },
    )
    return data?.status === 'adopted' && typeof data.outcome === 'string' ? data.outcome : null
  } catch {
    return null
  }
}

/** 丢弃教训候选（幂等）。失败返回 false。 */
export async function discardLesson(id: number): Promise<boolean> {
  try {
    const { data } = await http.post<{ status: string }>('/lessons/discard', { id })
    return data?.status === 'discarded'
  } catch {
    return false
  }
}

/** 读取键值配置；失败返回 null */
export async function getConfig(key: string): Promise<string | null> {
  try {
    const { data } = await http.get<{ value: string }>(`/config/${key}`)
    return data.value || null
  } catch {
    return null
  }
}

/** 写入键值配置（失败静默） */
export async function putConfig(key: string, value: string): Promise<void> {
  try {
    await http.put(`/config/${key}`, { value })
  } catch { /* ignore */ }
}

// ==================== 模型档案 ====================

/** 档案列表（apiKey 脱敏 + 默认档案标注 + 提供商列表）；失败返回 null（UI 降级为仅"默认模型"） */
export async function fetchModelProfiles(): Promise<ModelProfilesResponse | null> {
  try {
    const { data } = await http.get<ModelProfilesResponse>('/model-profiles')
    return Array.isArray(data?.profiles) ? data : { profiles: [], defaultId: '' }
  } catch {
    return null
  }
}

/** 新增/更新档案；失败抛错（错误信息已由拦截器提取）。apiKey 留空时保留原值（更新语义）。 */
export async function saveModelProfile(profile: ModelProfile, setDefault = false): Promise<string> {
  const { data } = await http.post<{ status: string; id: string }>('/model-profiles', {
    ...profile,
    apiKey: profile.apiKey || undefined,
    setDefault,
  })
  return data.id
}

/** 启用/关闭档案；关闭默认档案时服务端会把默认指向上一个可用档案。不抛错 */
export async function setModelProfileEnabled(
  id: string,
  enabled: boolean,
): Promise<{ ok: boolean; error?: string; enabled?: boolean; defaultId?: string }> {
  try {
    const { data } = await http.put(`/model-profiles/${id}/enabled`, { enabled })
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '切换失败' }
  }
}

/** 删除档案；失败静默 */
export async function deleteModelProfile(id: string): Promise<void> {
  try {
    await http.delete(`/model-profiles/${id}`)
  } catch { /* ignore */ }
}

// ==================== 模型提供商（llm_providers） ====================

/** 提供商列表；失败返回空数组 */
export async function fetchModelProviders(): Promise<ModelProviderDto[]> {
  try {
    const { data } = await http.get<{ providers: ModelProviderDto[] }>('/model-providers-groups')
    return Array.isArray(data?.providers) ? data.providers : []
  } catch {
    return []
  }
}

/** 新增/更新提供商；失败抛错。name/color 留空服务端按注册表推导；凭证留空 = 保留原值。 */
export async function saveModelProvider(provider: Partial<ModelProviderDto> & { protocol: ModelProtocol; apiKey?: string; keyId?: string; secretKey?: string }): Promise<{ id: string; name: string; color?: string }> {
  const { data } = await http.post<{ status: string; id: string; name: string; color?: string }>(
    '/model-providers-groups',
    { ...provider, apiKey: provider.apiKey || undefined },
  )
  return { id: data.id, name: data.name, color: data.color }
}

/** 删除提供商；下面还挂有模型时失败（后端守卫），返回错误信息 */
export async function deleteModelProvider(id: string): Promise<{ ok: boolean; error?: string }> {
  try {
    const { data } = await http.delete<{ ok: boolean; error?: string }>(`/model-providers-groups/${id}`)
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '删除失败' }
  }
}

export interface ModelTestResult {
  ok: boolean
  reply?: string
  error?: string
}

/** 档案连通性测试（最小请求，15s 服务端超时） */
export async function testModelProfile(profile: ModelProfile): Promise<ModelTestResult> {
  const { data } = await http.post<ModelTestResult>('/model-profiles/test', profile)
  return data
}

// ==================== OpenAI 兼容端点模型发现（后端代理） ====================

/** 拉取模型清单；网络/HTTP 错误返回 ok:false。带 providerId 时端点与 Key 缺省由服务端从已存提供商带出 */
export async function discoverEndpointModels(baseUrl: string, apiKey: string, providerId?: string): Promise<DiscoverResult> {
  try {
    const { data } = await http.post<DiscoverResult>('/model-catalog/discover', { baseUrl, apiKey, providerId }, {
      timeout: 30_000,
    })
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '发现请求失败' }
  }
}


// ==================== 记忆管理 ====================

type MemoryFileKind = 'user-profile' | 'longterm'

/** 读取本机记忆文件（USER.md / MEMORY.md）；失败返回 null（UI 显示加载失败） */
export async function fetchMemoryFile(file: MemoryFileKind): Promise<MemoryFileState | null> {
  try {
    const { data } = await http.get<MemoryFileState>(`/memory/${file}`)
    return data
  } catch {
    return null
  }
}

/** 保存本机记忆文件（整体覆盖写）；不抛错，ok:false 时携带服务端原因（如超上限） */
export async function saveMemoryFile(
  file: MemoryFileKind,
  content: string,
): Promise<{ ok: boolean; error?: string; bytes?: number }> {
  try {
    const { data } = await http.put<{ ok: boolean; error?: string; bytes?: number }>(`/memory/${file}`, { content })
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '保存失败' }
  }
}

/** 共享记忆检索（query 为空只取启用状态）；失败返回 null */
export async function searchSharedMemories(query: string, limit = 8): Promise<SharedMemoriesResponse | null> {
  try {
    const { data } = await http.get<SharedMemoriesResponse>('/memories', {
      params: { query, limit },
    })
    return data
  } catch {
    return null
  }
}

/** 删除一条共享记忆；契约未实测，失败时 ok:false + 服务端原因（降级只读） */
export async function deleteSharedMemory(uri: string): Promise<{ ok: boolean; error?: string }> {
  try {
    const { data } = await http.delete<{ ok: boolean; error?: string }>('/memories', {
      params: { uri },
    })
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '删除失败' }
  }
}

/** 读取共享记忆连接配置（回显用；失败返回 null） */
export async function fetchSharedMemoryConfig(): Promise<SharedMemoryConfig | null> {
  try {
    const { data } = await http.get<SharedMemoryConfig>('/memory/shared/config')
    return data
  } catch {
    return null
  }
}

/** 保存共享记忆配置（直接落库生效，不做连通验证）；不抛错 */
export async function saveSharedMemoryConfig(
  input: SharedMemoryConfigInput,
): Promise<SharedMemoryConfigResult> {
  try {
    const { data } = await http.put<SharedMemoryConfigResult>('/memory/shared/config', input)
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '保存失败' }
  }
}

/** 只验证共享记忆连通性（不保存）；不抛错 */
export async function testSharedMemory(
  input: SharedMemoryConfigInput,
): Promise<SharedMemoryConfigResult> {
  try {
    const { data } = await http.post<SharedMemoryConfigResult>('/memory/shared/config/test', input)
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '连接测试失败' }
  }
}

// ==================== 技能管理 ====================

/** 已安装技能列表（失败返回 null） */
export async function fetchSkills(): Promise<SkillListResponse | null> {
  try {
    const { data } = await http.get<SkillListResponse>('/skills')
    return data
  } catch {
    return null
  }
}

/** 启用/禁用技能；不抛错 */
export async function setSkillEnabled(name: string, enabled: boolean): Promise<SkillMutationResponse> {
  try {
    const { data } = await http.put<SkillMutationResponse>(`/skills/${encodeURIComponent(name)}`, { enabled })
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '操作失败' }
  }
}

/** 上传安装技能（.zip 或 SKILL.md）；不抛错 */
export async function installSkill(file: File, overwrite: boolean): Promise<SkillInstallResult> {
  try {
    const form = new FormData()
    form.append('file', file)
    const { data } = await http.post<SkillInstallResult>('/skills/install', form, {
      params: { overwrite },
      headers: { 'Content-Type': 'multipart/form-data' },
      timeout: 180_000,
    })
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '安装失败' }
  }
}

/** 重新扫描技能目录；不抛错 */
export async function rescanSkills(): Promise<SkillMutationResponse> {
  try {
    const { data } = await http.post<SkillMutationResponse>('/skills/rescan')
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '重扫失败' }
  }
}

/** 设置默认技能（新会话未指定技能时自动套用；空数组=清空）；不抛错 */
export async function setDefaultSkills(names: string[]): Promise<SkillMutationResponse> {
  try {
    const { data } = await http.put<SkillMutationResponse>('/skills/defaults', { skills: names })
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '保存失败' }
  }
}

// ==================== MCP 管理 ====================

/** MCP 状态总览（失败返回 null） */
export async function fetchMcp(): Promise<McpOverview | null> {
  try {
    const { data } = await http.get<McpOverview>('/mcp')
    return data
  } catch {
    return null
  }
}

/** 粘贴导入 MCP（dryRun=true 只预览）；不抛错 */
export async function importMcpServers(input: {
  json: string
  target: 'user' | 'project'
  overwrite: boolean
  dryRun: boolean
}): Promise<McpImportResult> {
  try {
    const { data } = await http.post<McpImportResult>('/mcp/import', input)
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '导入失败' }
  }
}

/** 启用/禁用指定层级配置里的 MCP server（返回启停后的真实连接状态）；不抛错 */
export async function setMcpEnabled(
  name: string,
  enabled: boolean,
  target: 'user' | 'project',
): Promise<McpToggleResult> {
  try {
    const { data } = await http.put<McpToggleResult>(
      `/mcp/servers/${encodeURIComponent(name)}/enabled`,
      { enabled, target },
    )
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '启停失败' }
  }
}

/** 删除指定目标配置里的 MCP server；不抛错 */
export async function deleteMcpServer(
  name: string,
  target: 'user' | 'project',
): Promise<McpImportResult> {
  try {
    const { data } = await http.delete<McpImportResult>(`/mcp/servers/${encodeURIComponent(name)}`, {
      params: { target },
    })
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '删除失败' }
  }
}

/** 读取 server 的原始 JSON 定义（编辑预填用，含 args/env/headers 完整字段）；不抛错 */
export async function fetchMcpServerRaw(
  name: string,
  target: 'user' | 'project',
): Promise<{ ok: boolean; config?: Record<string, unknown>; error?: string } | null> {
  try {
    const { data } = await http.get<{ ok: boolean; config?: Record<string, unknown>; error?: string }>(
      `/mcp/servers/${encodeURIComponent(name)}/raw`,
      { params: { target } },
    )
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '读取失败' }
  }
}

/** 重载 MCP 配置（重读 mcp.json 并重建客户端）；不抛错 */
export async function reloadMcp(): Promise<McpOverview> {
  try {
    const { data } = await http.post<McpOverview>('/mcp/reload')
    return data
  } catch (e) {
    return {
      servers: [], total: 0, connected: 0, configPaths: {}, loadedAt: 0,
      ok: false, error: e instanceof Error ? e.message : '重载失败',
    }
  }
}

// ==================== 内嵌终端（PLAN-TERMINAL） ====================

/** 终端设置状态（失败返回 null） */
export interface TerminalStatusResult {
  ok: boolean
  enabled: boolean
}

/** 终端设置状态（失败返回 null） */
export async function fetchTerminalStatus(): Promise<TerminalStatusResult | null> {
  try {
    const { data } = await http.get<TerminalStatusResult>('/terminal/status')
    return data
  } catch {
    return null
  }
}

/** 开关内嵌终端总闸（即时生效：关闭后新建 WS 连接被拒）；不抛错 */
export async function setTerminalEnabled(enabled: boolean): Promise<ShellResult> {
  try {
    const { data } = await http.put<ShellResult>('/terminal/enabled', { enabled })
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '切换失败' }
  }
}

// ==================== 渠道（PLAN-CHANNEL-GATEWAY P1） ====================

/** 渠道状态（飞书）：启用/连接/凭证就绪/白名单/绑定列表 */
export interface FeishuChannelStatus {
  type: string
  enabled: boolean
  running: boolean
  credsReady: boolean
  appId: string
  allowedSenderIds: string[]
  allowedChatIds: string[]
  groupMention: boolean
  bindings: { channel_type: string; chat_id: string; session_id: string; created_at: number }[]
}

/** 渠道状态（失败返回 null） */
export async function fetchChannelStatus(): Promise<FeishuChannelStatus | null> {
  try {
    const { data } = await http.get<FeishuChannelStatus>('/channels/feishu')
    return data
  } catch {
    return null
  }
}

/** 保存飞书渠道配置并 diff 启停；secret 留空 = 不改 */
export async function saveChannelConfig(patch: {
  enabled: boolean
  appId: string
  appSecret?: string
  allowedSenderIds: string[]
  allowedChatIds: string[]
  groupMention?: boolean
}): Promise<{ ok: boolean; error?: string; running?: boolean }> {
  const { data } = await http.post('/channels/feishu', patch)
  return data
}

/** 解绑渠道会话 */
export async function unbindChannel(chatId: string): Promise<{ ok: boolean; error?: string }> {
  const { data } = await http.post('/channels/feishu/unbind', { chatId })
  return data
}

// ==================== 本地命令（本地工具） ====================

/** 本地命令状态（失败返回 null） */
export async function fetchShellStatus(): Promise<ShellStatus | null> {
  try {
    const { data } = await http.get<ShellStatus>('/tools/shell')
    return data
  } catch {
    return null
  }
}

/** 切换本地命令模式（off/auto）；不抛错 */
export async function setShellMode(mode: string): Promise<ShellResult> {
  try {
    const { data } = await http.put<ShellResult>('/tools/shell/mode', { mode })
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '切换失败' }
  }
}

/** 切换 Windows shell（auto/bash/powershell/cmd/自定义可执行文件路径）；不抛错 */
export async function setShellChoice(shell: string): Promise<ShellResult> {
  try {
    const { data } = await http.put<ShellResult>('/tools/shell/shell', { shell })
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '切换失败' }
  }
}

/**
 * 修改本地命令单次执行上限秒数（运行时可配，下一轮即生效）；不抛错。
 *
 * 长任务（全量构建/全量测试）常超 120s，上限与外层工具预算联动：
 * 上限太小会在命令跑完前被掐断。
 */
export async function setShellMaxTimeoutSeconds(maxTimeoutSeconds: number): Promise<ShellResult> {
  try {
    const { data } = await http.put<ShellResult>('/tools/shell/max-timeout-seconds', { maxTimeoutSeconds })
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '保存失败' }
  }
}

/** 开关本地命令总闸（即时生效）；不抛错 */
export async function setShellEnabled(enabled: boolean): Promise<ShellResult> {  try {
    const { data } = await http.put<ShellResult>('/tools/shell/enabled', { enabled })
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '切换失败' }
  }
}

/** 整体替换允许目录列表；不抛错，失败时携带服务端原因 */
export async function setShellDirs(dirs: string[]): Promise<ShellResult> {
  try {
    const { data } = await http.put<ShellResult>('/tools/shell/dirs', { dirs })
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '保存失败' }
  }
}

/** 确认/拒绝待执行的命令；不抛错。allowRound=true 且 approve=true 时额外发放「本轮全部放行」通行证。 */
export async function settleShellConfirm(confirmId: string, approve: boolean, allowRound = false): Promise<ShellResult> {
  try {
    const { data } = await http.post<ShellResult>(`/tools/shell/${encodeURIComponent(confirmId)}`, { approve, allowRound })
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '回执失败' }
  }
}

/** 清空本地命令执行历史；不抛错 */
export async function clearShellHistory(): Promise<ShellResult> {
  try {
    const { data } = await http.delete<ShellResult>('/tools/shell/history')
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '清空失败' }
  }
}

/** 本地命令执行历史；失败返回空列表 */
export async function fetchShellHistory(limit = 20): Promise<ShellHistoryItem[]> {
  try {
    const { data } = await http.get<ShellResult>('/tools/shell/history', { params: { limit } })
    return data.items || []
  } catch {
    return []
  }
}

// ==================== Agent 回合（中断横幅） ====================

/** 查询会话 24h 内最近一次被中断的回合（无则 null）；不抛错 */
export async function fetchLastInterruptedTurn(sessionId: string): Promise<InterruptedTurn | null> {
  try {
    const { data } = await http.get<{ ok: boolean; turn: InterruptedTurn | null }>(
      `/sessions/${encodeURIComponent(sessionId)}/turns/latest`,
    )
    return data.turn ?? null
  } catch {
    return null
  }
}

// ==================== 联网工具（网页抓取 + 搜索引擎） ====================

/** 联网工具状态（失败返回 null） */
export async function fetchWebToolsStatus(): Promise<WebToolsStatus | null> {
  try {
    const { data } = await http.get<WebToolsStatus>('/tools/web')
    return data
  } catch {
    return null
  }
}

/** 开关网页抓取总闸（即时生效）；不抛错 */
export async function setWebFetchEnabled(enabled: boolean): Promise<WebToolsResult> {
  try {
    const { data } = await http.put<WebToolsResult>('/tools/web/fetch/enabled', { enabled })
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '切换失败' }
  }
}

/** 开关 Jina Reader 降级（关闭后绝不向 r.jina.ai 发送 URL）；不抛错 */
export async function setWebFetchJina(enabled: boolean): Promise<WebToolsResult> {
  try {
    const { data } = await http.put<WebToolsResult>('/tools/web/fetch/jina', { enabled })
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '切换失败' }
  }
}

/** 切换搜索引擎（searxng/tavily）；不抛错 */
export async function setWebSearchProvider(provider: string): Promise<WebToolsResult> {
  try {
    const { data } = await http.put<WebToolsResult>('/tools/web/search/provider', { provider })
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '切换失败' }
  }
}

/** 保存/清除 Tavily API key（空串 = 清除）；不抛错 */
export async function setWebTavilyKey(apiKey: string): Promise<WebToolsResult> {
  try {
    const { data } = await http.put<WebToolsResult>('/tools/web/search/tavily-key', { apiKey })
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '保存失败' }
  }
}

// ==================== 运行环境 ====================

/** 应用版本（轻量就绪端点，侧边栏/关于弹窗用）；失败返回 null，不拿假版本充数 */
export async function fetchAppVersion(): Promise<string | null> {
  try {
    const { data } = await http.get<RuntimeReadyInfo>('/runtime/ready')
    const v = data?.version?.trim()
    return v ? v : null
  } catch {
    return null
  }
}

/** 运行环境快照；失败返回 null */
export async function fetchRuntimeInfo(): Promise<RuntimeInfo | null> {
  try {
    const { data } = await http.get<RuntimeInfo>('/runtime')
    return data
  } catch {
    return null
  }
}

/** 切换日志输出目录（空字符串 = 恢复默认）；不抛错 */
export async function setLogDir(dir: string): Promise<LogDirResult> {
  try {
    const { data } = await http.put<LogDirResult>('/runtime/logs/dir', { dir })
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '切换失败' }
  }
}

// ==================== 存储目录（2026-12-11 设置页热切） ====================

export interface StoragePathInfo {
  ok: boolean
  /** 当前存储根（附件/媒体/记忆/消息副本/files 映射） */
  current: string
  /** yml/env 兜底值（恢复默认的目标） */
  fallback: string
  /** 用户是否在设置页定制过 */
  customized: boolean
  migration: StorageMigrationStatus
}

export interface StorageMigrationStatus {
  state: 'idle' | 'running' | 'done' | 'error'
  copiedFiles: number
  from: string | null
  to: string | null
  startedAt: number
  error: string | null
}

export interface StoragePathResult {
  ok: boolean
  current?: string
  error?: string
}

/** 读取当前存储目录配置；失败返回 null */
export async function fetchStoragePath(): Promise<StoragePathInfo | null> {
  try {
    const { data } = await http.get<StoragePathInfo>('/runtime/storage-path')
    return data
  } catch {
    return null
  }
}

/** 直接切换存储根（仅接受空目录）；不抛错 */
export async function setStoragePath(path: string): Promise<StoragePathResult> {
  try {
    const { data } = await http.put<StoragePathResult>('/runtime/storage-path', { path })
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '切换失败' }
  }
}

/** 恢复默认存储根（yml/env 值）；不抛错 */
export async function resetStoragePath(): Promise<StoragePathResult> {
  try {
    const { data } = await http.post<StoragePathResult>('/runtime/storage-path/reset')
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '恢复失败' }
  }
}

/** 启动迁移：后台把当前根整树拷入目标后自动切换；不抛错 */
export async function migrateStoragePath(path: string): Promise<StoragePathResult & { state?: string }> {
  try {
    const { data } = await http.post<StoragePathResult & { state?: string }>('/runtime/storage-path/migrate', { path })
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '迁移启动失败' }
  }
}

/** 迁移进度轮询；失败返回 null */
export async function fetchMigrationStatus(): Promise<StorageMigrationStatus | null> {
  try {
    const { data } = await http.get<StorageMigrationStatus>('/runtime/storage-path/migration-status')
    return data
  } catch {
    return null
  }
}

// ==================== 开机自启 ====================

/** 开机自启状态（失败返回 null；supported=false = 非桌面安装版） */
export async function fetchAutoStartStatus(): Promise<AutoStartStatus | null> {
  try {
    const { data } = await http.get<AutoStartStatus>('/app/autostart')
    return data
  } catch {
    return null
  }
}

/** 开关开机自启（幂等；开启后下次登录静默启动到托盘）；不抛错 */
export async function setAutoStartEnabled(enabled: boolean): Promise<AutoStartResult> {
  try {
    const { data } = await http.put<AutoStartResult>('/app/autostart/enabled', { enabled })
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '切换失败' }
  }
}

// ==================== 服务监听 ====================

/** 服务监听状态（绑定范围 + 端口；失败返回 null） */
export async function fetchNetworkStatus(): Promise<NetworkStatus | null> {
  try {
    const { data } = await http.get<NetworkStatus>('/app/network')
    return data
  } catch {
    return null
  }
}

/** 切换服务监听范围（local=仅本机 / lan=局域网）；绑定地址重启后生效；不抛错 */
export async function setNetworkMode(mode: 'local' | 'lan'): Promise<NetworkModeResult> {
  try {
    const { data } = await http.put<NetworkModeResult>('/app/network/mode', { mode })
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '切换失败' }
  }
}

// ==================== 场景：美团领券 ====================

/** 领券状态总览（场景中心面板）；失败返回 null */
export async function fetchCouponStatus(): Promise<CouponStatus | null> {
  try {
    const { data } = await http.get<CouponStatus>('/coupon/status')
    return data
  } catch {
    return null
  }
}

/** 近 N 天领券记录；失败返回空列表 */
export async function fetchCouponRecords(days = 15): Promise<CouponRecordItem[]> {
  try {
    const { data } = await http.get<CouponRecordsResponse>('/coupon/records', { params: { days } })
    return data.items || []
  } catch {
    return []
  }
}

/** 开关领券总闸（即时生效）；不抛错 */
export async function setCouponEnabled(enabled: boolean): Promise<CouponEnabledResult> {
  try {
    const { data } = await http.put<CouponEnabledResult>('/coupon/enabled', { enabled: String(enabled) })
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '切换失败' }
  }
}

// ==================== 提示词模板 ====================

/** 拉取模板用户增量（自定义/内置覆盖/隐藏标记）；失败返回空列表（前端按内置默认展示） */
export async function fetchPromptTemplates(): Promise<StoredPromptTemplate[]> {
  try {
    const { data } = await http.get<PromptTemplatesResponse>('/prompt-templates')
    return Array.isArray(data.templates) ? data.templates : []
  } catch {
    return []
  }
}

/** 覆盖写模板用户增量（全量 PUT）；返回服务端规范化后的列表 */
export async function savePromptTemplates(templates: StoredPromptTemplate[]): Promise<PromptTemplatesSaveResult> {
  try {
    const { data } = await http.put<PromptTemplatesSaveResult>('/prompt-templates', { templates })
    return data
  } catch (e) {
    return { ok: false, error: e instanceof Error ? e.message : '模板保存失败' }
  }
}

// ==================== 媒体 Provider 多实例（PLAN-MEDIA-UI） ====================

/** 通用错误归一：服务端 error 字段优先 */
function mediaErr(e: unknown): string {
  return e instanceof Error ? e.message : '操作失败'
}

/** 媒体 provider 实例列表（apiKey 已打码；失败返回 null） */
export async function fetchMediaProviders(): Promise<MediaProvidersResponse | null> {
  try {
    const { data } = await http.get<MediaProvidersResponse>('/media/providers')
    return data
  } catch {
    return null
  }
}

/** 新增实例；不抛错 */
export async function createMediaProvider(body: Partial<MediaProviderDto>): Promise<MediaProvidersResponse | null> {
  try {
    const { data } = await http.post<MediaProvidersResponse>('/media/providers', body)
    return data
  } catch (e) {
    throw new Error(mediaErr(e))
  }
}

/** 修改实例（apiKey 空/打码 = 保留原值）；错误经 Error 抛出由调用方展示 */
export async function updateMediaProvider(id: string, body: Partial<MediaProviderDto>): Promise<MediaProvidersResponse | null> {
  const { data } = await http.put<MediaProvidersResponse>(`/media/providers/${encodeURIComponent(id)}`, body)
  return data
}

/** 启停实例；不抛错 */
export async function setMediaProviderEnabled(id: string, enabled: boolean): Promise<MediaMutationResult> {
  try {
    await http.put(`/media/providers/${encodeURIComponent(id)}/enabled`, { enabled })
    return { ok: true }
  } catch (e) {
    return { ok: false, error: mediaErr(e) }
  }
}

/** 删除实例；不抛错 */
export async function deleteMediaProvider(id: string): Promise<MediaMutationResult> {
  try {
    await http.delete(`/media/providers/${encodeURIComponent(id)}`)
    return { ok: true }
  } catch (e) {
    return { ok: false, error: mediaErr(e) }
  }
}

/** 在线测试（真实最小生成请求；失败也返回结果体） */
export async function testMediaProvider(id: string): Promise<MediaProviderTestResult | null> {
  try {
    const { data } = await http.post<MediaProviderTestResult>(`/media/providers/${encodeURIComponent(id)}/test`, {}, { timeout: 180_000 })
    return data
  } catch (e) {
    return { success: false, durationMs: 0, error: mediaErr(e) }
  }
}

/** 媒体能力级设置（失败返回 null） */
export async function fetchMediaSettings(): Promise<MediaSettingsDto | null> {
  try {
    const { data } = await http.get<MediaSettingsDto>('/media/settings')
    return data
  } catch {
    return null
  }
}

/** 保存媒体能力级设置（返回保存后的值；失败返回 null） */
export async function putMediaSettings(patch: Partial<MediaSettingsDto>): Promise<MediaSettingsDto | null> {
  try {
    const { data } = await http.put<MediaSettingsDto>('/media/settings', patch)
    return data
  } catch (e) {
    throw new Error(mediaErr(e))
  }
}

// ==================== SearXNG 连接 + Agent 参数（PLAN-MEDIA-UI R3） ====================

/** SearXNG 连接设置（失败返回 null） */
export async function fetchSearxngSettings(): Promise<SearxngSettingsDto | null> {
  try {
    const { data } = await http.get<SearxngSettingsDto>('/tools/web/searxng')
    return data
  } catch {
    return null
  }
}

/** 保存 SearXNG 连接（返回保存后的值；错误经 Error 抛出） */
export async function putSearxngSettings(patch: Partial<SearxngSettingsDto>): Promise<SearxngSettingsDto> {
  const { data } = await http.put<SearxngSettingsDto>('/tools/web/searxng', patch)
  return data
}

/** Agent 参数（失败返回 null） */
export async function fetchAgentTuning(): Promise<AgentTuningDto | null> {
  try {
    const { data } = await http.get<AgentTuningDto>('/runtime/agent-tuning')
    return data
  } catch {
    return null
  }
}

/** 保存 Agent 参数（返回保存后的值；错误经 Error 抛出） */
export async function putAgentTuning(patch: Record<string, unknown>): Promise<AgentTuningDto> {
  const { data } = await http.put<AgentTuningDto>('/runtime/agent-tuning', patch)
  return data
}

/** 斜杠命令元数据（后端目录下发，前端按 clientAction 本地分发）。 */
export interface SlashCommand {
  name: string
  command: string
  label: string
  description: string
  category: string
  icon: string
  clientAction: string
  arg?: string
}

/** 拉取斜杠命令目录（q=前缀过滤；省略返回全量）。 */
export async function fetchSlashCommands(q?: string): Promise<SlashCommand[]> {
  const { data } = await http.get<{ commands: SlashCommand[] }>('/slash/commands', {
    params: q ? { q } : undefined,
  })
  return data.commands
}

/** 定时任务（PLAN-CAPABILITY-UPGRADES 一）。 */
export interface CronJobView {
  id: string
  name: string
  scheduleSpec: string
  sessionId: string
  prompt: string
  taskType: 'TEXT' | 'AGENT'
  modelId?: string
  enabled: boolean
  lastRunAt: number
  lastStatus: string
  lastError: string
  createdAt: number
}

export async function fetchCronJobs(sessionId?: string): Promise<CronJobView[]> {
  const { data } = await http.get<{ jobs: CronJobView[] }>('/cron/jobs', {
    params: sessionId ? { sessionId } : undefined,
  })
  return data.jobs
}

export async function createCronJob(input: {
  name: string
  scheduleSpec: string
  sessionId: string
  prompt: string
  taskType: string
}): Promise<{ ok: boolean; job?: CronJobView; error?: string }> {
  const { data } = await http.post('/cron/jobs', input)
  return data
}

/** 编辑任务字段（名称/触发描述/类型/投递内容）；绑定会话创建后不可改。 */
export async function updateCronJob(id: string, input: {
  name: string
  scheduleSpec: string
  prompt: string
  taskType: string
}): Promise<{ ok: boolean; job?: CronJobView; error?: string }> {
  const { data } = await http.put(`/cron/jobs/${encodeURIComponent(id)}`, input)
  return data
}

export async function setCronJobEnabled(id: string, enabled: boolean): Promise<{ ok: boolean; error?: string }> {
  const { data } = await http.put(`/cron/jobs/${encodeURIComponent(id)}/enabled`, { enabled })
  return data
}

export async function runCronJobNow(id: string): Promise<{ ok: boolean; error?: string }> {
  const { data } = await http.post(`/cron/jobs/${encodeURIComponent(id)}/run`)
  return data
}

export async function deleteCronJob(id: string): Promise<{ ok: boolean; error?: string }> {
  const { data } = await http.delete(`/cron/jobs/${encodeURIComponent(id)}`)
  return data
}

// ==================== 用量统计（PLAN-USAGE-STATS） ====================

/** LLM 调用明细行（llm_call_stats 列名直传）。 */
export interface StatsLlmCallRow {
  ts: number
  provider: string | null
  protocol: string | null
  model: string | null
  thinking_enabled: number
  reasoning_effort: string | null
  duration_ms: number
  input_tokens: number | null
  output_tokens: number | null
  cached_tokens: number | null
  reasoning_tokens: number | null
  total_tokens: number | null
  success: number
  error: string | null
}

/** 工具调用明细行（tool_call_stats 列名直传；mcp_server NULL=内置）。 */
export interface StatsToolCallRow {
  ts: number
  session_id: string | null
  tool_name: string
  mcp_server: string | null
  duration_ms: number | null
  success: number
  error: string | null
}

export interface StatsDayRow { day: string; in_tokens: number; out_tokens: number; cached_tokens: number; calls: number }
export interface StatsToolDayRow { day: string; calls: number; fails: number }
export interface StatsModelRow {
  model: string; provider: string; calls: number; fails: number
  in_tokens: number; out_tokens: number; cached_tokens: number; avg_ms: number
}
export interface StatsProviderRow { provider: string; calls: number; in_tokens: number; out_tokens: number; cached_tokens: number }
export interface StatsEffortRow { thinking_on: number; effort: string | null; calls: number; out_tokens: number; avg_ms: number }
export interface StatsToolRankRow {
  tool: string; mcp_server: string | null; calls: number; fails: number
  avg_ms: number; max_ms: number; total_ms: number
}
export interface StatsServerRow { server: string; calls: number; fails: number; avg_ms: number }
export interface StatsLlmMetrics {
  calls: number; fails: number; in_tokens: number; out_tokens: number
  cached_tokens: number; reasoning_tokens: number; thinking_on: number
  avg_ms: number; max_ms: number
}
export interface StatsToolMetrics { calls: number; fails: number; avg_ms: number; max_ms: number }

export interface StatsDashboard {
  rangeDays: string
  /** 趋势图粒度：day=按天（7/30/全部），hour=按小时（今天=最近 24 小时视图）；
   *  hour 粒度时 llmTrend/toolTrend 的 day 字段为两位小时串（'00'-'23'）。 */
  trendGranularity?: 'hour' | 'day'
  fromTs: number
  earliestTs: number | null
  llm: StatsLlmMetrics
  tool: StatsToolMetrics
  /** P95 耗时（最近邻秩法；范围内无数据为 null）。 */
  llmP95Ms: number | null
  toolP95Ms: number | null
  llmTrend: StatsDayRow[]
  toolTrend: StatsToolDayRow[]
  byModel: StatsModelRow[]
  byProvider: StatsProviderRow[]
  effortSplit: StatsEffortRow[]
  toolRanking: StatsToolRankRow[]
  toolByServer: StatsServerRow[]
  recentLlm: StatsLlmCallRow[]
  recentTools: StatsToolCallRow[]
}

/** 仪表盘一次拉齐（时间范围 days：1/7/30/all）。 */
export async function fetchStatsDashboard(days: string): Promise<StatsDashboard> {
  const { data } = await http.get('/stats/dashboard', { params: { days } })
  return data
}

/** LLM 调用明细分页（时间倒序）。 */
export async function fetchStatsLlmCalls(days: string, limit = 200, offset = 0): Promise<{ items: StatsLlmCallRow[] }> {
  const { data } = await http.get('/stats/llm-calls', { params: { days, limit, offset } })
  return data
}

/** 工具调用明细分页（时间倒序）。 */
export async function fetchStatsToolCalls(days: string, limit = 200, offset = 0): Promise<{ items: StatsToolCallRow[] }> {
  const { data } = await http.get('/stats/tool-calls', { params: { days, limit, offset } })
  return data
}

/** hooks.json 状态总览（计数/配置路径/两级配置原文/lastError）；失败返回 null。 */
export async function fetchHooksStatus(): Promise<HooksStatus | null> {
  try {
    const { data } = await http.get<HooksStatus>('/hooks')
    return data
  } catch {
    return null
  }
}

/** 热重载 hooks.json（免重启）；失败返回 { ok:false }。 */
export async function reloadHooks(): Promise<HooksReloadResult> {
  try {
    const { data } = await http.post<HooksReloadResult>('/hooks/reload')
    return data
  } catch {
    return { ok: false, error: '重载失败：无法连接后端服务' }
  }
}

/** 单事件干跑（真实执行命中的 hook 命令，返回合并决策）；失败返回 { ok:false }。 */
export async function testHook(body: {
  event: string
  subject?: string
  input?: unknown
  prompt?: string
}): Promise<HooksTestResult> {
  try {
    const { data } = await http.post<HooksTestResult>('/hooks/test', body)
    return data
  } catch {
    return { ok: false, error: '干跑失败：无法连接后端服务' }
  }
}

/** A2A 只读状态（PLAN-A2A：设置页与渠道同组的 A2A 面板） */
export interface A2aStatus {
  enabled: boolean
  protocolVersion: string
  url: string
  agentCardUrl: string
  skillCount: number
  taskCount: number
}

/** 拉 A2A 状态；失败返回 null。 */
export async function fetchA2aStatus(): Promise<A2aStatus | null> {
  try {
    const { data } = await http.get<A2aStatus>('/a2a/status')
    return data
  } catch {
    return null
  }
}

/** 入站 peer（对端凭证）元信息（PLAN-A2A-V1 #9）：不含 token 明文。 */
export interface A2aPeer {
  name: string
  enabled: number
  rate_limit_per_min: number
  created_at: number
  last_used_at: number | null
}

/** 出站对端（PLAN-A2A-V1 #15）。 */
export interface A2aOutboundPeer {
  name: string
  url: string
  token: string | null
  tenant: string | null
  enabled: number
  capabilities: string | null
}

/** 拉入站 peer 列表。 */
export async function fetchA2aPeers(): Promise<A2aPeer[]> {
  const { data } = await http.get<{ ok: boolean; peers: A2aPeer[] }>('/a2a/peers')
  return data.peers ?? []
}

/** 新建入站 peer：明文 token 只在此返回一次，务必当场复制。 */
export async function createA2aPeer(
  name: string,
  rateLimitPerMin = 60
): Promise<{ ok: boolean; token?: string; error?: string }> {
  try {
    const { data } = await http.post<{ ok: boolean; token?: string; error?: string }>('/a2a/peers', {
      name,
      rateLimitPerMin
    })
    return data
  } catch {
    return { ok: false, error: '创建失败：无法连接后端服务' }
  }
}

/** 吊销入站 peer（token 立即失效）。 */
export async function deleteA2aPeer(name: string): Promise<boolean> {
  try {
    const { data } = await http.delete<{ ok: boolean }>(`/a2a/peers/${encodeURIComponent(name)}`)
    return !!data.ok
  } catch {
    return false
  }
}

/** 拉出站对端列表。 */
export async function fetchA2aOutboundPeers(): Promise<A2aOutboundPeer[]> {
  const { data } = await http.get<{ ok: boolean; peers: A2aOutboundPeer[] }>('/a2a/outbound-peers')
  return data.peers ?? []
}

/** 新增/更新出站对端。 */
export async function upsertA2aOutboundPeer(body: {
  name: string
  url: string
  token?: string
  tenant?: string
  capabilities?: string
}): Promise<{ ok: boolean; error?: string }> {
  try {
    const { data } = await http.post<{ ok: boolean; error?: string }>('/a2a/outbound-peers', body)
    return data
  } catch {
    return { ok: false, error: '保存失败：无法连接后端服务' }
  }
}

/** 删除出站对端。 */
export async function deleteA2aOutboundPeer(name: string): Promise<boolean> {
  try {
    const { data } = await http.delete<{ ok: boolean }>(`/a2a/outbound-peers/${encodeURIComponent(name)}`)
    return !!data.ok
  } catch {
    return false
  }
}
