import { create } from 'zustand'
import type { ChatRequest, CompactionNotice, ConfirmRequest, InterjectionTicket, LessonCandidate, Message, SubagentRun, TodoBatch, ToolCall, TurnSegment } from '../types'
import { splitThink } from '../utils/splitThink'
import {
  archiveProject as archiveProjectApi,
  createProject,
  deleteProject,
  fetchActiveStreams,
  fetchLessonPending,
  fetchPresenceCount,
  fetchProjects,
  fetchServerSessions,
  fetchSessionMessages,
  fetchSessionTodos,
  generateSessionTitle,
  getConfig,
  pushSessionMessages,
  pushSessionMessagesBeacon,
  putConfig,
  putSessionMeta,
  restoreProject as restoreProjectApi,
  setSessionArchived,
  setSessionPinned,
  suggestPrompts,
  updateProject,
  fetchArchivedProjects,
  type ActiveStream,
  type ProjectDto,
} from '../api/client'

/** 生成简单唯一 ID */
const uid = () => `${Date.now()}-${Math.random().toString(36).slice(2, 8)}`

/**
 * 首条消息 → 标题兜底：优先在句子边界收尾，避免半截句；窗口 36 字。
 * 仅在 LLM 标题生成前的短暂窗口展示（以及 LLM 不可用时的最终兜底）。
 */
function deriveTitle(text: string, max = 36): string {
  const s = (text ?? '').replace(/\s+/g, ' ').trim()
  if (!s) return ''
  const window = s.length <= max ? s : s.slice(0, max)
  let cut = -1
  for (const ch of ['。', '！', '？', '；', '，', ',', ';']) {
    const i = window.lastIndexOf(ch)
    if (i > cut) cut = i
  }
  if (cut >= 12) return window.slice(0, cut + 1)
  return s.length <= max ? s : window + '…'
}

/** 已发起过标题生成的会话（进程内去重，不持久化） */
const titleTried = new Set<string>()

const SESSIONS_KEY = 'chat-demo-sessions'
const MSGS_KEY_PREFIX = 'chat-demo-msgs-'
/** 观看端发件箱旁挂持久化：sessionId → 排队请求（PLAN-MULTI-CLIENT-SESSION R3，防刷新丢失） */
const OUTBOX_KEY_PREFIX = 'chat-demo-outbox-'
/** 发件箱容量上限（plan §6.1）：满员入队时挤掉最早一条 */
const OUTBOX_CAPACITY = 5
/** 正在生成的会话表：sessionId → 开始时间戳（跨标签页共享，驱动侧边栏"聊天中"动效） */
const STREAMING_KEY = 'chat-demo-streaming'
/** 用户已叫停的会话表：sessionId → 叫停时间戳（跨标签页+跨刷新共享）；
 *  后端余热生成期间，旧活跃流不得驱动 spinner/「正在思考」/自动接入 */
const DISMISSED_KEY = 'chat-demo-dismissed-streams'
const DISMISSED_TTL_MS = 24 * 3600_000
/** 自动续跑段数（sessionId → 已续段数；持久化，刷新页面不得把上限清零重来） */
const AUTO_RESUME_KEY = 'himate-auto-resume-counts'
/** 每会话选用的模型档案 id（sessionId → 档案 id；空串=服务端默认模型） */
const ACTIVE_MODELS_KEY = 'himate-active-models'
/** 每会话选用的推理强度（sessionId → 档位；空串=模型默认） */
const ACTIVE_EFFORTS_KEY = 'himate-active-efforts'
const ACTIVE_CHAT_MODES_KEY = 'himate-active-chat-modes'
/** 每会话指定的技能名（sessionId → 技能名数组；空数组=未指定） */
const ACTIVE_SKILLS_KEY = 'himate-active-skills'
/** streaming 标记的过期时间：标签页崩溃残留的标记最多保留 10 分钟 */
const STREAMING_TTL_MS = 10 * 60 * 1000
/** 压缩提示的兜底过期时间：流被掐断导致收不到 compacted/compaction_failed 时自动清除 */
export const COMPACTION_TTL_MS = 2 * 60 * 1000

/**
 * 过滤「用户已叫停」的旧活跃流：停止按钮只断开观看、后端生成继续到自然结束，
 * 服务端 activeStreams 会一直列着该会话——不经此过滤，侧栏 spinner 与顶栏
 * 「正在思考」会在用户叫停后仍然转动。新起的流 startedAt 晚于叫停时刻，自然恢复显示。
 */
export function visibleActiveStreams(s: {
  activeStreams: ActiveStream[]
  dismissedStreams: Record<string, number>
}): ActiveStream[] {
  const d = s.dismissedStreams
  if (!d) return s.activeStreams
  const ids = Object.keys(d)
  if (ids.length === 0) return s.activeStreams
  return s.activeStreams.filter((a) => d[a.sessionId] === undefined || a.startedAt > d[a.sessionId])
}

export interface SessionMeta {
  id: string
  title: string
  updatedAt: number
  /** 上次会话运行结束时刻（毫秒）：流结束/停止/异常断流统一在 setSessionStreaming(false) 落账。
   *  与 updatedAt（访问/改名/发消息都会 bump）解耦——侧栏行尾「xx 前」显示运行收尾时间，
   *  不是「最后访问时间」。旧数据缺省回落 updatedAt */
  runEndedAt?: number
  /** 创建时间（毫秒）；旧本地数据可能缺省，服务端合并时补齐 */
  createdAt?: number
  /** 标题来源：auto=兜底/首条消息，semantic=LLM 语义，user=用户重命名 */
  titleSource?: 'auto' | 'semantic' | 'user'
  /** 归属项目 id；null/缺省 = 未分组 */
  projectId?: string | null
  /** 已归档（原「删除」语义：隐藏不删，可恢复）；缺省 = 未归档 */
  archived?: boolean
  /** 已置顶（侧栏置顶分区，仅未归档会话可置顶）；缺省 = 未置顶 */
  pinned?: boolean
  /** 会话来源（服务端派生）：web=网页/本地，feishu=飞书渠道，a2a=A2A 协议；缺省按 web */
  source?: 'web' | 'feishu' | 'a2a'
}

/** 标题来源优先级（合并服务端会话时用）：user > semantic > auto */
function titleRank(source?: string): number {
  if (source === 'user') return 3
  if (source === 'semantic') return 2
  return 1
}

/** 会话来源归一：只认 web/feishu/a2a，其余（含 undefined）按 web */
function normalizeSource(source?: string): SessionMeta['source'] {
  return source === 'feishu' || source === 'a2a' ? source : 'web'
}

/** localStorage 安全读写（隐私模式降级为内存态） */
function lsGet<T>(key: string, fallback: T): T {
  try {
    const raw = localStorage.getItem(key)
    return raw ? (JSON.parse(raw) as T) : fallback
  } catch {
    return fallback
  }
}
function lsSet(key: string, value: unknown) {
  try { localStorage.setItem(key, JSON.stringify(value)) } catch { /* ignore */ }
}
function lsDel(key: string) {
  try { localStorage.removeItem(key) } catch { /* ignore */ }
}

/** 发件箱启动水合（PLAN-SESSION-BUSY-QUEUE 2.3）：outbox 此前只写不读——刷新即丢箱，
 *  「排队中」徽章却随消息持久化复活成悬死状态。此处扫 chat-demo-outbox-* 键恢复内存态；
 *  超期条目不在此丢弃（超时/叫停判定统一在 drainOutbox 出箱时做，徽章与箱内条目保持
 *  一一对应，永不悬死）；坏数据（非数组/非对象项）直接清键不救。 */
function hydrateOutbox(): Record<string, ChatRequest[]> {
  const out: Record<string, ChatRequest[]> = {}
  try {
    for (let i = 0; i < localStorage.length; i++) {
      const key = localStorage.key(i)
      if (!key || !key.startsWith(OUTBOX_KEY_PREFIX)) continue
      const sid = key.slice(OUTBOX_KEY_PREFIX.length)
      if (!sid) continue
      const box = lsGet<ChatRequest[] | null>(key, null)
      if (!Array.isArray(box) || box.length === 0) {
        lsDel(key)
        continue
      }
      // 逐项过滤：只保留看着像 ChatRequest 的对象（至少有 message 或 model 字段）
      const valid = box.filter((r) => r && typeof r === 'object')
      if (valid.length === 0) {
        lsDel(key)
        continue
      }
      out[sid] = valid
    }
  } catch { /* ignore：隐私模式/存储被禁时返回空箱 */ }
  return out
}

/** 初始化会话列表；无历史则从「草稿会话」起步（不落盘，首条消息才真正创建） */
function initSessions(): { list: SessionMeta[]; activeId: string; draft: SessionMeta | null } {
  const saved = lsGet<{ list: SessionMeta[]; activeId: string }>(SESSIONS_KEY, {
    list: [],
    activeId: '',
  })
  if (saved.list.length > 0 && saved.activeId) return { ...saved, draft: null }
  const first: SessionMeta = { id: uid(), title: '新会话', updatedAt: Date.now(), createdAt: Date.now(), titleSource: 'auto' }
  return { list: [], activeId: first.id, draft: first }
}

/** 从 localStorage 恢复当前会话消息；旧数据把 think 原文存在 content 里，加载时拆分迁移 */
function loadMessages(sessionId: string): Message[] {
  const msgs = lsGet<Message[]>(MSGS_KEY_PREFIX + sessionId, [])
  let changed = false
  const restored = msgs.map((m) => {
    let next = m
    // 旧数据把 think 原文存在 content 里，加载时拆分迁移
    if (next.role === 'assistant' && next.content?.includes('<' + 'think>')) {
      const { thinking, content } = splitThink(next.content, true)
      next = { ...next, content, thinking: thinking ? [{ id: `${next.id}-think`, text: thinking }] : [] }
      changed = true
    }
    // 落盘历史不该带流式态：上次没收到 done 就关页面会残留 isStreaming。
    // 真正在跑的流由 streamingSessions 标记并在进入会话时重新 join，不依赖这个字段。
    if (next.isStreaming) {
      next = { ...next, isStreaming: false }
      changed = true
    }
    // 旧单附件字段 → files 数组一次性迁移（渲染层优先读 files，回退旧字段）
    if (!next.files && (next.fileName || next.filePath)) {
      next = {
        ...next,
        files: [{
          name: next.fileName ?? next.filePath!,
          path: next.filePath ?? '',
          url: next.type === 'image' && next.filePath ? `/files/${next.filePath}` : next.fileUrl,
          kind: next.type === 'image' ? 'image' : 'doc',
        }],
      }
      changed = true
    }
    return next
  })
  // 同 id 去重自愈：addMessage 幂等守卫（观看端 join 重放复用发起端 id 曾无条件 append）
  // 生效前的存量双份，不清理会持续触发 React key 重复警告。保留首份——双份都被
  // updateMessage 按 id 同步改写，内容等价；changed 置位让干净数据写回 localStorage。
  const seen = new Set<string>()
  const deduped: Message[] = []
  for (const m of restored) {
    if (seen.has(m.id)) {
      changed = true
      continue
    }
    seen.add(m.id)
    deduped.push(m)
  }
  if (changed) lsSet(MSGS_KEY_PREFIX + sessionId, deduped)
  return deduped
}

