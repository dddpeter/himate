import { useEffect, useLayoutEffect, useRef, useState } from 'react'
import { useShallow } from 'zustand/react/shallow'
import { COMPACTION_TTL_MS, useChatStore, visibleActiveStreams } from '../../stores/chatStore'
import { SCROLL_TO_BOTTOM_EVENT } from '../../hooks/useAppShortcuts'
import type { CompactionNotice } from '../../types'
import { compactionScopeText, fmtTokensShort, llmRetryText } from '../../utils/compaction'
import MessageItem from './MessageItem'
import DirectoryPickerDialog from './DirectoryPickerDialog'
import { Icon } from './Sidebar'
import { EmptyTemplateCards } from './PromptTemplates'
import { LessonPendingList } from './LessonPendingList'
import './MessageList.scss';

/** 教训候选拉取触发器：会话进入（sessionId 变化）时拉一次历史遗留候选（无渲染输出）。 */
function LessonCandidateLoader({ sessionId, onLoad }: { sessionId: string; onLoad: () => void }) {
  useEffect(() => {
    onLoad()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [sessionId])
  return null
}

/** 草稿归属选择器：新会话发出首条消息前，可选归属项目或保持无项目任务（转正后随首条消息落库）。
 *  select 尾部挂「选择文件夹新建项目…」哨兵项：选中后开目录选择对话框，选定任意文件夹
 *  即以文件夹名+主目录一键建项目并把草稿归属切过去——省去先去侧栏建项目再回来选的两跳。 */
const NEW_PROJECT_SENTINEL = '__new_project__'

function DraftOwnerPicker() {
  const draft = useChatStore((s) => s.draft)
  const sessionId = useChatStore((s) => s.sessionId)
  const projects = useChatStore((s) => s.projects)
  const setDraftProject = useChatStore((s) => s.setDraftProject)
  const createProject = useChatStore((s) => s.createProject)
  const [pickerOpen, setPickerOpen] = useState(false)
  const [creating, setCreating] = useState(false)
  const [error, setError] = useState<string | null>(null)
  if (!draft || draft.id !== sessionId) return null

  const handlePick = async (path: string) => {
    setPickerOpen(false)
    const name = path.split(/[\\/]/).filter(Boolean).pop() ?? ''
    if (!name.trim()) {
      setError('无法从目录路径推出项目名，请先在侧栏手动建项目')
      return
    }
    setCreating(true)
    setError(null)
    try {
      const project = await createProject(name, [path])
      setDraftProject(project.id)
    } catch (e) {
      setError(e instanceof Error ? e.message : '创建项目失败')
    } finally {
      setCreating(false)
    }
  }

  return (
    <label className="draft-owner">
      <span className="draft-owner__label">会话归属</span>
      <select
        className="draft-owner__select"
        value={draft.projectId ?? ''}
        disabled={creating}
        onChange={(e) => {
          if (e.target.value === NEW_PROJECT_SENTINEL) {
            // 哨兵不是真实归属：select 受控回显原值，对话框决定后续
            setPickerOpen(true)
            return
          }
          setDraftProject(e.target.value || null)
        }}
      >
        <option value="">无项目任务</option>
        {projects.map((p) => (
          <option key={p.id} value={p.id}>{p.name}</option>
        ))}
        <option value={NEW_PROJECT_SENTINEL} disabled={creating}>选择文件夹新建项目…</option>
      </select>
      {creating && <span className="draft-owner__hint">建项目中…</span>}
      {error && <span className="draft-owner__error" role="alert">{error}</span>}
      <DirectoryPickerDialog
        open={pickerOpen}
        onPick={(p) => void handlePick(p)}
        onClose={() => setPickerOpen(false)}
      />
    </label>
  )
}

/** 上下文压缩进度横幅：后端 notice(compacting/compacted/compaction_failed) 事件驱动。
 *  顶栏状态字太小看不见（用户实证），横幅放消息流顶部；compacting 挂到收到终态或 TTL，
 *  终态（已压缩/失败）8s 自动淡出，失败态高亮可关闭。 */
export function CompactionBanner({ notice }: { notice: CompactionNotice }) {
  if (notice.type === 'llm_retry') {
    // 上游瞬态重试：退避期间没有输出，横幅说明在等什么；重试成功后下一条进度事件覆盖本提示
    return (
      <div className="compaction-banner compaction-banner--running" data-tip="上游限流、服务出错或网络抖动时自动重试，等待时间逐次加长；重试次数用尽才会报错">
        <span className="compaction-banner__dot" aria-hidden />
        {llmRetryText(notice)}
      </div>
    )
  }
  // 触发口径（水位/窗口/原因）——把「为什么压缩」讲完整；estTokens 仅为展示水位
  const scope = compactionScopeText(notice)
  if (notice.type === 'compacting') {
    return (
      <div className="compaction-banner compaction-banner--running" data-tip="触发看模型返回的真实用量（本地不估算 token），条数越线或模型报超窗也会强制压缩；原文已归档可回查">
        <span className="compaction-banner__dot" aria-hidden />
        正在压缩上下文（{scope ? `${scope}；` : ''}{notice.messageCount ?? '?'} 条 ≈ {fmtTokensShort(notice.estTokens)} tokens）…摘要完成后消息列表不变，原文可随时回查
      </div>
    )
  }
  if (notice.type === 'compaction_failed') {
    return (
      <div className="compaction-banner compaction-banner--failed" data-tip="摘要模型调用失败；完整对话已保留，后端会自动退避重试">
        <Icon.AlertTriangle /> 上下文压缩失败——不影响对话继续，稍后自动重试
      </div>
    )
  }
  if (notice.type === 'compacted') {
    return (
      <div className="compaction-banner compaction-banner--done" data-tip="较早对话已浓缩为摘要，原文归档为检查点，可用回查功能检索">
        <span className="compaction-banner__icon" aria-hidden><Icon.CheckCircle /></span> 上下文已压缩（{scope ? `${scope}：` : ''}{fmtTokensShort(notice.estTokens)} → {fmtTokensShort(notice.estTokensAfter)} tokens，原文归档为检查点 #{notice.checkpointSeq ?? '?'})
      </div>
    )
  }
  if (notice.type === 'plan_saved') {
    return (
      <div className="compaction-banner compaction-banner--done" data-tip="只出计划模式的产物由服务端自动存档到项目 docs/plans/，确认执行时可直接引用该路径">
        <span className="compaction-banner__icon" aria-hidden><Icon.CheckCircle /></span> 计划已存档：{notice.planPath}
      </div>
    )
  }
  return null
}

/** 消息列表，含空状态提示与自动滚动（新消息/流式输出时跟随底部）。
 *  进入会话（切 sessionId 或同会话重复点击）无条件瞬时跳到底部——不依赖「消息数变化」顺带触发（两个
 *  会话条数相同时不会触发，从会话列表进来就停在顶部）；回合开始（本会话由非活跃→
 *  活跃）同样无条件瞬时跳底并恢复跟随。用户上滑离底（>64px）即暂停跟随
 *  ——流式思考很长时可以安心往回看；点「回到底部」浮标或手动滚回底部附近（≤64px）
 *  自动恢复跟随。静置自动回底（45c08f1）保留：进行中的会话 5s 无滚轮/按键/指针操作
 *  即跳底恢复跟随——用户切回进行中的会话不动手，多半是想看最新进度，不拽回底反而像卡死
 *  （师兄 2026-12-19 明确要求保留此行为）。已结束的会话与最小化窗口不打扰。
 *  程序化滚动一律瞬时（无动画）：smooth 动画途中的 scroll 事件距底
 *  超过阈值，会把 stick 误判成 false 导致跟随停摆。 */
/** 非活动会话默认渲染的最近消息条数；上滑到顶每次再放这么多条 */
const COLLAPSE_PAGE = 20
/** 距底 ≤ 此值视为「在底部」：恢复跟随、隐藏回底浮标（全文件唯一口径） */
const NEAR_BOTTOM_PX = 64

export default function MessageList() {
  // 逐字段 selector（InputArea 先例）：MessageList 原全量订阅 useChatStore()，
  // 后台会话的流式 delta 每帧都让列表整体重渲染（消息本体有 memo 挡住，但列表层
  // reconciliation/slice/横幅计算每帧照跑，切会话的点击响应被挤得发卡）。
  // 后台 delta 只写 messagesBySession 不动 messages：data 字段各自订阅引用，
  // 后台流对本列表不可见；actions 引用稳定，shallow 合并一条。
  const messages = useChatStore((s) => s.messages)
  const streamingSessions = useChatStore((s) => s.streamingSessions)
  const sessionId = useChatStore((s) => s.sessionId)
  const sessionEnterTick = useChatStore((s) => s.sessionEnterTick)
  const compactions = useChatStore((s) => s.compactions)
  const planNotices = useChatStore((s) => s.planNotices)
  const activeStreams = useChatStore((s) => s.activeStreams)
  const dismissedStreams = useChatStore((s) => s.dismissedStreams)
  const lessonCandidates = useChatStore((s) => s.lessonCandidates)
  const { requestRetry, refreshLessonCandidates, removeLessonCandidate } = useChatStore(
      useShallow((s) => ({
        requestRetry: s.requestRetry,
        refreshLessonCandidates: s.refreshLessonCandidates,
        removeLessonCandidate: s.removeLessonCandidate,
      })))
  const currentStreaming = !!streamingSessions[sessionId]
  // 压缩横幅只认「进行中/终态未过期」的通知；终态由 ChatWindow 既有定时器清理
  const compactionNotice = compactions[sessionId]
  const stale = !!compactionNotice && Date.now() - compactionNotice.receivedAt > COMPACTION_TTL_MS
  const bannerNotice = compactionNotice && !stale ? compactionNotice : null
  // plan 存档提示独立槽（与压缩提示分槽）：两者同时到达时各自展示，互不顶掉
  const planNotice = planNotices[sessionId]
  const planStale = !!planNotice && Date.now() - planNotice.receivedAt > COMPACTION_TTL_MS
  const planBannerNotice = planNotice && !planStale ? planNotice : null
  const bottomRef = useRef<HTMLDivElement>(null)
  const lastCount = useRef(0)
  /** 是否粘底跟随：用户上滑即 false，滚回底部/点浮标即 true。ref 避免订阅重渲染。 */
  const stickToBottom = useRef(true)
  /** 最近一次程序化跳底的落点：跳底触发的 scroll 事件派发可能迟于布局，若派发前真实高度
   *  已替换估算高度，处理器会按「距底>64」误判用户离底 → stick 翻 false → 补跳被误终止、
   *  页面停在中途。落点没漂移（|Δ|<4px）的事件视为程序滚动残余，不翻 stick；
   *  真实用户滚动落点必然漂移，不受影响 */
  const lastJumpScrollRef = useRef(0)
  /** 浮标显隐：仅 stick=false 时展示（订阅 boolean，变化才重渲染） */
  const [showBackToBottom, setShowBackToBottom] = useState(false)
  /** 额外展开的较早消息条数（渐进加载）：所有会话默认只渲染最近 COLLAPSE_PAGE 条，
   *  上滑到顶再放一页。切走即重置（见下方渲染期重置块） */
  const [expandedCount, setExpandedCount] = useState(0)
  /** 加载更早消息前记录的「内容高度 - 滚动位置」，用于加载后补偿，避免视口跳跃 */
  const loadAnchorRef = useRef(0)
  /** 单页加载中的节流锁：惯性滚动会在一帧内多次触顶 */
  const loadingRef = useRef(false)
  /** 合帧跳底的 rAF 句柄：一帧内多次消息变更合并成一次 scrollTop 写 */
  const rafRef = useRef<number | undefined>(undefined)
  /** 跳底后监听内容区高度变化的 ResizeObserver：视口外消息真实高度替换估算高度时
   *  scrollHeight 暴涨但不产生 scroll 事件（WebKitGTK 无 scroll anchoring），由它补跳 */
  const resizeObsRef = useRef<ResizeObserver | undefined>(undefined)
  useEffect(() => () => {
    if (rafRef.current !== undefined) window.cancelAnimationFrame(rafRef.current)
    resizeObsRef.current?.disconnect()
  }, [])

  // 切走即重置折叠：换会话时回到「最近 20 条」，避免长会话展开后在来回切换中
  // 一直带着大 DOM（用户口径：切走即重置）。在渲染期重置（React 官方
  // adjust-state-when-props-change 模式）：提交的 DOM 直接就是新会话的折叠窗口，
  // 切会话跳底不会先量到旧展开高度，也不需要「重置 effect + 补跳」两段式
  const [renderedSessionId, setRenderedSessionId] = useState(sessionId)
  // 进入会话时冻结的「上方隐藏条数」基线（2026-12-23）：hiddenCount 由它与
  // expandedCount 推导，不随 messages.length 增长；换会话时与 expandedCount 一同重置
  const [enterHidden, setEnterHidden] = useState(() => Math.max(0, messages.length - COLLAPSE_PAGE))
  if (renderedSessionId !== sessionId) {
    setRenderedSessionId(sessionId)
    setExpandedCount(0)
    setEnterHidden(Math.max(0, messages.length - COLLAPSE_PAGE))
    // 切会话清残留：上一会话的补偿锚点不带走——锚点错会推歪新会话的滚动补偿
    loadAnchorRef.current = 0
  }

  // 折叠窗口（所有会话统一，2026-12-23）：进入会话只挂最近 COLLAPSE_PAGE 条，上滑到顶
  // 再放一页（用户口径 2026-12-09：默认 20 条 + 渐进加载）。此前运行中会话不折叠
  // （hiddenCount 强制 0），点进正在流式的长会话要在点击那一帧同步挂载全部历史（每条
  // 都过 react-markdown 解析，content-visibility 只省 layout/paint 省不掉 JS），点击
  // 响应被挂载挤死；流结束后回到折叠还造成二次全量挂载。
  const activeNow = currentStreaming || visibleActiveStreams({ activeStreams, dismissedStreams })
    .some((s) => s.sessionId === sessionId)
  // 基线冻结于进入会话那一刻（enterHidden），流式追加的消息全部可见（用户上滑阅读时
  // 在读消息不会被新 delta 顶走）；对非活动会话等价于旧公式（len 不变）；min 钳制防
  // 消息减少后基线超过实际条数
  const hiddenCount = Math.max(0, Math.min(enterHidden, messages.length - 1) - expandedCount)
  const visibleMessages = hiddenCount > 0 ? messages.slice(hiddenCount) : messages

  /** 程序化滚动一律瞬时跳底（scrollTop 直设，无动画）：瞬时滚动只触发一次 scroll
   *  事件且距底≈0，stick 不会被误判；smooth 长距离动画途中的 scroll 事件距底>64px
   *  会把 stick 打成 false，跟随随之停摆（动画没滚完就「停在中途」的根源） */
  const jumpToBottom = () => {
    const el = bottomRef.current?.parentElement?.parentElement
    if (el) {
      el.scrollTop = el.scrollHeight
      lastJumpScrollRef.current = el.scrollTop
    }
  }

  /** 合帧跳底：rAF 把一帧内的多次消息变更合并成一次 scrollTop 写——每次「读
   *  scrollHeight + 写 scrollTop」都强制 reflow，长会话高频 delta 下逐条跳底
   *  会拖慢流式渲染。回调复核 stick：本帧内用户已上滑（wheel 置 false）则不拽 */
  const scheduleJump = () => {
    if (rafRef.current !== undefined) return
    rafRef.current = window.requestAnimationFrame(() => {
      rafRef.current = undefined
      if (stickToBottom.current) jumpToBottom()
    })
  }

  /** 跳底后监听内容区高度变化补跳（替代原 20 帧结算循环）：视口外消息真实高度替换
   *  估算高度时 scrollHeight 暴涨但不产生 scroll 事件，scrollTop 原地不动 = 落点停在半路。
   *  高度稳定后 observer 自然静默；距底 ≤2px 不写 scrollTop，防自激循环。
   *  用户上滑（stick=false）时不拽——不给「往上翻历史」的用户硬拉。 */
  const settleToBottom = () => {
    const el = bottomRef.current?.parentElement?.parentElement
    if (!el) return
    if (resizeObsRef.current) return // 已在监听：高度变化时自动补跳，无需重挂
    const obs = new ResizeObserver(() => {
      const box = bottomRef.current?.parentElement?.parentElement
      if (!box) return
      const dist = box.scrollHeight - box.scrollTop - box.clientHeight
      if (dist > 2 && stickToBottom.current) jumpToBottom()
    })
    obs.observe(el.firstElementChild as Element | null ?? el)
    resizeObsRef.current = obs
  }

  /** 进入会话与回合开始的跳底（useLayoutEffect：绘制前执行，用户看不到中间态）。
   *  进会话：无条件瞬时跳底并恢复跟随——旧逻辑靠「消息条数变化」顺带滚动，两个会话
   *  条数相同时不触发，从会话列表进来就停在顶部；已停止与正在运行的会话都走这里。
   *  回合开始（本会话由非活跃→活跃）：新回合首条消息随本帧提交，无条件跳底恢复跟随，
   *  免得依赖消息数变化 effect 晚一帧闪动。判定用复合活跃态（streamingSessions ∪
   *  activeStreams）：后端轮询的 activeStreams 可能先于本窗口的 streamingSessions
   *  翻真，只看后者会漏掉回合开始的跳底。 */
  const prevActiveRef = useRef(activeNow)
  const enteredSessionRef = useRef<string | null>(null)
  /** 同会话重复点击的进入信号：比对 tick 变化而非 `> 0`——后者在首次 bump 后恒真，
   *  effect 因 activeNow 变化重跑时（如流结束 true→false）会误判「进入会话」跳底 */
  const prevEnterTickRef = useRef(sessionEnterTick)
  useLayoutEffect(() => {
    const tickBumped = sessionEnterTick !== prevEnterTickRef.current
    prevEnterTickRef.current = sessionEnterTick
    const sessionChanged = enteredSessionRef.current !== sessionId || tickBumped
    enteredSessionRef.current = sessionId
    const roundStarted = activeNow && !prevActiveRef.current
    prevActiveRef.current = activeNow
    if (!sessionChanged && !roundStarted) return
    stickToBottom.current = true
    setShowBackToBottom(false)
    lastCount.current = messages.length
    jumpToBottom()
    // WebKitGTK 无 scroll anchoring：跳底时视口外消息还是 120px 估算高度，真实高度
    // 替换后 scrollHeight 暴涨把落点顶离底部且无 scroll 事件可依（Chrome 探针实证），
    // 追加逐帧结算补跳；Chrome 有 anchoring 时 dist≈0，循环当帧即收敛，无害
    settleToBottom()
    // messages.length 不入 deps：跳底读的是本次提交的 DOM，消息数变化由下方跟随 effect 处理
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [sessionId, activeNow, sessionEnterTick])

  /** 全局快捷键 Ctrl+↓：跳到底部并恢复跟随（用户可能在半路滚动过）。
   *  与「回到底部」按钮同款收尾——清掉浮标、重置 stick、逐帧结算补跳。 */
  useEffect(() => {
    const onJump = () => {
      stickToBottom.current = true
      setShowBackToBottom(false)
      jumpToBottom()
      settleToBottom()
    }
    window.addEventListener(SCROLL_TO_BOTTOM_EVENT, onJump)
    return () => window.removeEventListener(SCROLL_TO_BOTTOM_EVENT, onJump)
  }, [])

  /** 滚动监听（最新版持有于 handleScrollRef，供原生监听调用）：判定用户是否离底
   *  （程序化 scrollIntoView 也会触发，但距底≈0 不会误判离底）；
   *  触顶（≤48px）时再放一页较早消息 */
  const handleScroll = () => {
    // 跳底落点漂移判别：事件落点与跳底落点一致（|Δ|<4px）说明没有人真滚——高度替换把距底量
    // 推大造成的「假离底」，不翻 stick（否则补跳被误终止、页面停在中途）。真实用户滚动落点
    // 必然漂移，不受影响。原 100ms 时间窗口已删（2026-12-18）：落点判别足以覆盖，且不受
    // 流式 delta 连发导致的窗口持续灼热影响
    const el = bottomRef.current?.parentElement?.parentElement
    if (!el) return
    if (Math.abs(el.scrollTop - lastJumpScrollRef.current) < 4) return
    const distance = el.scrollHeight - el.scrollTop - el.clientHeight
    // 回到底部附近 → 恢复跟随；离底超阈值 → 暂停（含程序滚动后用户的后续上滑）
    stickToBottom.current = distance <= NEAR_BOTTOM_PX
    setShowBackToBottom(!stickToBottom.current)
    if (el.scrollTop <= 48) loadEarlier(el)
  }

  /** 用户上滑意图监听（wheel：滚轮/触控板）：跳底后 100ms 静默窗口会吞 scroll 事件
   *  （流式 delta 连发让窗口持续灼热），用户上滑在窗口内被无视、下个 delta 又被拽回底
   *  ——「流式跑得快时往上滚会被弹回」的根源。wheel 在滚动发生前就携带意图，直接暂停
   *  跟随（scroll 被吞时 handleScroll 挂不了）。内容不足一屏时
   *  无跟随可言，直接忽略（避免误报浮标）。 */
  const handleWheel = (e: WheelEvent) => {
    const el = bottomRef.current?.parentElement?.parentElement
    if (!el || el.scrollHeight <= el.clientHeight) return
    if (e.deltaY >= 0) return // 向下滚交给 scroll 事件处理（回底恢复跟随）
    stickToBottom.current = false
    setShowBackToBottom(true)
  }

  /** 加载一页更早消息（滚动触顶与顶部哨兵共用）：节流防惯性滚动一帧内重复累加 */
  const loadEarlier = (el: HTMLElement) => {
    if (hiddenCount <= 0 || loadingRef.current) return
    loadingRef.current = true
    // 记录加载前的「内容高度 - 滚动位置」：加载后按差值补偿 scrollTop，避免新内容把视口顶飞
    loadAnchorRef.current = el.scrollHeight - el.scrollTop
    setExpandedCount((n) => n + COLLAPSE_PAGE)
  }

  // 原生监听需要拿到「最新一版」handleScroll（它闭包了 hiddenCount 等渲染期值）
  const handleScrollRef = useRef(handleScroll)
  handleScrollRef.current = handleScroll
  const handleWheelRef = useRef(handleWheel)
  handleWheelRef.current = handleWheel

  // 滚动监听接管：滚动容器是父级的 .chat-body（MessageList 拿不到它的 JSX onScroll），
  // 用原生监听挂到父元素上——否则滚动事件永远不触发（2026-12-09 实测：滑到顶不加载）。
  // add/remove 必须经同一个稳定包装函数：直接挂 handleScrollRef.current 的话，卸载时
  // ref 已换成新版 handler，removeEventListener 移除不掉旧版 → 每次切会话泄漏僵尸监听
  useEffect(() => {
    const el = bottomRef.current?.parentElement?.parentElement
    if (!el) return
    const onScroll = () => handleScrollRef.current()
    const onWheel = (e: WheelEvent) => handleWheelRef.current(e)
    el.addEventListener('scroll', onScroll, { passive: true })
    el.addEventListener('wheel', onWheel, { passive: true })
    return () => {
      el.removeEventListener('scroll', onScroll)
      el.removeEventListener('wheel', onWheel)
    }
    // 消息数变化也要重挂：空会话先渲染空态分支（bottomRef 未挂载），首条消息到位后才有滚动容器
  }, [sessionId, messages.length > 0])

  /** 一键回到底部并恢复跟随（瞬时跳，不用 smooth：理由同 jumpToBottom） */
  const scrollToBottom = () => {
    stickToBottom.current = true
    setShowBackToBottom(false)
    jumpToBottom()
  }

  /** 静置自动回底（仅进行中的会话）：用户 5s 无任何操作 → 跳底并恢复跟随。
   *  口径三条，缺一不可：
   *   ① 会话有活跃流（activeNow）——已结束的会话没人盯着进度，拽回底只是打扰；
   *   ② 窗口可见（visibilityState=visible）——最小化的窗口不该动视口；
   *   ③ 真实交互才算「活动」：滚轮/按键/指针按下都重置计时，用户正在翻历史或打字时
   *      不打断（5s 静置意味着人已经放手，正是回底的时机）。
   *  跳底只触发一次，之后流式新内容由 stick 跟随接管。 */
  const IDLE_JUMP_MS = 5000
  const activeNowRef = useRef(activeNow)
  activeNowRef.current = activeNow
  const jumpToBottomRef = useRef(jumpToBottom)
  jumpToBottomRef.current = jumpToBottom
  useEffect(() => {
    const el = bottomRef.current?.parentElement?.parentElement
    if (!el) return
    let timer: number | undefined
    const schedule = () => {
      if (timer !== undefined) window.clearTimeout(timer)
      timer = window.setTimeout(() => {
        timer = undefined
        if (!activeNowRef.current) return
        if (document.visibilityState !== 'visible') return
        const box = bottomRef.current?.parentElement?.parentElement
        if (!box) return
        const dist = box.scrollHeight - box.scrollTop - box.clientHeight
        if (dist <= 4) return // 已在底部，不动
        stickToBottom.current = true
        setShowBackToBottom(false)
        jumpToBottomRef.current()
      }, IDLE_JUMP_MS)
    }
    const onActivity = () => schedule()
    el.addEventListener('wheel', onActivity, { passive: true })
    window.addEventListener('keydown', onActivity)
    window.addEventListener('pointerdown', onActivity)
    schedule()
    return () => {
      if (timer !== undefined) window.clearTimeout(timer)
      el.removeEventListener('wheel', onActivity)
      window.removeEventListener('keydown', onActivity)
      window.removeEventListener('pointerdown', onActivity)
    }
    // activeNow 入依赖：活跃态翻转时重启计时，避免流刚开始就错过回底时机
  }, [sessionId, messages.length > 0, activeNow])

  /** 回到最新进度：滚到最后一个回复过程状态行（最新回合的 turn-process 头，不一定是底部
   *  ——下方还有块尾与正文）。长会话往上翻历史后一键回当前进度；同时恢复跟随 */
  const scrollToLatestTurn = () => {
    const el = bottomRef.current?.parentElement?.parentElement
    if (!el) return
    stickToBottom.current = true
    setShowBackToBottom(false)
    const heads = el.querySelectorAll('.turn-process__header')
    const target = heads[heads.length - 1]
    if (target) {
      target.scrollIntoView({ block: 'start' })
      // 记录实际落点：scrollIntoView 触发的 scroll 事件由落点判别吃掉，防距底>64 误判离底
      lastJumpScrollRef.current = el.scrollTop
    } else {
      jumpToBottom()
    }
  }

  useEffect(() => {
    const prevCount = lastCount.current
    const countChanged = messages.length !== prevCount
    lastCount.current = messages.length
    // 新消息/流式更新都跳底（scheduleJump 合帧：一帧多次变更只做一次 scrollTop 写，
    // 高频 delta 下逐条「读高度+写位置」强制 reflow 会拖慢渲染）——content 长度只是
    // 高度的近似，工具轨迹、usage 徽章、代码块闭合重排、图片加载都会在 content 不变时
    // 增高，漏滚就停在半路。
    // 用户已上滑（stickToBottom=false）时不强拽：思考过程想看多久看多久。
    // 冷会话首达（0→N）：进会话 effect 已在空态消费过，这里的单次 scheduleJump 会落在
    // content-visibility 估算高度上（空态锚点修复前整段跳底直接空转），真实高度替换后
    // 无人补跳、页面停在中途——走完整 settleToBottom 重开结算窗口
    if ((countChanged || currentStreaming) && stickToBottom.current) {
      // 冷会话首达（prevCount=0→N）：进会话 effect 已在空态消费过，单次 scheduleJump
      // 会落在 content-visibility 估算高度上，真实高度替换后无人补跳、页面停在中途——
      // 走完整 settleToBottom 重开结算窗口
      if (countChanged && prevCount === 0 && messages.length > 0) {
        settleToBottom()
      } else {
        scheduleJump()
      }
    }
  }, [messages, currentStreaming])

  // 加载更早消息后补偿滚动位置：新内容插在上方会让视口「往下掉」，按加载前记录的
  // (scrollHeight - scrollTop) 差值补偿，用户的阅读位置保持不动。
  // useLayoutEffect（非 useEffect）：补偿必须在 expandedCount 提交后的同一帧绘制前
  // 生效，用 useEffect 会先以未补偿位置绘制一帧，视口闪跳
  useLayoutEffect(() => {
    const el = bottomRef.current?.parentElement?.parentElement
    if (!el || !loadAnchorRef.current) return
    const delta = el.scrollHeight - el.scrollTop - loadAnchorRef.current
    if (delta > 0) el.scrollTop += delta
    loadingRef.current = false
  }, [expandedCount])

  if (messages.length === 0) {
    // 空态也挂 bottomRef 锚点：冷会话切换瞬间 messages 尚未到达，若这里 early return
    // 不带 ref，下方进会话 layout effect 里 bottomRef 解析出 null，jumpToBottom 空转；
    // 等消息挂载时 effect 已消费过 deps 不再重跑——页面停在新会话顶部（真机实证）。
    // 锚点常驻后首跳在空列表落地，消息挂载后的 scrollHeight 暴涨由 settleToBottom 逐帧补跳
    return (
      <div className="message-list message-list--empty">
        <div ref={bottomRef} />
        <div className="empty-hint">
          <div className="empty-hint__logo"><Icon.Logo /></div>
          <h2>你好，我是 HiMate</h2>
          <p>我可以帮你聊天问答、分析文档、深度调研、生成图片/语音/PPT。</p>
          {/* 草稿态可选归属项目/无项目任务；已转正的会话不显示 */}
          <DraftOwnerPicker />
          {/* 提示词模板卡片网格（能力标签行已并入卡片，点击即用） */}
          <EmptyTemplateCards />
        </div>
      </div>
    )
  }

  return (
    <div className="message-list">
      {/* 上下文压缩进度横幅：压缩/失败/完成三态（顶栏小字看不见，消息流顶部必须可见） */}
      {bannerNotice && <CompactionBanner notice={bannerNotice} />}
      {/* plan 存档横幅（独立槽）：与压缩横幅同时到达时各自展示，互不顶掉 */}
      {planBannerNotice && <CompactionBanner notice={planBannerNotice} />}
      {/* 待确认教训候选（拉取为主）：默认折叠一行轻提示，展开逐条采纳/丢弃（PLAN-LESSON-CONFIRM-LITE） */}
      <LessonPendingList
        candidates={lessonCandidates[sessionId] ?? []}
        onResolved={(id) => removeLessonCandidate(sessionId, id)}
      />
      {/* 会话进入时拉一次（历史遗留候选）；回合结束的补拉在 useSSE done 处 */}
      <LessonCandidateLoader onLoad={() => refreshLessonCandidates(sessionId)} sessionId={sessionId} />
      {/* 折叠提示：还有多少条更早消息未渲染（上滑到顶自动加载下一页） */}
      {hiddenCount > 0 && (
        <div className="message-list__earlier" role="status">
          上滑到顶部加载更早的 {Math.min(COLLAPSE_PAGE, hiddenCount)} 条（还有 {hiddenCount} 条未显示）
        </div>
      )}
      {visibleMessages.map((m, i) => (
        <MessageItem
          key={m.id}
          message={m}
          onRetry={
            m.role === 'assistant' && m.error
              // 只回溯到紧邻的纯文本用户消息：附件类（文件/图片）上传后 filePath 不在本地留存，无法原样重发
              ? (() => {
                  // 折叠后 i 是可见窗口内下标，回溯必须用全局下标
                  for (let j = messages.length - visibleMessages.length + i - 1; j >= 0; j--) {
                    const prev = messages[j]
                    if (prev.role === 'user') {
                      return !prev.fileName && !!prev.content?.trim()
                        ? () => requestRetry(sessionId, m.id)
                        : undefined
                    }
                  }
                  return undefined
                })()
              : undefined
          }
          /* 停止回合的重试入口（挂在上一条用户气泡的动作条里）：
             紧随其后且非流式的 assistant 消息被叫停（stopped）→ 用户气泡 hover 出重试 icon，
             点击按这条用户消息原样重发（requestRetry 管线按 messageId 回溯，传 assistant id
             即从它往前找用户消息，与错误重试同一条链路）；纯文本用户消息才有（附件类无法重发） */
          onRetryStoppedAssistant={
            m.role === 'user' && !m.fileName && !!m.content?.trim()
              // 折叠后 i 是可见窗口内下标，向前看必须用全局下标
              ? (() => {
                  const next = messages[messages.length - visibleMessages.length + i + 1]
                  return next && next.role === 'assistant' && next.stopped && !next.isStreaming
                    ? () => requestRetry(sessionId, next.id)
                    : undefined
                })()
              : undefined
          }
        />
      ))}
      <div ref={bottomRef} />
      {/* 浮标组：回到最新进度（最后一个状态行）+ 回到底部，用户上滑离底后出现 */}
      {showBackToBottom && (
        <>
          <button type="button" className="message-list__back-turn" onClick={scrollToLatestTurn} aria-label="回到最新进度" data-tip="回到最新进度（最后一个状态行，恢复跟随）">
            <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
              {/* lucide arrow-up-to-line：箭头回到顶线（状态行在最新回合气泡顶部） */}
              <path d="M5 3h14" />
              <path d="m18 13-6-6-6 6" />
              <path d="M12 13v8" />
            </svg>
          </button>
          <button type="button" className="message-list__back-bottom" onClick={scrollToBottom} aria-label="回到底部" data-tip="回到底部（恢复自动跟随）">
            <Icon.Chevron />
          </button>
        </>
      )}
    </div>
  )
}