interface ChatState {
  messages: Message[]
  sessionId: string
  /** 会话进入计数器：切换会话 +1，同会话重复点击也 +1——MessageList 靠它对「重新点击
   *  进入当前会话」无条件跳底（sessionId 不变时切会话 effect 不触发）。内存态 */
  sessionEnterTick: number
  sessions: SessionMeta[]
  /** 草稿会话：点过「新会话」但还没发出首条消息——不进 sessions 列表、不落服务端，首条消息发出时才转正（惰性创建） */
  draft: SessionMeta | null
  /** 每会话的消息缓存（后台会话的流式输出继续写入这里，切回即见） */
  messagesBySession: Record<string, Message[]>
  /** 每会话待确认队列（服务端权威 + SSE 即时入队；确认卡唯一数据源） */
  sessionConfirms: Record<string, ConfirmRequest[] | undefined>
  /** 各会话生成中的计数（含当前会话；任一>0 时全局 isProcessing=true） */
  busySessions: Record<string, number>
  /** 兼容保留：任一会话生成中即 true（全局动效用） */
  isProcessing: boolean
  /** 正在生成中的会话集合（本浏览器实时），值为开始时间戳 */
  streamingSessions: Record<string, number>
  /** 服务端活跃流列表（跨浏览器"聊天中"动效与自动接入），轮询刷新 */
  activeStreams: ActiveStream[]
  /** 会话连线窗口数（sessionId → TTL 内活跃窗口数，含本窗口）：3s 轮询刷新，顶栏徽章 */
  presenceCounts: Record<string, number>
  /** 观看端可靠发件箱（PLAN-MULTI-CLIENT-SESSION R3）：sessionId → 排队请求（≤5 条上限，
   *  随 localStorage 旁挂持久化防刷新丢失；流收尾后串行逐条发出） */
  pendingOutbox: Record<string, ChatRequest[] | undefined>
  /** viewer 被拦截的消息入箱并渲染「排队中」气泡 */
  enqueueOutbox: (sessionId: string, req: ChatRequest) => void
  /** 给用户消息挂「排队中」徽章（PLAN-SESSION-BUSY-QUEUE 2.1b/2.1c）：乐观气泡已上屏
   *  → 就地改 queued；无气泡（auto-resume 等调用方）→ 补一条。id 复用 clientUserMessageId。
   *  独立成 action 而非放调用方：判定「气泡是否存在」必须走 loadMessages 兜底（会话未加载
   *  时 messagesBySession 为空，调用方自判会误判为不存在 → addMessage 幂等 return →
   *  徽章丢失）。 */
  markUserQueued: (sessionId: string, req: ChatRequest) => void
  /** 取出最早排队请求（先进先出）；空箱返回 undefined */
  dequeueOutbox: (sessionId: string) => ChatRequest | undefined
  /** 用户已叫停的会话（sessionId → 叫停时刻毫秒）：旧活跃流不再驱动 spinner/「正在思考」，
   *  之后新起的流（startedAt 更晚）自然恢复显示。内存态，整页刷新即复位。 */
  dismissedStreams: Record<string, number>
  /** 每会话自动续跑已用段数（内存态，刷新即清——保守重新计数） */
  autoResumeCounts: Record<string, number>
  /** 每会话最近一次插话的 (messageId, round)，round 事件到达后消费标记 */
  /** 挂起插话票据表（PLAN-STOP-INTERJECT-QUEUE-UX A3 票据制）：每会话一条列表，
   *  多条插话各自带发出轮次与票据 id；round 事件到达时按发出轮 ≤ 当前轮逐条标记
   *  consumed 并出队——旧的单条结构下第 2 条插话会顶掉第 1 条，先发的永不标记 */
  lastInterjection: Record<string, { messageId: string; round: number; ticketId?: string }[]>
  /** plan 执行卡「稍后」忽略记录（sessionId → 已忽略的助手消息 id）：换回合自动失效（内存态） */
  planDismissed: Record<string, string>
  /** 忽略当前 plan 执行确认卡（PlanExecPanel「稍后」按钮） */
  dismissPlan: (sessionId: string, messageId: string) => void
  /** 记录「用户已叫停该会话」（停止按钮路径调用）；顺手清理超过一天的旧记录 */
  dismissStream: (sessionId: string) => void
  /** 自动续跑计数（PLAN-LONG-TASK）：BUDGET_EXHAUSTED 时 +1，达上限停止；手动发送重置 */
  bumpAutoResume: (sessionId: string) => number
  resetAutoResume: (sessionId: string) => void
  /** 插话追踪：发出时记 (messageId, round)；round 事件到达该轮后把消息标记为已注入 */
  markInterjected: (sessionId: string, messageId: string, round?: number, ticketId?: string) => void
  /** 插话上屏广播（interjected 事件）：观看端补插话气泡；插话端本地已有同票据气泡则幂等跳过 */
  addInterjectedMessage: (sessionId: string, text: string, round: number, ticketId?: string) => void
  /** 插话挂起自愈（KNOWN-ISSUE-INTERJECT-TAIL-RACE 兜底）：流已结束但气泡 5s 内既无 consumed 也无 undelivered → 标未送达 */
  markInterjectionsStuck: (sessionId: string) => void
  consumeInterjection: (sessionId: string, round: number) => void
  /** 插话未送达（interjection_undelivered 事件）：把匹配的气泡标记「未送达」供补发与展示 */
  markInterjectionsUndelivered: (sessionId: string, items: InterjectionTicket[]) => void
  /** 插话补发重发成功后摘除原插话气泡：防「插话 + 补发正式消息」同文本双份固化落盘（刷新后仍可见） */
  dropInterjected: (sessionId: string, text: string, ticketId?: string) => void
  /** 项目清单（活跃项目，会话分组），loadProjects 拉取 */
  projects: ProjectDto[]
  /** 已归档项目摘要（仅 id/name/会话数）：侧栏归档分组只露条目，不露会话 */
  archivedProjects: { id: string; name: string; sessionCount: number }[]
  loadProjects: () => Promise<void>
  createProject: (name: string, dirs?: string[], env?: Record<string, string>) => Promise<ProjectDto>
  editProject: (id: string, patch: { name?: string; dirs?: string[] | null; env?: Record<string, string> | null }) => Promise<void>
  removeProject: (id: string) => Promise<void>
  /** 归档项目：活跃列表移除、归档摘要入列；其下会话保留归属、入口隐藏（可整体恢复） */
  archiveProject: (id: string) => Promise<void>
  /** 恢复归档项目回项目列表 */
  restoreProject: (id: string) => Promise<void>
  /** 把会话移入/移出项目（null = 回落未分组）；本地即时生效并推送服务端 */
  assignSession: (id: string, projectId: string | null) => void
  /** 各会话选用的模型档案 id（会话隔离；空串=服务端默认模型） */
  sessionModels: Record<string, string>
  setSessionModel: (sessionId: string, id: string) => void
  /** 会话偏好（模型/强度/模式三表）防抖推送服务端 KV：localStorage 随桌面壳端口漂移可整库丢失，服务端是持久副本 */
  pushSessionPrefs: () => void
  /** 各会话选用的推理强度（会话隔离；空串=模型默认） */
  sessionEfforts: Record<string, string>
  setSessionEffort: (sessionId: string, effort: string) => void
  /** 会话级对话模式（ask/plan/craft；空串=craft）。仅存前端选择，服务端粘滞值随请求写回 */
  sessionChatModes: Record<string, string>
  setSessionChatMode: (sessionId: string, mode: string) => void
  /** 各会话指定的技能名（会话隔离；切会话不串，切回来还在）。空数组=未指定 */
  sessionSkills: Record<string, string[]>
  setSessionSkills: (sessionId: string, names: string[]) => void
  /** 回合结束后的快捷提示词推荐（messageId → 推荐词数组）；点击任一条或换回合即清除 */
  suggestionsByMessage: Record<string, string[]>
  setSuggestionsForMessage: (messageId: string, items: string[]) => void
  clearSuggestionsForMessage: (messageId: string) => void
  /** 回合结束时向服务端要推荐词（异步；失败静默不显示，不打断对话） */
  requestSuggestions: (sessionId: string, assistantMessageId: string) => void
  /** 各会话最近一次上下文压缩进度（sessionId → notice），顶栏提示用 */
  compactions: Record<string, CompactionNotice>
  /** 记录某会话的压缩进度（SSE notice 事件）；传 null 清除 */
  setCompaction: (sessionId: string, notice: Omit<CompactionNotice, 'receivedAt'> | null) => void
  /** 各会话最近一次 plan 存档提示（sessionId → notice）：与压缩提示分槽，避免互相顶掉
   *  （PLAN-PLAN-MODE-AUTOSAVE 复评：plan_saved 复用压缩槽时，压缩事件会把存档路径吞掉） */
  planNotices: Record<string, CompactionNotice>
  /** 记录某会话的 plan 存档提示；传 null 清除 */
  setPlanNotice: (sessionId: string, notice: Omit<CompactionNotice, 'receivedAt'> | null) => void
  /** 各会话待确认教训候选（sessionId → 候选列表；拉取为主，PLAN-LESSON-CONFIRM-LITE） */
  lessonCandidates: Record<string, LessonCandidate[]>
  /** 拉取某会话的待确认教训候选（失败静默返空）；候选处置后本地移除 */
  refreshLessonCandidates: (sessionId: string) => void
  /** 采纳/丢弃后本地移除一条候选（不再请求服务端） */
  removeLessonCandidate: (sessionId: string, id: number) => void
  /** 各会话任务清单（PLAN-TASK-RAIL：SSE todo 事件批次全量覆盖 + GET 读回恢复） */
  todosBySession: Record<string, TodoBatch[]>
  /** 写入某会话任务清单（全量替换语义，空批次数组也写） */
  setTodos: (sessionId: string, batches: TodoBatch[]) => void
  /** 待执行的重试：错误气泡按钮置入，InputArea（唯一 streamChat 持有方）消费后清除 */
  pendingRetry: { sessionId: string; messageId: string } | null
  requestRetry: (sessionId: string, messageId: string) => void
  clearPendingRetry: () => void
  /**
   * 把待确认的危险操作挂到某会话「正在运行的最新工具调用」上（工具行「等待确认」徽标）。
   * 卡片本体已改为输入框上方浮卡（ConfirmPanel），队列在 addSessionConfirm；
   * 找不到运行中的调用（断线重连丢帧）时不再落兜底槽——队列即数据源。
   */
  attachConfirm: (sessionId: string, request: ConfirmRequest) => void
  /** SSE confirm_required 即时入队（按 confirmId 去重） */
  addSessionConfirm: (sessionId: string, request: ConfirmRequest) => void
  /** 服务端待确认列表对账同步：服务端是唯一权威事实源，不在列表的项立即移除 */
  syncSessionConfirms: (sessionId: string, items: ConfirmRequest[]) => void
  /** 回执后立即出队（不等待下一轮对账） */
  removeSessionConfirm: (sessionId: string, confirmId: string) => void

  addMessage: (msg: Partial<Message> & { role: Message['role'] }, targetSessionId?: string) => string
  updateMessage: (id: string, patch: Partial<Message>, targetSessionId?: string) => void
  /** 删除某条消息（观看模式回退占位气泡用） */
  dropMessage: (id: string, targetSessionId?: string) => void
  addToolCall: (messageId: string, tool: ToolCall, targetSessionId?: string) => void
  updateToolCall: (messageId: string, toolId: string, patch: Partial<ToolCall>, targetSessionId?: string) => void
  /** 回复时间线尾插一段（tool/skill/text 段；useSSE 事件到达时写入）。
   *  text 段不单独落盘：紧随其后的 tool 段持久化会带上它，流结束的 updateMessage 再兜底一次。 */
  appendTimelineSegment: (messageId: string, seg: TurnSegment, targetSessionId?: string) => void
  /** 时间线 text 段按 id 原地更新（不存在则尾插）——旁白直播段用：首个 tool_call 之后
   *  的文本增量逐 delta 直播进过程区，气泡正文由渲染层 stripNarration 按时间线剥掉。
   *  不落盘（同 appendTimelineSegment 的 text 段口径）。 */
  upsertTimelineText: (messageId: string, seg: TurnSegment, targetSessionId?: string) => void
  /** 按 id 摘掉一个时间线段：旁白直播段在流收尾时移除（此时该段实为最终回答正文，
   *  留在气泡渲染即可）。不单独落盘——所有调用点紧随 updateMessage 持久化。 */
  removeTimelineSegment: (messageId: string, segId: string, targetSessionId?: string) => void
  /** 写入子代理过程明细（PLAN-SUBAGENT-VISUAL）：按子代理 id 合并 turns/tools。 */
  upsertSubagent: (messageId: string, run: SubagentRun, targetSessionId?: string) => void
  /** 回复时间线追加思考增量：末段是 thinking 就追加文本，否则新起一段（两条思考通道共用） */
  appendTimelineThinking: (messageId: string, delta: string, targetSessionId?: string) => void  /** 合并写入消息的已加载技能名（去重；skill 事件与 loadSkill 工具调用时写入） */
  mergeSkillsLoaded: (messageId: string, names: string[], targetSessionId?: string) => void
  setProcessing: (v: boolean, targetSessionId?: string) => void
  /** 标记/清除某会话的"生成中"状态（跨标签页可见） */
  setSessionStreaming: (sessionId: string, streaming: boolean) => void
  /** 轮询服务端活跃流列表（跨浏览器动效数据源） */
  refreshActiveStreams: () => Promise<void>
  /** 心跳并拉取某会话连线窗口数（/chat/presence：调用即续期本窗口在场） */
  refreshPresence: (sessionId: string) => Promise<void>
  /** 登录后补拉：合并服务端历史会话并定位上次活跃会话（登录前的首拉拿不到 token） */
  syncFromServer: () => Promise<void>
  /** 用首条用户消息更新会话标题 */
  touchSession: (userText: string) => void
  /** 用户重命名会话标题（titleSource=user，最高优先，不再被 LLM 标题覆盖） */
  renameSession: (sessionId: string, title: string) => void
  /** 首轮对话后让服务端 LLM 生成语义化标题并回填（每会话只试一次） */
  upgradeSessionTitle: (sessionId: string) => void
  /** 新建会话；projectId 可选——在项目下创建时自动归属该项目 */
  newSession: (projectId?: string | null) => void
  /** 修改当前草稿的归属项目（发送首条消息前可改；转正后归属即随首条消息落库） */
  setDraftProject: (projectId: string | null) => void
  switchSession: (id: string) => void
  removeSession: (id: string) => void
  /** 归档会话（「删除」按钮的新语义）：列表隐藏不删、可恢复；归档当前会话时自动切到最近未归档会话（全空转草稿） */
  archiveSession: (id: string) => void
  /** 恢复已归档会话（回到原归属分区） */
  restoreSession: (id: string) => void
  /** 置顶/取消置顶（开关式：按当前 pinned 取反）；已归档会话不可置顶 */
  togglePinned: (id: string) => void
  clearMessages: () => void
}

/** 持久化当前消息到所属会话 */
function persistMessages(sessionId: string, messages: Message[]) {
  lsSet(MSGS_KEY_PREFIX + sessionId, messages)
}

/** 服务端副本防抖推送队列（sessionId → 最新消息快照） */
const pendingPushes = new Map<string, Message[]>()
let pushTimer: ReturnType<typeof setTimeout> | undefined

/** 切换会话后补拉服务端副本的次数与基础间隔：发起端的终态副本 PUT 走「后端 done → SSE
 *  连接关闭 → 前端 flushMessagePushes → PUT 落库」长链路，「对话刚完毕就切过来」的观看
 *  窗口首次 GET 常早于它落库（2026-12-11 双窗口实测：LLM 完成 44ms 后观看端 joinStream
 *  已到，而 hub 对已结束流只回 done 不重放内容）——没有补拉的话界面停在旧副本直到手动
 *  刷新。立即一次 + 900ms/1800ms 两次补拉，覆盖约 2.7s 的终态在途窗口。 */
const HYDRATE_RETRY_MAX = 2
const HYDRATE_RETRY_BASE_MS = 900

/** 本地落盘防抖队列（sessionId → 最新消息快照）：流式 delta 每秒 10-30 帧，
 *  同步 stringify+localStorage 写全量消息会卡主线程（思考块多=timeline 巨大、
 *  气泡多=数组巨大，两因子相乘）；节流合并，flushMessagePushes 时一并落盘兜底 */
const pendingPersists = new Map<string, Message[]>()
let persistTimer: ReturnType<typeof setTimeout> | undefined

function flushPersists() {
  if (persistTimer !== undefined) {
    clearTimeout(persistTimer)
    persistTimer = undefined
  }
  for (const [sid, msgs] of pendingPersists) persistMessages(sid, msgs)
  pendingPersists.clear()
}

/** 服务端副本推送视图：剥掉流式态视图字段——落库即终态，残留 isStreaming 会在
 *  下次合并时把秒级计时器/呼吸动画挂在历史消息上（空闲 CPU 燃烧源，2026-12-09）。
 *  同时截断超大工具输出（首尾各 20KB + 标记）：完整原文在模型侧记忆/检查点里，
 *  落库副本只服务跨端展示与「复制最近输出」，不承担回溯（2026-12-23 性能审计 P0）。 */
const TOOL_OUTPUT_KEEP = 20_000
function pushView(msgs: Message[]): Message[] {
  return msgs.map((m) => {
    let out = m.isStreaming && !m.error ? { ...m, isStreaming: false } : m
    if (out.toolCalls?.some((t) => (t.output?.length ?? 0) > TOOL_OUTPUT_KEEP * 2)) {
      out = {
        ...out,
        toolCalls: out.toolCalls.map((t) =>
          (t.output?.length ?? 0) > TOOL_OUTPUT_KEEP * 2
            ? { ...t, output: truncateToolOutput(t.output!) }
            : t,
        ),
      }
    }
    return out
  })
}

function truncateToolOutput(s: string): string {
  const total = s.length
  const marker = `\n\n…[已截断，原始 ${total} 字符，完整内容在模型侧记忆/检查点]…\n\n`
  return s.slice(0, TOOL_OUTPUT_KEEP) + marker + s.slice(total - TOOL_OUTPUT_KEEP)
}

/** 本地落盘（800ms 合并）+ 调度服务端副本推送（600ms 合并，跨浏览器同步）。 */
function persistAndSync(sessionId: string, messages: Message[]) {
  pendingPersists.set(sessionId, messages)
  if (persistTimer === undefined) {
    persistTimer = setTimeout(flushPersists, 800)
  }
  pendingPushes.set(sessionId, messages)
  if (pushTimer) return
  pushTimer = setTimeout(() => {
    pushTimer = undefined
    for (const [sid, msgs] of pendingPushes) void pushSessionMessages(sid, pushView(msgs))
    pendingPushes.clear()
  }, 600)
}

/** 立即推送所有待推消息（流结束/页面隐藏时调用，避免终态被防抖吞掉）。
 *  本地落盘队列一并 flush：终态必须立刻写 localStorage，不等 800ms 定时器。 */
export function flushMessagePushes(useBeacon = false) {
  flushPersists()
  if (pushTimer) {
    clearTimeout(pushTimer)
    pushTimer = undefined
  }
  const entries = [...pendingPushes]
  pendingPushes.clear()
  for (const [sid, msgs] of entries) {
    if (useBeacon) pushSessionMessagesBeacon(sid, pushView(msgs))
    else void pushSessionMessages(sid, pushView(msgs))
  }
}

// 页面隐藏/卸载时兜底推送：浏览器会中断普通请求，这里走 keepalive
if (typeof window !== 'undefined') {
  window.addEventListener('pagehide', () => flushMessagePushes(true))
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'hidden') flushMessagePushes(true)
  })
}

/** 按 id 合并两端的消息（跨标签页同步用）：同 id 优先非流式/内容更完整的版本，按时间排序。 */
function mergeMessages(a: Message[], b: Message[]): Message[] {
  const map = new Map<string, Message>()
  for (const m of [...a, ...b]) {
    const prev = map.get(m.id)
    if (!prev) {
      map.set(m.id, m)
      continue
    }
    // isStreaming 分歧时优先「非流式」一侧（择优逻辑原有）：这里补一条纠偏——
    // 若两侧 content 相同长度（同源无新内容）仅一侧残留流式态，选非流式副本，
    // 防止"上次没收到 done"的残留把秒级计时器/呼吸动画永久挂在历史消息上（空闲 CPU 燃烧源）
    const better = prev.isStreaming !== m.isStreaming
      ? (m.isStreaming && m.content.length >= prev.content.length ? m : prev)
      : (m.content.length >= prev.content.length ? m : prev)
    // 残留流式态纠偏：择优结果仍带 isStreaming、但另一侧明确已结束时，把流式态降下来。
    // "上次没收到 done 就关窗口"的残留会让秒级计时器/呼吸动画永久挂在历史消息上
    //（空闲 CPU 燃烧源）；真流式时另一侧副本不会标记结束，不影响正常流式渲染
    // 引用保持（2026-12-09 切会话卡顿）：两副本同源（本机主存+服务端副本常态一致）时
    // 保留 prev 原引用——spread 新对象会击穿 MessageItem 的 memo，长会话每次合并都
    // 全量重渲染 Markdown/时间线，这是切会话卡的主因。只重建真正要补元数据的消息
    const other = better === m ? prev : m
    const patch = {} as Partial<Message>
    // 时间戳取最早（首现锚定）：迟到副本胜出（观看端重放按 Date.now() 重建同 id 气泡、
    // 跨端时钟漂移）会把 user 压到其后 assistant 回复之后——合并排序颠倒且随 persist
    // 落盘固化，刷新/跨浏览器同步后仍然颠倒。取 min 幂等自愈已污染数据，常态两侧
    // 等值时不产生 patch、不破坏引用保持优化
    if (better.timestamp > other.timestamp) patch.timestamp = other.timestamp
    if (better.usage == null && other.usage != null) patch.usage = other.usage
    if (better.agentRounds == null && other.agentRounds != null) patch.agentRounds = other.agentRounds
    if (better.thinking == null && other.thinking != null) patch.thinking = other.thinking
    if (better.skillsLoaded == null && other.skillsLoaded != null) patch.skillsLoaded = other.skillsLoaded
    if (!better.toolCalls?.length && other.toolCalls?.length) patch.toolCalls = other.toolCalls
    if (!better.timeline?.length && other.timeline?.length) patch.timeline = other.timeline
    // 子代理明细：按子代理 id 合并（两副本可能各持一部分轮次/工具调用）
    if (other.subagents && Object.keys(other.subagents).length) {
      patch.subagents = { ...(better.subagents ?? {}) }
      for (const [wid, run] of Object.entries(other.subagents)) {
        const prev = patch.subagents[wid]
        patch.subagents[wid] = prev
          ? {
              ...prev,
              ...run,
              turns: mergeByRound(prev.turns, run.turns),
              tools: mergeByToolId(prev.tools, run.tools),
            }
          : run
      }
    }
    if (!better.roundStats?.length && other.roundStats?.length) patch.roundStats = other.roundStats
    if (better.scene == null && other.scene != null) patch.scene = other.scene
    if (better.fileUrl == null && other.fileUrl != null) patch.fileUrl = other.fileUrl
    if (better.type === 'text' && other.type !== 'text') patch.type = other.type
    if (better.error == null && other.error != null) patch.error = other.error
    if (better.errorCode == null && other.errorCode != null) patch.errorCode = other.errorCode
    if (better.errorDetail == null && other.errorDetail != null) patch.errorDetail = other.errorDetail
    if (better.progress == null && other.progress != null) patch.progress = other.progress
    if (better.interjected == null && other.interjected != null) patch.interjected = other.interjected
    if (better.interjectionId == null && other.interjectionId != null) patch.interjectionId = other.interjectionId
    if (better.interjectedRound == null && other.interjectedRound != null) patch.interjectedRound = other.interjectedRound
    if (better.interjectedConsumed == null && other.interjectedConsumed != null) patch.interjectedConsumed = other.interjectedConsumed
    if (better.interjectionUndelivered == null && other.interjectionUndelivered != null) patch.interjectionUndelivered = other.interjectionUndelivered
    if (better.autoResumeSegment == null && other.autoResumeSegment != null) patch.autoResumeSegment = other.autoResumeSegment
    if (better.isStreaming && !other.isStreaming && !better.error) patch.isStreaming = false
    if (!Object.keys(patch).length) {
      map.set(m.id, better)
      continue
    }
    map.set(m.id, {
      ...better,
      timestamp: Math.min(better.timestamp, other.timestamp),
      usage: better.usage ?? other.usage,
      agentRounds: better.agentRounds ?? other.agentRounds,
      thinking: better.thinking ?? other.thinking,
      skillsLoaded: better.skillsLoaded ?? other.skillsLoaded,
      toolCalls: better.toolCalls?.length ? better.toolCalls : other.toolCalls,
      timeline: better.timeline?.length ? better.timeline : other.timeline,
    subagents: mergeSubagentMaps(better.subagents, other.subagents),
      roundStats: better.roundStats?.length ? better.roundStats : other.roundStats,
      scene: better.scene ?? other.scene,
      fileUrl: better.fileUrl ?? other.fileUrl,
      type: better.type !== 'text' ? better.type : (other.type !== 'text' ? other.type : better.type),
      error: better.error ?? other.error,
      errorCode: better.errorCode ?? other.errorCode,
      errorDetail: better.errorDetail ?? other.errorDetail,
      progress: better.progress ?? other.progress,
      interjected: better.interjected ?? other.interjected,
      interjectionId: better.interjectionId ?? other.interjectionId,
      interjectedRound: better.interjectedRound ?? other.interjectedRound,
      interjectedConsumed: better.interjectedConsumed ?? other.interjectedConsumed,
      interjectionUndelivered: better.interjectionUndelivered ?? other.interjectionUndelivered,
      autoResumeSegment: better.autoResumeSegment ?? other.autoResumeSegment,
    })
  }
  return [...map.values()].sort((x, y) => x.timestamp - y.timestamp)
}

/** 节流拉起的消息同步（storage 事件每 token 触发一次，250ms 合并刷新） */
let msgSyncTimer: ReturnType<typeof setTimeout> | undefined

export const useChatStore = create<ChatState>((set, get) => {
  const init = initSessions()
  const streamingInit = Object.fromEntries(
    Object.entries(lsGet<Record<string, number>>(STREAMING_KEY, {}))
      .filter(([, ts]) => Date.now() - ts < STREAMING_TTL_MS),
  )
  const dismissedInit = Object.fromEntries(
    Object.entries(lsGet<Record<string, number>>(DISMISSED_KEY, {}))
      .filter(([, ts]) => Date.now() - ts < DISMISSED_TTL_MS),
  )

  // 跨标签页同步：storage 事件只在"非写入方"标签页触发
  if (typeof window !== 'undefined') {
    window.addEventListener('storage', (e) => {
      if (e.key === SESSIONS_KEY) {
        const saved = lsGet<{ list: SessionMeta[]; activeId: string }>(SESSIONS_KEY, { list: [], activeId: '' })
        set({ sessions: saved.list })
      } else if (e.key === STREAMING_KEY) {
        set({ streamingSessions: streamingInitClean() })
      } else if (e.key === DISMISSED_KEY) {
        // 其他标签页叫停了某会话：本页同样不再为旧余热流转/自动接入
        set({
          dismissedStreams: Object.fromEntries(
            Object.entries(lsGet<Record<string, number>>(DISMISSED_KEY, {}))
              .filter(([, ts]) => Date.now() - ts < DISMISSED_TTL_MS),
          ),
        })
      } else if (e.key === MSGS_KEY_PREFIX + get().sessionId) {
        if (msgSyncTimer) return
        msgSyncTimer = setTimeout(() => {
          msgSyncTimer = undefined
          const sid = get().sessionId
          const current = get().messages
          const merged = mergeMessages(current, loadMessages(sid))
          // 引用级短路：另一窗口写入与本窗口一致时不再 set（storage 事件 250ms 一次）
          if (merged.length === current.length && merged.every((m, i) => m === current[i])) return
          set({ messages: merged })
        }, 250)
      }
    })
  }

  function streamingInitClean(): Record<string, number> {
    const raw = lsGet<Record<string, number>>(STREAMING_KEY, {})
    return Object.fromEntries(Object.entries(raw).filter(([, ts]) => Date.now() - ts < STREAMING_TTL_MS))
  }

  // 从服务端副本拉取并合并（跨浏览器历史同步；本地与服务端按 id 合并取更完整版本）。
  // attempt>0 为迟到终态补拉：对话刚完毕就切过来的观看端，首次 GET 可能读到落库前的旧
  // 副本（终态 PUT 在途），在切换后的短窗口内补拉几次把终态追回来。
  async function hydrateFromServer(sessionId: string, attempt = 0) {
    const remote = await fetchSessionMessages(sessionId)
    if (!remote || !Array.isArray(remote)) return
    // 期间会话可能已切换：仅在仍停留在该会话时合并（补拉亦然，切走即止）
    if (get().sessionId !== sessionId) return
    const current = get().messages
    const merged = mergeMessages(current, remote as Message[])
    // 引用级短路：无任何变化时不再 set（zustand 通知会让 MessageList 整表重渲染）
    if (!(merged.length === current.length && merged.every((m, i) => m === current[i]))) {
      set({ messages: merged })
    }
    // 迟到终态兑底（多窗口切换竞态，2026-12-11）：hub 对已收尾的流只回 done 不重放内容，
    // 观看链路救不了「流刚结束」的接入——这里在切换后短窗口内无条件补拉：幂等合并 +
    // 引用短路，服务端无新数据时零渲染开销；仍在跑的流由 watchSession 自动接入实时接手，
    // 不靠这里追。会话已切走时定时器自然失效，无泄漏。
    if (attempt < HYDRATE_RETRY_MAX) {
      setTimeout(() => {
        if (get().sessionId === sessionId) void hydrateFromServer(sessionId, attempt + 1)
      }, HYDRATE_RETRY_BASE_MS * (attempt + 1))
    }
  }
  /** 任务清单拉取入 store（PLAN-TODO-VISUALIZATION）：服务端为事实源；切走即丢弃迟到结果，失败静默。 */
  function fetchTodosInto(sessionId: string) {
    void (async () => {
      const todos = await fetchSessionTodos(sessionId)
      if (get().sessionId !== sessionId) return
      get().setTodos(sessionId, todos)
    })()
  }
  void hydrateFromServer(init.activeId)
  fetchTodosInto(init.activeId)

  /**
   * 服务端历史会话合并（SQLite）：union by id 取较新版本，按更新时间倒序；
   * 并采纳服务端记录的最近活跃会话（跨浏览器打开时定位到上次聊天的会话）。
   *
   * <p>可重复调用：登录前 store 创建时的首次调用没有 token（401 → 空列表），
   * 登录成功后 AuthGate 放行、ChatWindow 挂载时再调一次才能把服务端历史合并进来
   * （否则要等手动刷新页面才看得到历史，像丢失了一样）。合并幂等，多次调用无害。
   */
  async function syncServerSessions() {
    const remote = await fetchServerSessions()
    let merged = get().sessions
    if (remote.length > 0) {
      const byId = new Map<string, SessionMeta>()
      for (const m of get().sessions) {
        byId.set(m.id, m)
      }
      for (const r of remote) {
        const local = byId.get(r.id)
        const remoteSource = (r.title_source ?? 'auto') as SessionMeta['titleSource']
        const localSource = local?.titleSource ?? 'auto'
        const remoteHigher = titleRank(remoteSource) > titleRank(localSource)
        const sameRankNewer = titleRank(remoteSource) === titleRank(localSource) && (!local || r.updated_at > local.updatedAt)
        // 只在「服务端来源更高」或「同来源但更新」时采纳，避免旧 auto 推送压过本地 semantic
        // 服务端会话行缺 runEndedAt 列：local 有就保留（跨窗口合并不清掉收尾时间）
        if (!local || remoteHigher || sameRankNewer) {
          byId.set(r.id, {
            id: r.id,
            title: r.title,
            updatedAt: Math.max(local?.updatedAt ?? 0, r.updated_at),
            createdAt: local?.createdAt ?? r.created_at,
            titleSource: remoteSource,
            // 项目归属跟随服务端（移动会话在任一窗口发生都同步）
            projectId: r.project_id ?? null,
            archived: !!r.archived,
            pinned: !!r.pinned,
            source: normalizeSource(r.source),
            runEndedAt: local?.runEndedAt,
          })
        } else if (!!local.archived !== !!r.archived || !!local.pinned !== !!r.pinned) {
          // 归档/置顶标志不走标题升级通道：任一窗口改动都即时同步（不改排序与标题）
          byId.set(r.id, { ...local, archived: !!r.archived, pinned: !!r.pinned })
        }
      }
      merged = [...byId.values()].sort((a, b) => b.updatedAt - a.updatedAt)
      set({ sessions: merged })
    }
    const serverActive = await getConfig('activeSessionId')
    if (serverActive && serverActive !== get().sessionId && merged.some((s) => s.id === serverActive)) {
      // 跨浏览器定位到上次活跃会话；若当前停在未发送的草稿上则一并丢弃
      set({ sessionId: serverActive, messages: loadMessages(serverActive), draft: null })
      lsSet(SESSIONS_KEY, { list: merged, activeId: serverActive })
      void hydrateFromServer(serverActive)
    }
    await hydrateSessionPrefs()
  }
  void syncServerSessions()

  /** 会话偏好（模型/强度/对话模式）服务端水合：桌面壳端口漂移换 origin 后 localStorage
   *  整库清空，纯本地存的这三张表全丢（模型选择回落默认）。三表落 app_config KV，
   *  启动时拉回并合并（服务端条目补本地缺失；本地已有条目优先——可能是更新的选择）。 */
  async function hydrateSessionPrefs() {
    const [models, efforts, modes, skills] = await Promise.all([
      getConfig('sessionModels'),
      getConfig('sessionEfforts'),
      getConfig('sessionChatModes'),
      getConfig('sessionSkills'),
    ])
    const parse = (raw: string | null): Record<string, string> | null => {
      if (!raw) return null
      try { return JSON.parse(raw) as Record<string, string> } catch { return null }
    }
    const rModels = parse(models)
    const rEfforts = parse(efforts)
    const rModes = parse(modes)
    // 技能是数组值（Record<string, string[]>），解析走独立函数避免与上面 string 表混用
    const parseSkills = (raw: string | null): Record<string, string[]> | null => {
      if (!raw) return null
      try {
        const v = JSON.parse(raw) as unknown
        return v && typeof v === 'object' ? (v as Record<string, string[]>) : null
      } catch { return null }
    }
    const rSkills = parseSkills(skills)
    const merge = (local: Record<string, string>, remote: Record<string, string> | null) => {
      if (!remote) return local
      const next = { ...remote, ...local }
      for (const k of Object.keys(next)) if (!next[k]) delete next[k]
      return next
    }
    set({
      sessionModels: merge(get().sessionModels, rModels),
      sessionEfforts: merge(get().sessionEfforts, rEfforts),
      sessionChatModes: merge(get().sessionChatModes, rModes),
      sessionSkills: rSkills ? { ...rSkills, ...get().sessionSkills } : get().sessionSkills,
    })
    if (rModels) lsSet(ACTIVE_MODELS_KEY, get().sessionModels)
    if (rEfforts) lsSet(ACTIVE_EFFORTS_KEY, get().sessionEfforts)
    if (rModes) lsSet(ACTIVE_CHAT_MODES_KEY, get().sessionChatModes)
    if (rSkills) lsSet(ACTIVE_SKILLS_KEY, get().sessionSkills)
  }

  return {
    messages: loadMessages(init.activeId),
    sessionId: init.activeId,
    /** 内存态计数器：初始 0，只在用户动作（switchSession）时递增 */
    sessionEnterTick: 0,
    sessions: init.list,
    draft: init.draft,
    messagesBySession: {},
    /** 每会话待确认队列（SSE 即时入队 + 服务端对账同步）：确认浮卡的唯一数据源 */
    sessionConfirms: {},
    busySessions: {},
    isProcessing: false,
    /** plan 执行卡「稍后」忽略记录（sessionId → 消息 id），内存态 */
    planDismissed: {},
    streamingSessions: streamingInit,
    activeStreams: [],
    presenceCounts: {},
    // 发件箱启动水合（PLAN-SESSION-BUSY-QUEUE 2.3）：恢复刷新前的排队条目，
    // 徽章与箱内条目一一对应；超期/叫停判定延后到 drainOutbox 出箱时
    pendingOutbox: hydrateOutbox(),
    autoResumeCounts: lsGet<Record<string, number>>(AUTO_RESUME_KEY, {}),
    lastInterjection: {},
    dismissedStreams: dismissedInit,
    projects: [],
    archivedProjects: [],
    sessionModels: lsGet<Record<string, string>>(ACTIVE_MODELS_KEY, {}),
    sessionEfforts: lsGet<Record<string, string>>(ACTIVE_EFFORTS_KEY, {}),
    sessionChatModes: lsGet<Record<string, string>>(ACTIVE_CHAT_MODES_KEY, {}),
    sessionSkills: lsGet<Record<string, string[]>>(ACTIVE_SKILLS_KEY, {}),
    suggestionsByMessage: {},
    compactions: {},

    loadProjects: async () => {
      const [projects, archivedProjects] = await Promise.all([fetchProjects(), fetchArchivedProjects()])
      set({ projects, archivedProjects })
    },

    createProject: async (name, dirs, env) => {
      const project = await createProject(name, dirs, env)
      set({ projects: [...get().projects, project] })
      return project
    },

    editProject: async (id, patch) => {
      const updated = await updateProject(id, patch)
      set({ projects: get().projects.map((p) => (p.id === id ? { ...updated, sessionCount: p.sessionCount } : p)) })
    },

    removeProject: async (id) => {
      await deleteProject(id)
      // 项目没了：其下会话回落未分组（服务端已把 project_id 置空）
      set({
        projects: get().projects.filter((p) => p.id !== id),
        sessions: get().sessions.map((s) => (s.projectId === id ? { ...s, projectId: null } : s)),
      })
      lsSet(SESSIONS_KEY, { list: get().sessions, activeId: get().sessionId })
    },

    archiveProject: async (id) => {
      await archiveProjectApi(id)
      // 归档不解除会话归属：会话 meta 保持 projectId，只是项目不在活跃列表，入口随之隐藏
      set({
        projects: get().projects.filter((p) => p.id !== id),
        archivedProjects: [...get().archivedProjects, {
          id,
          name: get().projects.find((p) => p.id === id)?.name ?? '',
          sessionCount: get().projects.find((p) => p.id === id)?.sessionCount ?? 0,
        }],
      })
      lsSet(SESSIONS_KEY, { list: get().sessions, activeId: get().sessionId })
    },

    restoreProject: async (id) => {
      await restoreProjectApi(id)
      const meta = get().archivedProjects.find((p) => p.id === id)
      set({
        archivedProjects: get().archivedProjects.filter((p) => p.id !== id),
        projects: [...get().projects, {
          id,
          name: meta?.name ?? '',
          dirs: [],
          env: {},
          createdAt: 0,
          updatedAt: Date.now(),
          sessionCount: meta?.sessionCount ?? 0,
        }],
      })
    },

    assignSession: (id, projectId) => {
      const list = get().sessions.map((s) => (s.id === id ? { ...s, projectId } : s))
      set({ sessions: list })
      lsSet(SESSIONS_KEY, { list, activeId: get().sessionId })
      // 服务端同步：显式带 projectId（null=移出项目）。title/来源原样透传，标题不会被降级
      const meta = list.find((s) => s.id === id)
      if (meta) {
        void putSessionMeta(id, meta.title, meta.updatedAt, meta.updatedAt, meta.titleSource ?? 'auto', projectId)
      }
    },

    /** 会话偏好统一推送服务端 KV（600ms 防抖合并）：桌面壳端口漂移换 origin 后 localStorage
     *  整库清空，偏好只剩服务端这份——每次变更都要落服务端，不能只写本地 */
    pushSessionPrefs: (() => {
      let timer: ReturnType<typeof setTimeout> | undefined
      return () => {
        if (timer !== undefined) return
        timer = setTimeout(() => {
          timer = undefined
          const s = useChatStore.getState()
          void putConfig('sessionModels', JSON.stringify(s.sessionModels))
          void putConfig('sessionEfforts', JSON.stringify(s.sessionEfforts))
          void putConfig('sessionChatModes', JSON.stringify(s.sessionChatModes))
          void putConfig('sessionSkills', JSON.stringify(s.sessionSkills))
        }, 600)
      }
    })(),

    setSessionModel: (sessionId, id) => {
      const next = { ...get().sessionModels, [sessionId]: id }
      lsSet(ACTIVE_MODELS_KEY, next)
      set({ sessionModels: next })
      get().pushSessionPrefs()
    },

    setSessionEffort: (sessionId, effort) => {
      const next = { ...get().sessionEfforts, [sessionId]: effort }
      lsSet(ACTIVE_EFFORTS_KEY, next)
      set({ sessionEfforts: next })
      get().pushSessionPrefs()
    },

    setSessionChatMode: (sessionId, mode) => {
      const next = { ...get().sessionChatModes, [sessionId]: mode }
      lsSet(ACTIVE_CHAT_MODES_KEY, next)
      set({ sessionChatModes: next })
      get().pushSessionPrefs()
    },

    setSessionSkills: (sessionId, names) => {
      const next = { ...get().sessionSkills }
      if (names.length) next[sessionId] = names
      else delete next[sessionId] // 空数组=未指定，删键防 map 无限增长
      lsSet(ACTIVE_SKILLS_KEY, next)
      set({ sessionSkills: next })
      get().pushSessionPrefs()
    },

    setCompaction: (sessionId, notice) => {
      const next = { ...get().compactions }
      if (notice) {
        next[sessionId] = { ...notice, receivedAt: Date.now() }
      } else {
        delete next[sessionId]
      }
      set({ compactions: next })
    },

    planNotices: {},
    setPlanNotice: (sessionId, notice) => {
      const next = { ...get().planNotices }
      if (notice) {
        next[sessionId] = { ...notice, receivedAt: Date.now() }
      } else {
        delete next[sessionId]
      }
      set({ planNotices: next })
    },

    lessonCandidates: {},
    refreshLessonCandidates: (sessionId) => {
      void (async () => {
        const items = await fetchLessonPending(sessionId)
        // 返回空也可能是「处置完了一条不剩」：写空数组让组件消失，而非保留旧值
        const st = useChatStore.getState()
        set({ lessonCandidates: { ...st.lessonCandidates, [sessionId]: items } })
      })()
    },
    removeLessonCandidate: (sessionId, id) => {
      const current = get().lessonCandidates[sessionId] ?? []
      set({ lessonCandidates: { ...get().lessonCandidates, [sessionId]: current.filter((c) => c.id !== id) } })
    },

    todosBySession: {},
    setTodos: (sessionId, batches) => {
      // 全量替换语义（todo_write 同构）：空批次数组也写——让轨道归零消失，而非保留旧值
      set({ todosBySession: { ...get().todosBySession, [sessionId]: batches } })
    },

    setSuggestionsForMessage: (messageId, items) => {
      if (!items.length) return
      // 整体替换而非合并：推荐是「接下来该说什么」，只保留最新回合那一组，
      // 旧回合气泡下的推荐条随之消失（否则历史气泡会一直挂着过期推荐）
      set({ suggestionsByMessage: { [messageId]: items } })
    },

    clearSuggestionsForMessage: (messageId) => {
      if (!get().suggestionsByMessage[messageId]) return
      const next = { ...get().suggestionsByMessage }
      delete next[messageId]
      set({ suggestionsByMessage: next })
    },

    requestSuggestions: (sessionId, assistantMessageId) => {
      const msgs = messagesOf(sessionId)
      const idx = msgs.findIndex((m) => m.id === assistantMessageId)
      if (idx < 0) return
      const assistantText = (msgs[idx].content ?? '').trim()
      // 找上一条用户消息（本轮提问）；没有或回复为空就不必打扰模型
      let userText = ''
      for (let i = idx - 1; i >= 0; i--) {
        if (msgs[i].role === 'user' && (msgs[i].content ?? '').trim()) {
          userText = (msgs[i].content ?? '').trim()
          break
        }
      }
      if (!userText || !assistantText) return
      void (async () => {
        const items = await suggestPrompts(userText, assistantText)
        if (!items.length) return
        // 会话可能已被删除/消息被替换：只在消息仍存在时挂上。
        // 还必须是会话尾条：请求在途时用户已发新消息 → addMessage 已把旧推荐清空，
        // 晚到的响应若不校验尾条，会把过期推荐重新挂回旧气泡
        const st = get()
        const msgsNow = st.sessionId === sessionId ? st.messages : (st.messagesBySession[sessionId] ?? [])
        const idxNow = msgsNow.findIndex((m) => m.id === assistantMessageId)
        if (idxNow < 0 || idxNow !== msgsNow.length - 1) return
        st.setSuggestionsForMessage(assistantMessageId, items)
      })()
    },

    /** 待执行的重试请求（错误气泡「重试」按钮 → InputArea 消费执行，避免多处持有 SSE 连接） */
    pendingRetry: null,
    requestRetry: (sessionId, messageId) => set({ pendingRetry: { sessionId, messageId } }),
    clearPendingRetry: () => set({ pendingRetry: null }),

    attachConfirm: (sessionId, request) => {
      const inCurrent = sessionId === get().sessionId
      const source = messagesOf(sessionId)
      // 从后往前找：最后一条带 running 调用的消息里，最新的那个 running 调用
      let targetMessageId: string | null = null
      let targetToolId: string | null = null
      for (let i = source.length - 1; i >= 0 && !targetToolId; i--) {
        const calls = source[i].toolCalls ?? []
        for (let j = calls.length - 1; j >= 0; j--) {
          if (calls[j].status === 'running') {
            targetMessageId = source[i].id
            targetToolId = calls[j].id
            break
          }
        }
      }
      if (!targetMessageId || !targetToolId) {
        // 找不到可挂载的 running 工具调用（断线重连丢帧）：不再落兜底槽，
        // 确认卡数据源已是 addSessionConfirm 的会话队列，挂不上只影响工具行徽标
        return
      }
      const next = source.map((m) =>
        m.id === targetMessageId
          ? {
              ...m,
              toolCalls: (m.toolCalls ?? []).map((t) =>
                t.id === targetToolId ? { ...t, confirm: request } : t,
              ),
            }
          : m,
      )
      if (inCurrent) {
        set({ messages: next })
      } else {
        set({ messagesBySession: { ...get().messagesBySession, [sessionId]: next } })
      }
      persistAndSync(sessionId, next)
    },

    addSessionConfirm: (sessionId, request) => {
      const queue = get().sessionConfirms[sessionId] ?? []
      if (queue.some((c) => c.confirmId === request.confirmId)) return
      set({ sessionConfirms: { ...get().sessionConfirms, [sessionId]: [...queue, request] } })
    },

    syncSessionConfirms: (sessionId, items) => {
      const queue = get().sessionConfirms[sessionId] ?? []
      // 服务端是唯一权威：列表里没有的立即移除；已有的合并服务端字段（deadlineAt 等）
      const byId = new Map(queue.map((c) => [c.confirmId, c]))
      const merged = items.map((item) => {
        const local = byId.get(item.confirmId)
        return { ...item, ...(local ? { settled: local.settled } : {}) }
      })
      const next = merged.length ? { ...get().sessionConfirms, [sessionId]: merged } : (() => {
        const rest = { ...get().sessionConfirms }
        delete rest[sessionId]
        return rest
      })()
      set({ sessionConfirms: next })
    },

    removeSessionConfirm: (sessionId, confirmId) => {
      const queue = get().sessionConfirms[sessionId]
      if (!queue?.length) return
      const next = { ...get().sessionConfirms }
      const rest = queue.filter((c) => c.confirmId !== confirmId)
      if (rest.length) next[sessionId] = rest
      else delete next[sessionId]
      set({ sessionConfirms: next })
    },

    setSessionStreaming: (sessionId, streaming) => {
      const raw = lsGet<Record<string, number>>(STREAMING_KEY, {})
      if (streaming) {
        raw[sessionId] = Date.now()
      } else {
        delete raw[sessionId]
        // 运行收尾落账（侧栏行尾「xx 前」的显示源）：done/停止/异常断流都走这里，
        // 不再依赖 updatedAt——那会被切会话/重命名/发消息 bump 成「最后访问时间」。
        // 永只前进（乱序事件不倒拨）；服务端推送异步静默（会话已删则 404 被吞）
        const list = get().sessions.map((s) => (s.id === sessionId ? { ...s, runEndedAt: Math.max(s.runEndedAt ?? 0, Date.now()) } : s))
        const meta = list.find((s) => s.id === sessionId)
        if (meta) {
          set({ sessions: list })
          lsSet(SESSIONS_KEY, { list, activeId: get().sessionId })
          void putSessionMeta(sessionId, meta.title, meta.runEndedAt!, meta.createdAt ?? meta.runEndedAt!, meta.titleSource ?? 'auto')
        }
      }
      lsSet(STREAMING_KEY, raw)
      set({ streamingSessions: streamingInitClean() })
    },

    refreshActiveStreams: async () => {
      const streams = await fetchActiveStreams()
      const prev = get().activeStreams
      // 引用级短路：列表内容没变时不再 set——3 秒一次的无变化通知会让订阅组件
      // （ChatWindow busy 判定、侧栏动效）整轮重渲染，是空闲 CPU 的周期源之一
      // 比较项含 ownerId/kind/closing（R6.3）：身份与回合类型决定 owner/观看端渲染，
      // 漏比会让「本端视角切换」不刷新；closing 翻转决定 ownerBusy 是否走插话语义
      if (prev.length === streams.length
        && prev.every((s, i) => s.sessionId === streams[i]?.sessionId
          && s.startedAt === streams[i]?.startedAt
          && s.stopped === streams[i]?.stopped
          && s.ownerId === streams[i]?.ownerId
          && s.kind === streams[i]?.kind
          && s.closing === streams[i]?.closing
          && s.userMessage === streams[i]?.userMessage)) return
      set({ activeStreams: streams })
    },

    refreshPresence: async (sessionId) => {
      if (!sessionId) return
      const count = await fetchPresenceCount(sessionId)
      // null=网络抖动：保留旧值，不闪显
      if (count == null) return
      // 引用级短路：同值不 set——3s 心跳是常驻轮询，无变化通知会周期性重渲染顶栏
      if (get().presenceCounts[sessionId] === count) return
      set({ presenceCounts: { ...get().presenceCounts, [sessionId]: count } })
    },

    enqueueOutbox: (sessionId, req) => {
      if (!sessionId) return
      // ≤OUTBOX_CAPACITY 条上限防积压（plan §6.1）：满员丢弃最早一条。被挤掉的不静默吞——
      // 在目标会话补一条本地系统气泡说明哪条没发出（跟随观看端占位气泡先例，不写服务端记忆）。
      // 去重豁免（PLAN-SESSION-BUSY-QUEUE 2.3）：同 clientUserMessageId 已在箱中 → 不重复
      // 入、不占容量（出箱撞锁重入 / busy 路径重入均不该挤掉更早的用户消息；保留最早
      // _enqueuedAt，超时与叫停守卫的计时基准不变）。
      const cur = get().pendingOutbox[sessionId] ?? []
      if (req.clientUserMessageId
          && cur.some((r) => r.clientUserMessageId === req.clientUserMessageId)) {
        return
      }
      const dropped = cur.length >= OUTBOX_CAPACITY ? cur[0] : undefined
      const next = [...cur, req].slice(-OUTBOX_CAPACITY)
      lsSet(OUTBOX_KEY_PREFIX + sessionId, next)
      set({ pendingOutbox: { ...get().pendingOutbox, [sessionId]: next } })
      if (dropped) {
        const snippet = (dropped.message ?? '').trim().slice(0, 50) || '空消息'
        get().addMessage({
          id: uid(),
          role: 'assistant',
          type: 'text',
          content: '',
          error: `排队过长：最早一条排队消息（「${snippet}」）已被新消息挤出队列，未能发出。请等当前回复结束后重新发送。`,
        }, sessionId)
      }
    },

    markUserQueued: (sessionId, req) => {
      if (!sessionId) return
      const st = get()
      const queuedId = req.clientUserMessageId ?? uid()
      // 会话未加载时 loadMessages 兜底（messagesBySession 为空 ≠ 气泡不存在）
      const source = messagesOf(sessionId)
      const hit = source.find((m) => m.id === queuedId)
      if (hit) {
        // 乐观气泡已上屏：就地改 queued（行内 meta，不引起列表 re-mount → 零闪烁）
        st.updateMessage(queuedId, { queued: true }, sessionId)
        return
      }
      // 无乐观气泡的调用方（auto-resume / 非当前会话首次入箱）：补一条排队气泡
      st.addMessage({
        id: queuedId,
        role: 'user',
        type: 'text',
        content: req.message ?? '',
        isStreaming: false,
        queued: true,
      }, sessionId)
    },

    dequeueOutbox: (sessionId) => {
      const cur = get().pendingOutbox[sessionId]
      if (!cur || cur.length === 0) return undefined
      const [head, ...rest] = cur
      if (rest.length === 0) {
        lsDel(OUTBOX_KEY_PREFIX + sessionId)
      } else {
        lsSet(OUTBOX_KEY_PREFIX + sessionId, rest)
      }
      set({ pendingOutbox: { ...get().pendingOutbox, [sessionId]: rest } })
      return head
    },

    syncFromServer: () => syncServerSessions(),

    dismissStream: (sessionId) => {
      if (!sessionId) return
      const now = Date.now()
      // 顺手清理超过一天的旧记录，防长驻会话把 map 无限撑大
      const next: Record<string, number> = {}
      for (const [id, t] of Object.entries(get().dismissedStreams)) {
        if (now - t < DISMISSED_TTL_MS) next[id] = t
      }
      next[sessionId] = now
      lsSet(DISMISSED_KEY, next)
      // 同步摘掉 activeStreams 里该会话的条目（PLAN-STOP-INTERJECT-QUEUE-UX A1）：
      // 此前只记时间戳，3s 轮询回带的余热条目要靠 startedAt 毫秒比对过滤——客户端与
      // 服务端时钟不一致时失效，表现为「点了停止还冒幽灵气泡」。停止即出表，
      // 轮询回带的新条目（新回合）startedAt 更晚，不受影响
      const streams = get().activeStreams.filter((a) => a.sessionId !== sessionId)
      set({ dismissedStreams: next, activeStreams: streams })
    },

    dismissPlan: (sessionId, messageId) => {
      if (!sessionId || !messageId) return
      set({ planDismissed: { ...get().planDismissed, [sessionId]: messageId } })
    },

    bumpAutoResume: (sessionId) => {
      const next = { ...get().autoResumeCounts }
      const n = (next[sessionId] ?? 0) + 1
      next[sessionId] = n
      lsSet(AUTO_RESUME_KEY, next)
      set({ autoResumeCounts: next })
      return n
    },

    resetAutoResume: (sessionId) => {
      if (get().autoResumeCounts[sessionId] === undefined) return
      const next = { ...get().autoResumeCounts }
      delete next[sessionId]
      lsSet(AUTO_RESUME_KEY, next)
      set({ autoResumeCounts: next })
    },

    markInterjected: (sessionId, messageId, round, ticketId) => {
      set({ lastInterjection: { ...get().lastInterjection,
        [sessionId]: [...(get().lastInterjection[sessionId] ?? []),
          { messageId, round: round ?? 0, ticketId }] } })
    },

    addInterjectedMessage: (sessionId, text, round, ticketId) => {
      const sid = sessionId
      const content = typeof text === 'string' && text.trim() ? text.trim() : ''
      if (!content) return
      const tickets = get().lastInterjection[sid]
      const source = messagesOf(sid)
      // 幂等（票据制）：同票据气泡已上屏则跳过；无票据（旧后端）退回同文本判定。
      // 此前该检查只在挂起表命中时生效——刷新后挂起表复位为空，
      // 重连/跨窗口的 interjected 广播会无条件再加一条同文本气泡，而本地乐观气泡与
      // 服务端副本（persistAndSync 全量推送）各存一份，刷新后同一条插话显示两次。
      if (source.some((m) => (tickets?.some((t) => t.messageId === m.id))
        || (ticketId && m.interjectionId === ticketId)
        || (!ticketId && m.interjected && m.content === content))) {
        return
      }
      // 观看端上屏：当前窗口作为广播端接入活跃流，其余窗口的插话也要出现在本窗口
      const msgId = uid()
      get().addMessage({ id: msgId, role: 'user', content, type: 'text',
        interjected: true, interjectedRound: round, interjectionId: ticketId }, sid)
      set({ lastInterjection: { ...get().lastInterjection,
        [sid]: [...(get().lastInterjection[sid] ?? []),
          { messageId: msgId, round, ticketId }] } })
    },

    markInterjectionsStuck: (sessionId) => {
      // 兜底自愈（KNOWN-ISSUE-INTERJECT-TAIL-RACE 前端侧）：流已收尾，但插话气泡
      // 既没等到 consumed（模型没看到）也没等到 undelivered（收尾事件丢失/迟到插话被吞）。
      // 延 5s 仍挂着 → 标未送达，复用既有补发链路（InputArea undeliveredHandler）
      const sid = sessionId
      const source = messagesOf(sid)
      let changed = false
      const next = source.map((m) => {
        if (m.role === 'user' && m.interjected && !m.interjectedConsumed && !m.interjectionUndelivered) {
          changed = true
          return { ...m, interjectionUndelivered: true }
        }
        return m
      })
      if (changed) {
        if (get().sessionId === sid) {
          set({ messages: next })
        } else {
          set({ messagesBySession: { ...get().messagesBySession, [sid]: next } })
        }
        persistAndSync(sid, next)
        // 挂起插话转未送达后走同款自动补发通道（票据制载荷：气泡内存态无服务端
        // 票据 id，带 text 走文本匹配兜底；InputArea 按 {items:[{id?,text}]} 解构）
        const items = next.filter((m) => m.role === 'user' && m.interjected && m.interjectionUndelivered)
          .map((m) => ({ id: m.interjectionId, text: m.content }))
        if (items.length) {
          window.dispatchEvent(new CustomEvent('interjection-undelivered', { detail: { sessionId: sid, items } }))
        }
      }
    },

    consumeInterjection: (sessionId, round) => {
      // 票据制（PLAN-STOP-INTERJECT-QUEUE-UX A3）：挂起表按发出轮升序（入队即追加），
      // round 事件到达时把发出轮 ≤ 当前轮的条目逐个标记 consumed 并出队——旧单条结构下
      // 第二条插话会顶掉第一条，先发的插话气泡永远等不到 consumed 标记
      const list = get().lastInterjection[sessionId]
      if (!list?.length) return
      const due = list.filter((it) => round >= it.round)
      if (!due.length) return
      const remaining = list.filter((it) => round < it.round)
      set({ lastInterjection: { ...get().lastInterjection, [sessionId]: remaining } })
      due.forEach((it) => {
        get().updateMessage(it.messageId, { interjectedConsumed: true }, sessionId)
      })
    },

    markInterjectionsUndelivered: (sessionId, items) => {
      if (!sessionId || !items?.length) return
      const sid = sessionId
      const source = messagesOf(sid)
      let changed = false
      const next = source.map((m) => {
        // 未被模型看到的插话（round 事件从未到达该轮）：标「未送达」，文案由 MessageItem 渲染。
        // 票据制：按 id 对账（同文本多条插话各归各的）；无票据的旧后端退回文本匹配
        const hit = items.some((it) => (it.id
          ? m.interjectionId === it.id
          : m.content === it.text))
        if (m.role === 'user' && m.interjected && !m.interjectedConsumed && !m.interjectionUndelivered && hit) {
          changed = true
          return { ...m, interjectionUndelivered: true }
        }
        return m
      })
      if (changed) {
        if (get().sessionId === sid) {
          set({ messages: next })
        } else {
          set({ messagesBySession: { ...get().messagesBySession, [sid]: next } })
        }
        persistAndSync(sid, next)
      }
    },

    dropInterjected: (sessionId, text, ticketId) => {
      const sid = sessionId
      const source = messagesOf(sid)
      // 票据制：有票据按 id 摘（同文本多条只摘该条）；无票据退回文本匹配
      const next = source.filter((m) => !(m.role === 'user' && m.interjected
        && (ticketId ? m.interjectionId === ticketId : m.content === text)))
      if (next.length === source.length) return
      if (get().sessionId === sid) {
        set({ messages: next })
      } else {
        set({ messagesBySession: { ...get().messagesBySession, [sid]: next } })
      }
      persistAndSync(sid, next)
    },

    /**
     * 消息路由写入：targetSessionId 缺省=当前会话（同步 UI）；
     * 指定其他会话时只更新后台缓存，切回该会话时由 switchSession 恢复。
     */
    addMessage: (msg, targetSessionId) => {
      const id = msg.id ?? uid()
      const full: Message = {
        id,
        role: msg.role,
        type: msg.type ?? 'text',
        content: msg.content ?? '',
        fileName: msg.fileName,
        fileUrl: msg.fileUrl,
        // 附件数组：不透传会全链路丢失——本地气泡靠旧字段只显示第一个附件，
        // localStorage/后端副本落盘同样无 files，刷新/跨窗口后多附件只剰一个（2026-12-12）
        files: msg.files,
        // 尊重传入时间戳：重建同一消息 id 的副本（观看端重放/插话广播）若固定取
        // Date.now() 会拿到迟到时间戳，合并排序时可能压到其后 assistant 回复之后
        timestamp: msg.timestamp ?? Date.now(),
        toolCalls: msg.toolCalls,
        timeline: msg.timeline,
        // 子代理明细：同 timeline 口径随消息落盘，刷新后折叠组仍可展开（PLAN-SUBAGENT-VISUAL）
        subagents: msg.subagents,
        skills: msg.skills,
        skillsLoaded: msg.skillsLoaded,
        isStreaming: msg.isStreaming,
        error: msg.error,
        // 插话/自动续跑标记：不进字面量就会在 store 层静默丢失（「已插话」徽章曾死于此）
        interjected: msg.interjected,
        interjectionId: msg.interjectionId,
        interjectedRound: msg.interjectedRound,
        interjectedConsumed: msg.interjectedConsumed,
        interjectionUndelivered: msg.interjectionUndelivered,
        autoResumeSegment: msg.autoResumeSegment,
        stopped: msg.stopped,
        // 排队标记（观看端发件箱）：不进字面量就会在 store 层静默丢失——
        // 「排队中」徽章曾因此从不出现在气泡上（R6.3 补记）
        queued: msg.queued,
      }
      const sid = targetSessionId ?? get().sessionId
      // 用户发了新消息 → 上一轮的推荐词已过期，立刻撤掉（不等下个回合结束才换）
      if (msg.role === 'user' && Object.keys(get().suggestionsByMessage).length) {
        set({ suggestionsByMessage: {} })
      }
      if (sid === get().sessionId) {
        // 幂等守卫：同 id 已存在则不重复插入。观看端 join 重放/多窗口合并复用发起端消息 id
        // （「停止后重试」等活跃流场景高发），本地已有该气泡时再 append 会造成 React key
        // 重复 + persistAndSync 落盘双份（刷新后仍在）。幂等即既有的「合并去重」语义。
        if (get().messages.some((m) => m.id === id)) return id
        const next = [...get().messages, full]
        set({ messages: next })
        persistAndSync(sid, next)
      } else {
        const cache = messagesOf(sid)
        if (cache.some((m) => m.id === id)) return id
        const next = [...cache, full]
        set({ messagesBySession: { ...get().messagesBySession, [sid]: next } })
        persistAndSync(sid, next)
      }
      return id
    },

    updateMessage: (id, patch, targetSessionId) => {
      const sid = targetSessionId ?? get().sessionId
      const inCurrent = sid === get().sessionId
      const source = messagesOf(sid)
      const next = source.map((m) => (m.id === id ? { ...m, ...patch } : m))
      if (inCurrent) {
        set({ messages: next })
      } else {
        set({ messagesBySession: { ...get().messagesBySession, [sid]: next } })
      }
      persistAndSync(sid, next)
    },

    mergeSkillsLoaded: (messageId, names, targetSessionId) => {
      const sid = targetSessionId ?? get().sessionId
      const inCurrent = sid === get().sessionId
      const source = messagesOf(sid)
      const next = source.map((m) =>
        m.id === messageId
          ? { ...m, skillsLoaded: [...new Set([...(m.skillsLoaded ?? []), ...names.filter(Boolean)])] }
          : m,
      )
      if (inCurrent) {
        set({ messages: next })
      } else {
        set({ messagesBySession: { ...get().messagesBySession, [sid]: next } })
      }
      persistAndSync(sid, next)
    },

    dropMessage: (id, targetSessionId) => {
      const sid = targetSessionId ?? get().sessionId
      const inCurrent = sid === get().sessionId
      const source = messagesOf(sid)
      const next = source.filter((m) => m.id !== id)
      if (inCurrent) {
        set({ messages: next })
      } else {
        set({ messagesBySession: { ...get().messagesBySession, [sid]: next } })
      }
      persistAndSync(sid, next)
    },

    addToolCall: (messageId, tool, targetSessionId) => {
      const sid = targetSessionId ?? get().sessionId
      const inCurrent = sid === get().sessionId
      const source = messagesOf(sid)
      const next = source.map((m) =>
        m.id === messageId
          // 同 id 幂等（2026-12-24）：双流竞写（撞锁风暴/重连重放）时同 id 工具调用
          // 会 append 两份，React 重复 key 省略子节点致过程区错乱。同 id 保留先到者
          ? { ...m, toolCalls: [...(m.toolCalls ?? []), tool].filter((t, i, arr) => arr.findIndex((x) => x.id === t.id) === i) }
          : m,
      )
      if (inCurrent) {
        set({ messages: next })
      } else {
        set({ messagesBySession: { ...get().messagesBySession, [sid]: next } })
      }
      persistAndSync(sid, next)
    },

    appendTimelineSegment: (messageId, seg, targetSessionId) => {
      const sid = targetSessionId ?? get().sessionId
      const inCurrent = sid === get().sessionId
      const source = messagesOf(sid)
      const next = source.map((m) =>
        m.id === messageId
          // 同 id 幂等（2026-12-24）：双流竞写（撞锁风暴/重连重放）时同 id 段会
          // append 两份并持久化，React 重复 key 省略子节点致过程区错乱。保留先到者
          ? { ...m, timeline: [...(m.timeline ?? []), seg].filter((t, i, arr) => arr.findIndex((x) => x.id === t.id) === i) }
          : m,
      )
      if (inCurrent) {
        set({ messages: next })
      } else {
        set({ messagesBySession: { ...get().messagesBySession, [sid]: next } })
      }
      // 解说段由紧随的 tool 段持久化带上（+ 流结束 updateMessage 兜底），
      // 省掉每轮工具调用前多出的一次同步落盘；其余段照旧即时持久化
      if (seg.kind !== 'text') persistAndSync(sid, next)
    },

    /**
     * 写入子代理过程明细（PLAN-SUBAGENT-VISUAL）：按子代理 id 合并，不整段替换。
     *
     * <p>子代理事件是增量的（每轮 turn、每次 tool 调用一条），必须合并进既有分组——
     * 直接覆盖会把已收到的轮次/工具调用抹掉。
     */
    upsertSubagent: (messageId: string, run: SubagentRun, targetSessionId?: string) => {
      const sid = targetSessionId ?? get().sessionId
      const inCurrent = sid === get().sessionId
      const source = messagesOf(sid)
      const next = source.map((m) => {
        if (m.id !== messageId) return m
        const prev = m.subagents?.[run.id]
        const merged: SubagentRun = {
          ...prev,
          ...run,
          turns: mergeByRound(prev?.turns, run.turns),
          tools: mergeByToolId(prev?.tools, run.tools),
        }
        return { ...m, subagents: { ...(m.subagents ?? {}), [run.id]: merged } }
      })
      if (inCurrent) {
        set({ messages: next })
      } else {
        set({ messagesBySession: { ...get().messagesBySession, [sid]: next } })
      }
      // 不单独落盘（同 upsertTimelineText 口径）：子代理事件密集（十几轮），
      // 每次都同步写库会把 IO 打满；明细随时间线占位段或流末 updateMessage 兜底落盘
    },

    upsertTimelineText: (messageId, seg, targetSessionId) => {      const sid = targetSessionId ?? get().sessionId
      const inCurrent = sid === get().sessionId
      const source = messagesOf(sid)
      const next = source.map((m) => {
        if (m.id !== messageId) return m
        const tl = m.timeline ?? []
        const idx = tl.findIndex((s) => s.id === seg.id)
        const timeline = idx >= 0
          ? tl.map((s, i) => (i === idx ? { ...s, text: seg.text } : s))
          : [...tl, seg]
        return { ...m, timeline }
      })
      if (inCurrent) {
        set({ messages: next })
      } else {
        set({ messagesBySession: { ...get().messagesBySession, [sid]: next } })
      }
      // text 段不单独落盘（同 appendTimelineSegment 口径）：确认段由紧随的 tool 段带上，
      // 直播段在流收尾被 remove 后由 updateMessage 兜底；中途崩溃只丢直播观感不丢正文
    },

    removeTimelineSegment: (messageId, segId, targetSessionId) => {
      const sid = targetSessionId ?? get().sessionId
      const inCurrent = sid === get().sessionId
      const source = messagesOf(sid)
      const next = source.map((m) =>
        m.id === messageId
          ? { ...m, timeline: (m.timeline ?? []).filter((s) => s.id !== segId) }
          : m,
      )
      if (inCurrent) {
        set({ messages: next })
      } else {
        set({ messagesBySession: { ...get().messagesBySession, [sid]: next } })
      }
      // 不落盘：调用点（流收尾/中止）紧随 updateMessage 持久化最终状态
    },

    appendTimelineThinking: (messageId, delta, targetSessionId) => {
      if (!delta) return
      const sid = targetSessionId ?? get().sessionId
      const inCurrent = sid === get().sessionId
      const source = messagesOf(sid)
      const next = source.map((m) => {
        if (m.id !== messageId) return m
        const tl = m.timeline ?? []
        const tail = tl[tl.length - 1]
        // 末段是 thinking 就原地追加；否则新起一段（与工具调用交替）
        const timeline = tail && tail.kind === 'thinking'
          ? [...tl.slice(0, -1), { ...tail, text: (tail.text ?? '') + delta }]
          : [...tl, { kind: 'thinking' as const, id: `${messageId}-tl-${tl.length}`, text: delta }]
        return { ...m, timeline }
      })
      if (inCurrent) {
        set({ messages: next })
      } else {
        set({ messagesBySession: { ...get().messagesBySession, [sid]: next } })
      }
      persistAndSync(sid, next)
    },

    updateToolCall: (messageId, toolId, patch, targetSessionId) => {
      const sid = targetSessionId ?? get().sessionId
      const inCurrent = sid === get().sessionId
      const source = messagesOf(sid)
      const next = source.map((m) =>
        m.id === messageId
          ? {
              ...m,
              toolCalls: (m.toolCalls ?? []).map((t) =>
                t.id === toolId ? { ...t, ...patch } : t,
              ),
            }
          : m,
      )
      if (inCurrent) {
        set({ messages: next })
      } else {
        set({ messagesBySession: { ...get().messagesBySession, [sid]: next } })
      }
      persistAndSync(sid, next)
    },

    setProcessing: (v, targetSessionId) => {
      // v=true → 指定会话（缺省当前）开始生成；v=false → 清该会话的生成计数。
      // 计数制让同一会话的流/观看叠加时状态不互相踩踏；后台会话收尾也不会误减前台会话
      const sid = targetSessionId ?? get().sessionId
      const busy = get().busySessions
      const next = { ...busy }
      if (v) {
        next[sid] = (next[sid] ?? 0) + 1
      } else {
        const n = (next[sid] ?? 0) - 1
        if (n <= 0) delete next[sid]; else next[sid] = n
      }
      set({ busySessions: next, isProcessing: Object.keys(next).length > 0 })
    },

    touchSession: (userText) => {
      const { sessionId, sessions, draft } = get()
      const title = userText?.trim()
      if (!title) return
      const now = Date.now()
      // 草稿转正：首条消息发出才算真正创建会话（进列表 + 落服务端 + 记活跃位置）
      let promoted: SessionMeta | null = null
      if (!sessions.some((s) => s.id === sessionId) && draft?.id === sessionId) {
        promoted = { ...draft, updatedAt: now }
        set({ sessions: [promoted, ...sessions], draft: null })
        void putConfig('activeSessionId', promoted.id)
      }
      const list = get().sessions.map((s) => {
        if (s.id !== sessionId) return s
        // 仅当标题还是占位「新会话」时才由首条消息派生（来源 auto）；已有标题则保留原来源
        if (s.title === '新会话') {
          return { ...s, title: deriveTitle(title), updatedAt: now, titleSource: 'auto' as const }
        }
        return { ...s, updatedAt: now }
      })
      set({ sessions: list })
      lsSet(SESSIONS_KEY, { list, activeId: sessionId })
      // 同步会话元数据到服务端库（首条消息/兜底标题按 auto，不会盖掉 LLM 语义标题）；
      // 草稿转正的全新会话必须显式带 projectId——PUT 不带该字段时新建归属为空
      const meta = list.find((s) => s.id === sessionId)
      void putSessionMeta(
        sessionId,
        meta?.title ?? '新会话',
        now,
        now,
        meta?.titleSource ?? 'auto',
        promoted ? promoted.projectId ?? undefined : undefined,
      )
    },

    /** 用户重命名会话标题：titleSource=user 单向最高优先，服务端不再被 auto/semantic 覆盖 */
    renameSession: (sessionId, title) => {
      const t = title.trim()
      if (!t) return
      const meta = get().sessions.find((s) => s.id === sessionId)
      // 与现标题相同视为取消（Enter/失焦的空操作）：不置 user、不发 PUT，
      // 否则一次误触就把 titleSource 锁死为 user，semantic 标题升级被永久阻断
      if (!meta || meta.title === t) return
      const now = Date.now()
      const list = get().sessions.map((s) =>
        s.id === sessionId ? { ...s, title: t, updatedAt: now, titleSource: 'user' as const } : s,
      )
      set({ sessions: list })
      lsSet(SESSIONS_KEY, { list, activeId: get().sessionId })
      void putSessionMeta(sessionId, t, now, meta.createdAt ?? now, 'user')
    },

    /**
     * 会话标题升级：首轮对话结束后让服务端 LLM 生成语义化标题并回填。
     * 仅当现标题仍是自动兜底（新会话 / 句子边界截断 / 旧版硬截断）时才发起；每会话进程内只试一次。
     */
    upgradeSessionTitle: (sessionId) => {
      if (titleTried.has(sessionId)) return
      const { sessions } = get()
      const msgs = messagesOf(sessionId)
      const first = msgs.find((m) => m.role === 'user' && m.content.trim())
      if (!first) return
      titleTried.add(sessionId)
      const meta = sessions.find((s) => s.id === sessionId)
      const derived = deriveTitle(first.content)
      const legacySlice = first.content.slice(0, 20)
      const isAutoTitle = !meta || meta.title === '新会话' || meta.title === derived || meta.title === legacySlice
      if (!isAutoTitle) return // 用户可见的标题已是语义化/自定义，不覆盖
      void (async () => {
        const title = await generateSessionTitle(sessionId)
        if (!title) return
        // LLM 生成期间可能有别的 meta 推送（touchSession / 另一窗口）落了新标题：
        // 只覆盖仍是自动兜底的，避免回写把非兜底标题盖掉
        const latest = get().sessions.find((s) => s.id === sessionId)
        if (latest && latest.title !== '新会话' && latest.title !== derived && latest.title !== legacySlice) {
          return
        }
        const now = Date.now()
        const list = get().sessions.map((s) =>
          s.id === sessionId ? { ...s, title, updatedAt: now, titleSource: 'semantic' as const } : s,
        )
        set({ sessions: list })
        lsSet(SESSIONS_KEY, { list, activeId: get().sessionId })
        // 语义标题按 semantic 回写：服务端只允许 auto → semantic 单向升级
        void putSessionMeta(sessionId, title, now, now, 'semantic')
      })()
    },

    newSession: (projectId) => {
      const { sessionId, messages, messagesBySession, draft } = get()
      const wantProject = projectId ?? null
      // 已停在目标归属的草稿上：不动作（连续点「新会话」不再堆出垃圾空会话）
      if (draft?.id === sessionId && draft.projectId === wantProject) return
      const onDraft = draft?.id === sessionId
      // 草稿没内容可保存；真实会话先把当前消息落盘
      if (!onDraft) persistAndSync(sessionId, messages)
      const fresh: SessionMeta = { id: uid(), title: '新会话', updatedAt: Date.now(), createdAt: Date.now(), titleSource: 'auto', projectId: wantProject }
      // 草稿不进 sessions 列表、不写 SESSIONS_KEY、不落服务端——首条消息发出时由 touchSession 转正；
      // 刷新后草稿自然消失（SESSIONS_KEY 仍指向上一个真实会话）
      set({
        draft: fresh,
        sessionId: fresh.id,
        messages: [],
        messagesBySession: onDraft ? messagesBySession : { ...messagesBySession, [sessionId]: messages },
      })
    },

    setDraftProject: (projectId) => {
      const { draft, sessionId } = get()
      if (!draft || draft.id !== sessionId) return // 仅草稿态可改归属
      set({ draft: { ...draft, projectId } })
    },

    switchSession: (id) => {
      if (id === get().sessionId) {
        // 同会话重复点击（侧栏再点当前会话）也算「进入会话」：bump 计数器让 MessageList
        // 无条件跳底。sessionId 不变时切会话跳底 effect 不触发，这正是「重新点击进入
        // 会话没有滚到底部」的根源；跨视图回来的跳底靠 MessageList remount 自愈，不受影响。
        set({ sessionEnterTick: get().sessionEnterTick + 1 })
        return
      }
      const { sessionId, messages, sessions, messagesBySession, draft } = get()
      // 离开未发送的草稿 = 丢弃它（无内容可缓存）；真实会话先存入缓存表再装载目标会话
      const leavingDraft = draft?.id === sessionId
      const cache = leavingDraft ? messagesBySession : { ...messagesBySession, [sessionId]: messages }
      const target = cache[id] ?? loadMessages(id)
      const { [id]: _dropped, ...rest } = cache
      // 合并为一次 set：原分两次（先切会话再 bump updatedAt）每次点击多触发一轮订阅通知。
      // updatedAt 仍算访问活跃（跨浏览器定位 / 统计缓存 key 用），但已不参与侧栏排序。
      const list = sessions.map((s) => (s.id === id ? { ...s, updatedAt: Date.now() } : s))
      set({ sessionId: id, messages: target, messagesBySession: rest, draft: leavingDraft ? null : draft, sessions: list })
      lsSet(SESSIONS_KEY, { list, activeId: id })
      // 跨浏览器历史同步：合并服务端副本
      void hydrateFromServer(id)
      // 任务清单恢复（PLAN-TODO-VISUALIZATION）：服务端为事实源，失败静默（面板保持隐藏）
      fetchTodosInto(id)
      // 旧会话进入时若标题仍是自动兜底，顺带尝试 LLM 升级
      get().upgradeSessionTitle(id)
      void putConfig('activeSessionId', id)
    },

    removeSession: (id) => {
      const { sessions, sessionId, messagesBySession, sessionModels, sessionEfforts, sessionChatModes, sessionSkills } = get()
      const list = sessions.filter((s) => s.id !== id)
      lsDel(MSGS_KEY_PREFIX + id)
      const { [id]: _removed, ...restCache } = messagesBySession
      const { [id]: _removedNotice, ...restCompactions } = get().compactions
      const { [id]: _removedPlan, ...restPlanNotices } = get().planNotices
      const { [id]: _removedLessons, ...restLessonCandidates } = get().lessonCandidates
      const { [id]: _removedTodos, ...restTodos } = get().todosBySession
      // 会话级模型/强度选择一并清掉，防 localStorage 按会话的 map 无限增长
      const { [id]: _m, ...restModels } = sessionModels
      const { [id]: _e, ...restEfforts } = sessionEfforts
      const { [id]: _cm, ...restChatModes } = sessionChatModes
      const { [id]: _sk, ...restSkills } = sessionSkills
      lsSet(ACTIVE_MODELS_KEY, restModels)
      lsSet(ACTIVE_EFFORTS_KEY, restEfforts)
      lsSet(ACTIVE_SKILLS_KEY, restSkills)
      if (list.length === 0) {
        // 删空后转入草稿态：不立即建会话，首条消息才真正创建；当前消息属于被删会话，不落盘
        const fresh: SessionMeta = { id: uid(), title: '新会话', updatedAt: Date.now(), createdAt: Date.now(), titleSource: 'auto' }
        set({ sessions: [], draft: fresh, sessionId: fresh.id, messages: [], messagesBySession: restCache, compactions: restCompactions, planNotices: restPlanNotices, lessonCandidates: restLessonCandidates, todosBySession: restTodos, sessionModels: restModels, sessionEfforts: restEfforts, sessionChatModes: restChatModes, sessionSkills: restSkills })
        lsSet(SESSIONS_KEY, { list: [], activeId: '' })
        return
      }
      if (id === sessionId) {
        const target = list[0]
        set({ sessions: list, sessionId: target.id, messages: loadMessages(target.id), messagesBySession: restCache, compactions: restCompactions, planNotices: restPlanNotices, lessonCandidates: restLessonCandidates, todosBySession: restTodos, sessionModels: restModels, sessionEfforts: restEfforts, sessionChatModes: restChatModes, sessionSkills: restSkills })
        lsSet(SESSIONS_KEY, { list, activeId: target.id })
        void hydrateFromServer(target.id)
        fetchTodosInto(target.id)
      } else {
        set({ sessions: list, messagesBySession: restCache, compactions: restCompactions, planNotices: restPlanNotices, lessonCandidates: restLessonCandidates, todosBySession: restTodos, sessionModels: restModels, sessionEfforts: restEfforts, sessionChatModes: restChatModes, sessionSkills: restSkills })
        lsSet(SESSIONS_KEY, { list, activeId: sessionId })
      }
    },

    /** 归档 = 「删除」按钮的新语义：隐藏不删，服务端打标可恢复；生成中的会话不允许归档 */
    archiveSession: (id) => {
      const { sessions, sessionId, busySessions, streamingSessions, activeStreams } = get()
      // 服务端仍在跑的流（跨窗口语义）：归档会让观看窗口与回合落盘失配
      if (busySessions[id] || streamingSessions[id] || activeStreams.some((a) => a.sessionId === id)) return
      // 归档同时取消置顶：置顶区只收未归档会话（服务端 setArchived 同样清 pinned）
      const list = sessions.map((s) => (s.id === id ? { ...s, archived: true, pinned: false } : s))
      set({ sessions: list })
      lsSet(SESSIONS_KEY, { list, activeId: sessionId })
      void setSessionArchived(id, true)
      // 归档的是当前会话：切到最近的未归档会话；全部已归档则转草稿态
      if (id === sessionId) {
        const visible = list.filter((s) => !s.archived)
        if (visible.length === 0) {
          const fresh: SessionMeta = { id: uid(), title: '新会话', updatedAt: Date.now(), createdAt: Date.now(), titleSource: 'auto' }
          set({ draft: fresh, sessionId: fresh.id, messages: [] })
          lsSet(SESSIONS_KEY, { list, activeId: '' })
          return
        }
        get().switchSession(visible[0].id)
      }
    },

    /** 恢复已归档会话（回到原归属分区，排序位置随 updatedAt） */
    restoreSession: (id) => {
      const { sessionId } = get()
      const list = get().sessions.map((s) => (s.id === id ? { ...s, archived: false } : s))
      set({ sessions: list })
      lsSet(SESSIONS_KEY, { list, activeId: sessionId })
      void setSessionArchived(id, false)
    },

    /** 置顶/取消置顶（开关式）：按当前 pinned 取反；已归档会话不参与置顶（直接忽略） */
    togglePinned: (id) => {
      const { sessions, sessionId } = get()
      const target = sessions.find((s) => s.id === id)
      if (!target || target.archived) return
      const pinned = !target.pinned
      const list = sessions.map((s) => (s.id === id ? { ...s, pinned } : s))
      set({ sessions: list })
      lsSet(SESSIONS_KEY, { list, activeId: sessionId })
      void setSessionPinned(id, pinned)
    },

    clearMessages: () => {
      const { sessionId, draft } = get()
      // 草稿没有服务端副本，不触发推送（避免对不存在的会话发空写）
      if (draft?.id !== sessionId) persistAndSync(sessionId, [])
      set({ messages: [] })
    },
  }
})

export { uid }

/**
 * 合并两个子代理明细表（按子代理 id 合并，同 id 合并 turns/tools）。
 */
function mergeSubagentMaps(
  a: Record<string, SubagentRun> | undefined,
  b: Record<string, SubagentRun> | undefined,
): Record<string, SubagentRun> | undefined {
  if (!a || !Object.keys(a).length) return b
  if (!b || !Object.keys(b).length) return a
  const out: Record<string, SubagentRun> = { ...a }
  for (const [wid, run] of Object.entries(b)) {
    const prev = out[wid]
    out[wid] = prev
      ? {
          ...prev,
          ...run,
          turns: mergeByRound(prev.turns, run.turns),
          tools: mergeByToolId(prev.tools, run.tools),
        }
      : run
  }
  return out
}

/**
 * 合并子代理轮次（按 round 号覆盖，保留先到者的顺序）。
 *
 * <p>子代理轮次事件是增量的；同一 round 可能因重连重放再次到达——按 round 覆盖
 * 而不是追加，避免同一轮显示两遍。
 */
function mergeByRound(
  prev: { round: number; text: string }[] | undefined,
  incoming: { round: number; text: string }[] | undefined,
): { round: number; text: string }[] | undefined {
  if (!incoming?.length) return prev
  const base = prev ? [...prev] : []
  for (const t of incoming) {
    const idx = base.findIndex((x) => x.round === t.round)
    if (idx >= 0) base[idx] = t
    else base.push(t)
  }
  return base.sort((a, b) => a.round - b.round)
}

/**
 * 合并子代理工具调用（按 toolId 覆盖）。
 *
 * <p>工具调用分「开始」与「结束」两条事件：开始带 input，结束带 output/duration。
 * 同一 toolId 的后一条补齐前一条的缺失字段，不清空已有内容。
 */
function mergeByToolId(
  prev: { toolId: string; toolName: string; input?: string; output?: string; durationMs?: number; done?: boolean }[] | undefined,
  incoming: { toolId: string; toolName: string; input?: string; output?: string; durationMs?: number; done?: boolean }[] | undefined,
): { toolId: string; toolName: string; input?: string; output?: string; durationMs?: number; done?: boolean }[] | undefined {
  if (!incoming?.length) return prev
  const base = prev ? [...prev] : []
  for (const t of incoming) {
    const idx = base.findIndex((x) => x.toolId === t.toolId)
    if (idx >= 0) {
      const old = base[idx]
      base[idx] = {
        ...old,
        ...t,
        input: t.input ?? old.input,
        output: t.output ?? old.output,
        durationMs: t.durationMs ?? old.durationMs,
        done: t.done ?? old.done,
      }
    } else {
      base.push(t)
    }
  }
  return base
}

/** 取某会话的消息：当前会话走 messages，其余走 messagesBySession，未缓存才回落 localStorage。
 *  调用方均为同步 action，helper 内每次读 getState() 与既有 get() 等价。 */
function messagesOf(sid: string): Message[] {
  const st = useChatStore.getState()
  return sid === st.sessionId ? st.messages : (st.messagesBySession[sid] ?? loadMessages(sid))
}

// ==================== 会话消息统计（侧栏 tooltip 用） ====================

/** 某会话的消息条数与最后一条内容预览：内存优先（当前会话 messages / 后台缓存
 *  messagesBySession），未命中才 localStorage 裸读。不按 updatedAt 缓存——点击会话会 bump
 *  updatedAt 使旧 key 失效，且目标会话刚被 switchSession 从 messagesBySession 摘走，
 *  会退化成整份 JSON.parse，正是点击激活卡顿的来源。 */
export function getSessionMessageStats(id: string): { count: number; lastPreview: string } {
  const st = useChatStore.getState()
  const inMem = id === st.sessionId ? st.messages : st.messagesBySession[id]
  const msgs = inMem ?? lsGet<Message[]>(MSGS_KEY_PREFIX + id, [])
  const last = msgs[msgs.length - 1]
  return {
    count: msgs.length,
    lastPreview: (last?.content ?? '').replace(/\s+/g, ' ').trim().slice(0, 40),
  }
}
