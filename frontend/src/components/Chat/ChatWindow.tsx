import { useEffect, useState, type CSSProperties } from 'react'
import { useShallow } from 'zustand/react/shallow'
import { COMPACTION_TTL_MS, useChatStore, visibleActiveStreams } from '../../stores/chatStore'
import { fetchGitRepo, getClientId } from '../../api/client'
import { fontFamilyStack, useUiStore } from '../../stores/uiStore'
import { hydrateAccent, hydrateTheme } from '../../stores/themeStore'
import Sidebar from './Sidebar'
import MessageList from './MessageList'
import InputArea from './InputArea'
import ConfirmPanel from './ConfirmPanel'
import PlanExecPanel from './PlanExecPanel'
import TaskRail from './TaskRail'
import InterruptedTurnBanner from './InterruptedTurnBanner'
import { fmtTokens } from './ContextRing'
import { compactionScopeText, llmRetryText } from '../../utils/compaction'

import SettingsPage from '../Settings/SettingsPage'
import SceneCenterPage from '../Scenes/SceneCenterPage'
import StatsPage from '../Stats/StatsPage'
import GitPanelPage from '../Git/GitPanelPage'
import ThemePicker from '../Theme/ThemePicker'
import { PromptTemplateDialogs } from './PromptTemplates'
import FileDock from './FileDock'
import TerminalPanel from './TerminalPanel'
import DirectoryPickerDialog from './DirectoryPickerDialog'
import CursorGlow from './CursorGlow'
import ShortcutsHelp from './ShortcutsHelp'
import { useAppShortcuts } from '../../hooks/useAppShortcuts'
import PanelErrorBoundary from './PanelErrorBoundary'
import { openDockView, openFilePreview, usePreviewStore } from '../../stores/previewStore'
import { useSSE } from '../../hooks/useSSE'
import './ChatWindow.scss';

/** 聊天主窗口: 侧边栏 + 主区(Header + 消息列表 + 输入区)。
 *
 * <p>布局参考 ChatGPT/Claude: 左侧固定侧边栏 + 右侧主聊天区铺满剩余宽度。
 * 窄屏时侧边栏可收起(汉堡按钮切换)。
 */
export default function ChatWindow() {
  // 应用级快捷键（Ctrl+N 新会话 / Ctrl+K 搜会话 / Ctrl+. 停止生成 / Ctrl+/ 一览 等）
  useAppShortcuts()
  // 快捷键一览面板开关：全局快捷键与侧栏入口都经同一个事件打开
  const [shortcutsOpen, setShortcutsOpen] = useState(false)
  useEffect(() => {
    const onToggle = () => setShortcutsOpen((v) => !v)
    window.addEventListener('himate:toggle-shortcuts-help', onToggle)
    return () => window.removeEventListener('himate:toggle-shortcuts-help', onToggle)
  }, [])

  // 逐字段 selector（rerender-derived-state）：全量订阅会让 messages 的每帧 token delta
  // 重渲染整个布局树（Sidebar + 主区 + 路由页面）。字段各自订阅，只在真正用到的字段变化时重渲染。
  // 动作类（refreshActiveStreams/refreshPresence）引用稳定，合并一条 shallow 订阅。
  const isProcessing = useChatStore((s) => s.isProcessing)
  const busySessions = useChatStore((s) => s.busySessions)
  const streamingSessions = useChatStore((s) => s.streamingSessions)
  const activeStreams = useChatStore((s) => s.activeStreams)
  const dismissedStreams = useChatStore((s) => s.dismissedStreams)
  const sessionId = useChatStore((s) => s.sessionId)
  const presenceCounts = useChatStore((s) => s.presenceCounts)
  const compactions = useChatStore((s) => s.compactions)
  const pendingOutbox = useChatStore((s) => s.pendingOutbox)
  const planNotices = useChatStore((s) => s.planNotices)
  const { refreshActiveStreams, refreshPresence } = useChatStore(
    useShallow((s) => ({ refreshActiveStreams: s.refreshActiveStreams, refreshPresence: s.refreshPresence })),
  )
  const { streamChat, isBusyBackingOff } = useSSE()
  // 登录通过后才挂载：补拉服务端历史会话（store 创建于登录页时首拉没有 token，401 空列表）
  useEffect(() => {
    void useChatStore.getState().syncFromServer()
    // 主题与强调色服务端水合：localStorage 随桌面壳端口漂移整库丢失时从 app_config 拉回（失败静默）
    void hydrateTheme()
    void hydrateAccent()
  }, [])
  // 窄屏（≤768px）时侧边栏为覆盖层，初始即收起，避免遮住聊天区

  /** 观看端发件箱出箱（R3 + PLAN-SESSION-BUSY-QUEUE 2.2）：箱非空 && 该会话流已收尾
   *  && 本端没在生成 → 发出最早一条。每轮 interval 最多发一条（串行）；queued 气泡随
   *  入箱消息保留为历史。出箱时摘掉气泡的「排队中」徽章（R6.3）——消息此刻真正发出，
   *  不再是待发状态。
   *  守卫（2.2）：① closing 条目不挡出箱（收尾期残留只多卡一拍）；② 排队期间用户已
   *  叫停该会话 → 弃发并补取消提示（对齐旧盲重试的再叫停语义）；③ 排队超 60s → 弃发
   *  并补错误卡（对齐旧 5 次重试 ~28s 必有反馈的兜底，防「永远排队中」）。
   *  守卫判定必须在「阻挠分支」之前：流一直 active 时本函数直接 return，若守卫只在出箱
   *  路径判定，超时/叫停永远走不到——徽章会永久挂在「排队中」（守卫失效）。故先 peek
   *  箱头做守卫判定，命中即弃发（dequeue 出的正是箱头）。 */
  function drainOutbox() {
    const st = useChatStore.getState()
    let sent = false // 每轮最多发一条（串行）：发出后本轮不再发，下轮续发
    for (const sid of Object.keys(st.pendingOutbox ?? {})) {
      const queued = st.pendingOutbox[sid]
      if (!queued || queued.length === 0) continue
      const peek = queued[0]
      const enqueuedAt = peek._enqueuedAt ?? 0
      const dismissedAt = st.dismissedStreams[sid]
      // 排队等待期间用户叫停了该会话的流：该条不再发出（叫停语义覆盖入箱时刻）
      // 仅当入箱时刻可知（enqueuedAt > 0）才判定——老数据/水合数据缺该字段，
      // 此时任何 dismissed 记录都会误判「叫停」而误杀待发消息
      const stoppedWhileQueued = enqueuedAt > 0
        && dismissedAt !== undefined && dismissedAt > enqueuedAt
      // 排队超时（锁被长时间占着 / 出箱条件迟迟不满足）：放弃并给出可见反馈
      const timedOut = enqueuedAt > 0 && Date.now() - enqueuedAt > 60_000
      if (stoppedWhileQueued || timedOut) {
        const head = st.dequeueOutbox(sid)
        if (head) {
          if (head.clientUserMessageId) {
            st.updateMessage(head.clientUserMessageId, { queued: false }, sid)
          }
          st.addMessage({
            id: `qdrop-${head.clientUserMessageId ?? Date.now()}`,
            role: 'assistant',
            type: 'text',
            content: '',
            isStreaming: false,
            error: stoppedWhileQueued
              ? '该消息已因停止操作取消，不再发送。如仍需要请重新发送。'
              : '排队超时：当前会话长时间被占用，本条消息未能自动发出，请稍后重试。',
            errorCode: 'SESSION_BUSY',
          }, sid)
        }
        continue
      }
      // 该会话仍被占着 → continue 看下一个会话（return 会挡住其他会话的排队消息，
      // 多会话并排时第一个 busy 会话饥饿后面所有会话）
      const stillStreaming = st.activeStreams.some((s) => s.sessionId === sid && !s.closing)
      const localBusy = (st.busySessions[sid] ?? 0) > 0
      // 撞锁退避中（SESSION_BUSY 后 3s 内）：不出箱——出箱必再撞锁，白打一次请求
      // 且 setProcessing 翻转闪屏（2026-12-24 排队闪屏修复）
      if (stillStreaming || localBusy || sent || isBusyBackingOff(sid)) continue
      const head = st.dequeueOutbox(sid)
      if (head) {
        if (head.clientUserMessageId) {
          st.updateMessage(head.clientUserMessageId, { queued: false }, sid)
        }
        void streamChat(head, sid)
        sent = true
      }
    }
  }

  const [isNarrow, setIsNarrow] = useState(() => window.matchMedia('(max-width: 768px)').matches)
  const [collapsed, setCollapsed] = useState(isNarrow)
  // 桌面窄侧栏（icon 栏）偏好存 uiStore（localStorage 持久化）：出厂默认宽侧栏，
  // 设置 → 界面 可改默认；顶栏/侧栏切换键写同一偏好，下次启动恢复
  const sidebarMode = useUiStore((s) => s.sidebarMode)
  const setSidebarMode = useUiStore((s) => s.setSidebarMode)
  const toggleSidebarMode = () => setSidebarMode(sidebarMode === 'rail' ? 'wide' : 'rail')
  // 顶栏汉堡键（聊天/场景页共用）：窄屏开关覆盖层，桌面切换宽窄侧栏
  const toggleSidebar = () => (isNarrow ? setCollapsed((v) => !v) : toggleSidebarMode())
  const sidebarToggleLabel = isNarrow ? '切换侧边栏' : sidebarMode === 'rail' ? '展开侧边栏' : '收起为窄侧栏'
  // 顶栏「打开文件夹」：选目录后在右侧文件 dock 里开该目录标签（2026-12-17）
  const [folderPickerOpen, setFolderPickerOpen] = useState(false)
  // 场景中心：独立页面（原抽屉移除）；视图放 uiStore 共享（Sidebar 据此点亮导航项 active 态）
  const view = useUiStore((s) => s.view)
  // Git 入口显隐：会话当前工作目录是不是 git 仓库（非仓库不露出图标；切会话重探）
  const [gitRepo, setGitRepo] = useState<{ repoPath?: string } | null>(null)
  useEffect(() => {
    if (view !== 'chat') return
    let cancelled = false
    // 先收旧仓库信息，避免切到非仓库会话时上一会话的入口残留
    setGitRepo(null)
    // 探测失败（后端未起/网络抖动）不静默吞掉：延迟 2s 重试一次，仍失败才放弃——
    // 否则 git 仓库会话的入口图标凭空消失且整会话不恢复，极难排查
    const probe = () => fetchGitRepo(sessionId).then((p) => {
      if (!cancelled) setGitRepo(p.isRepo ? { repoPath: p.repoPath } : null)
      return p.isRepo === true
    }).catch(() => false)
    void probe().then((ok) => {
      if (ok || cancelled) return
      setTimeout(() => { if (!cancelled) void probe() }, 2000)
    })
    return () => { cancelled = true }
  }, [sessionId, view])
  // 内嵌终端面板开关（持久化；后端总闸默认关，未启用时连接会被拒绝并提示）
  const terminalOpen = useUiStore((s) => s.terminalOpen)
  const setTerminalOpen = useUiStore((s) => s.setTerminalOpen)
  // 聊天正文字号：经 CSS 变量注入消息区（气泡正文/标题相对缩放），设置 → 界面可调
  const chatFontSize = useUiStore((s) => s.chatFontSize)
  const chatFontFamily = useUiStore((s) => s.chatFontFamily)
  // hash 同步依赖草稿变化（#/new ↔ #/new/:projectId），订阅之
  const draft = useChatStore((s) => s.draft)

  // Ctrl+` 切换内嵌终端（capture 阶段拦截，避免被输入框当成普通字符）
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.ctrlKey && !e.altKey && !e.metaKey && (e.key === '`' || e.code === 'Backquote')) {
        e.preventDefault()
        useUiStore.getState().setTerminalOpen(!useUiStore.getState().terminalOpen)
      }
    }
    window.addEventListener('keydown', onKey, true)
    return () => window.removeEventListener('keydown', onKey, true)
  }, [])

  // ===== hash 路由：#/chat/:sessionId、#/new[/:projectId]、#/scenes、#/stats、#/git、#/settings =====
  // 读：首次挂载 + hashchange（刷新/直链/前进后退都恢复视图与会话上下文）
  useEffect(() => {
    const applyRoute = () => {
      const hash = window.location.hash
      if (hash.startsWith('#/scenes')) {
        useUiStore.getState().setView('scenes')
        return
      }
      if (hash.startsWith('#/stats')) {
        useUiStore.getState().setView('stats')
        return
      }
      if (hash.startsWith('#/git')) {
        // 旧直链兼容：#/git 不再切整页，改为在当前会话里展开右栏的 Git 视图
        useUiStore.getState().setView('chat')
        openDockView('git')
        return
      }
      if (hash.startsWith('#/settings')) {
        useUiStore.getState().setView('settings')
        return
      }
      useUiStore.getState().setView('chat')
      if (hash.startsWith('#/new')) {
        // 草稿路由：#/new=无归属；#/new/:projectId=预绑定项目（项目已删则转正时按无归属落库）
        const projectId = hash.startsWith('#/new/') ? decodeURIComponent(hash.slice('#/new/'.length)) : null
        useChatStore.getState().newSession(projectId) // 已停在同归属草稿上时 no-op
        return
      }
      const m = hash.match(/^#\/chat\/(.+)$/)
      if (m) {
        const id = decodeURIComponent(m[1])
        if (id !== useChatStore.getState().sessionId) useChatStore.getState().switchSession(id)
      }
    }
    applyRoute()
    window.addEventListener('hashchange', applyRoute)
    return () => window.removeEventListener('hashchange', applyRoute)
  }, [])

  // 写：视图/会话变化 → 同步 hash。replaceState 不触发 hashchange（避免回环）；
  // 状态一律从 getState() 读——路由 effect 与本 effect 同批挂载，闭包值还是路由前的旧状态
  useEffect(() => {
    const st = useChatStore.getState()
    const v = useUiStore.getState().view
    const desired = v === 'scenes'
      ? '#/scenes'
      : v === 'stats'
        ? '#/stats'
        : v === 'git'
          ? '#/git'
          : v === 'settings'
            ? window.location.hash.startsWith('#/settings/')
              ? window.location.hash
              : '#/settings'
            : st.draft && st.draft.id === st.sessionId
              ? (st.draft.projectId ? `#/new/${encodeURIComponent(st.draft.projectId)}` : '#/new')
              : `#/chat/${encodeURIComponent(st.sessionId)}`
    if (window.location.hash !== desired) history.replaceState(null, '', desired)
  }, [view, sessionId, draft])

  // ModelPicker/InputArea/Sidebar 派发的 open-settings 事件 → 主区切到设置页面
  useEffect(() => {
    const open = () => useUiStore.getState().setView('settings')
    window.addEventListener('open-settings', open)
    return () => window.removeEventListener('open-settings', open)
  }, [])

  // 跨过断点时自动收起/展开，与 CSS 覆盖层模式保持同步
  useEffect(() => {
    const mq = window.matchMedia('(max-width: 768px)')
    const onChange = (e: MediaQueryListEvent) => {
      setIsNarrow(e.matches)
      setCollapsed(e.matches)
    }
    mq.addEventListener('change', onChange)
    return () => mq.removeEventListener('change', onChange)
  }, [])

  // 轮询服务端活跃流（3s）：驱动跨浏览器"正在聊天"动效与自动接入；
  // 顺带驱动观看端发件箱（PLAN-MULTI-CLIENT-SESSION R3）：流收尾（不在 activeStreams）
  // 且本端没在生成时，串行逐条发出排队消息（每轮最多一条，下轮续发，天然串行）
  useEffect(() => {
    // 挂载即先刷一次并立刻尝试出箱：刷新页面后水合的箱子若锁已空，不必等 3s 首 tick
    void refreshActiveStreams().then(() => drainOutbox())
    const timer = setInterval(() => {
      void refreshActiveStreams()
      void drainOutbox()
    }, 3000)
    return () => clearInterval(timer)
  }, [refreshActiveStreams])

  // 入箱后 1s 快速探测事件桥（PLAN-SESSION-BUSY-QUEUE 2.1e）：useSSE 探测派
  // outbox-probe → 先刷新活跃流（await，守卫判定基于最新状态）再立即出箱——
  // 只靠 3s 常驻轮询最快要等 3s，达不到 plan §5「锁空 ~1–2s 自动发出」目标。
  // 与常驻轮询双驱动：drainOutbox 内 dequeueOutbox 同步原子，天然防并发双发
  useEffect(() => {
    const onProbe = () => {
      void useChatStore.getState().refreshActiveStreams().then(() => drainOutbox())
    }
    window.addEventListener('outbox-probe', onProbe)
    return () => window.removeEventListener('outbox-probe', onProbe)
  }, [])

  // 会话连线窗口数心跳（/chat/presence：调用即续期本窗口在场）：随 3s 轮询刷新，
  // 顶栏徽章显示；切会话立即拉一次，interval 随 sessionId 重建
  useEffect(() => {
    if (!sessionId) return
    void refreshPresence(sessionId)
    const timer = setInterval(() => {
      void refreshPresence(sessionId)
    }, 3000)
    return () => clearInterval(timer)
  }, [sessionId, refreshPresence])

  // 当前会话是否在生成中（本窗口 / 本浏览器其他窗口 / 其他浏览器）；
  // 用户已叫停的旧流不计入（停止按钮语义）。
  // activeStreams 数据源=后端统一运行态登记表（R6.1）：chat 流与媒体回合同表——
  // 媒体回合此前不进任何列表，观看端全程错显「已处理」（R6.3 闭环点）。
  const busy = (isProcessing && !!busySessions[sessionId])
    || !!streamingSessions[sessionId]
    || visibleActiveStreams({ activeStreams, dismissedStreams }).some((s) => s.sessionId === sessionId)

  // 身份判定（R6.3）：活跃流的 ownerId 与本端 clientId 一致=发起端，否则=观看端。
  // ownerId 缺失（旧端/渠道无头）按发起端口径处理——不误判观看端。
  const sessionStream = visibleActiveStreams({ activeStreams, dismissedStreams })
    .find((s) => s.sessionId === sessionId)
  const isViewer = !!sessionStream?.ownerId && sessionStream.ownerId !== getClientId()

  // 上下文自动压缩提示：优先级高于「正在思考」——压缩本来就发生在下一轮请求之前，
  // 这段时间界面看着没动，必须告诉用户在干什么
  const compaction = compactions[sessionId]
  // 「压缩中」带兜底过期：进度事件丢失时不让提示一直挂着
  const compactionStale = !!compaction && Date.now() - compaction.receivedAt > COMPACTION_TTL_MS
  // 排队态（PLAN-SESSION-BUSY-QUEUE UI）：本会话发件箱非空 = 有消息在等锁，状态恒定不随
  // 出箱探测翻转——pendingOutbox 只在入箱/出箱成功时变化，probe 撞锁重入不触发（同 id 去重）
  const queuedCount = pendingOutbox[sessionId]?.length ?? 0
  let statusText = busy ? (isViewer ? '正在观看 · 另一端生成中' : '正在思考...') : '在线'
  let statusTitle = isViewer && busy ? '该会话正在另一端（其他窗口/浏览器）生成，本端只读观看；可随时停止' : ''
  if (queuedCount > 0) {
    statusText = `正在排队…（${queuedCount} 条待发）`
    statusTitle = '上一条回复还在生成，已发送的消息在队列中等待，收尾后自动发出'
  }
  if (compaction && !compactionStale) {
    if (compaction.type === 'llm_retry') {
      // 上游瞬态重试（退避期间没有输出）：状态字说明在等什么，不像卡死；悬浮给完整说明
      statusText = llmRetryText(compaction, true)
      statusTitle = `${llmRetryText(compaction)}。多次重试仍失败才会报错，可稍后手动重试`
    } else if (compaction.type === 'compacting') {
      statusText = '正在压缩上下文…'
      // 触发口径带进悬浮提示：讲清楚「为什么压缩」（增量/门/窗口），避免把总量误当触发线
      const scope = compactionScopeText(compaction)
      statusTitle = `${scope ? `${scope}；` : ''}正在浓缩成摘要（原文会归档，之后可以回查）`
    } else if (compaction.type === 'compacted' && !busy) {
      statusText = '上下文已压缩'
      const scope = compactionScopeText(compaction)
      statusTitle = compaction.estTokens != null && compaction.estTokensAfter != null
        ? `${scope ? `${scope}：` : ''}${fmtTokens(compaction.estTokens)} → ${fmtTokens(compaction.estTokensAfter)} tokens，原文已归档为检查点 #${compaction.checkpointSeq ?? '?'}`
        : '原文已归档，之后可以回查'
    } else if (compaction.type === 'compaction_failed' && !busy) {
      statusText = '上下文压缩失败'
      statusTitle = '摘要生成失败，已保留完整对话，稍后会重试'
    } else if (compaction.type === 'degraded' && !busy) {
      statusText = '上下文已整理'
      statusTitle = '较早的工具输出已归档为检查点（可用回查工具检索原文），窗口保持轻量'
    } else if (compaction.type === 'budget_half') {
      statusText = '工具轮数已过半'
      statusTitle = `已用 ${compaction.round ?? '?'} / ${compaction.roundsMax ?? '?'} 轮——agent 正在收敛产出`
    } else if (compaction.type === 'budget_low') {
      statusText = '工具轮数接近上限'
      statusTitle = `已用 ${compaction.round ?? '?'} / ${compaction.roundsMax ?? '?'} 轮——即将进入预算耗尽的分段续跑`
    }
  }
  // plan 存档提示（独立槽）：顶栏也有一行文案，别让它成为唯一无文案的事件类型
  const planNotice = planNotices[sessionId]
  if (planNotice && Date.now() - planNotice.receivedAt <= COMPACTION_TTL_MS && !busy) {
    statusText = '计划已存档'
    statusTitle = `存档路径：${planNotice.planPath ?? ''}（项目 docs/plans/，确认执行时可直接引用）`
  }
  // 终态提示（已压缩/失败）几秒后淡出，别一直盖住「在线」；组件需重渲染才来得及清
  useEffect(() => {
    const current = compactions[sessionId]
    // 「压缩中 / 上游重试中」由流收尾清理（clearStaleCompacting），不走定时淡出
    if (!current || current.type === 'compacting' || current.type === 'llm_retry') return
    const left = COMPACTION_TTL_MS - (Date.now() - current.receivedAt)
    const timer = setTimeout(() => useChatStore.getState().setCompaction(sessionId, null), Math.max(left, 0))
    return () => clearTimeout(timer)
  }, [compactions, sessionId])

  // plan 存档提示独立清理（独立槽位）：同样按 TTL 淡出，不与压缩提示共用计时
  useEffect(() => {
    const current = planNotices[sessionId]
    if (!current) return
    const left = COMPACTION_TTL_MS - (Date.now() - current.receivedAt)
    const timer = setTimeout(() => useChatStore.getState().setPlanNotice(sessionId, null), Math.max(left, 0))
    return () => clearTimeout(timer)
  }, [planNotices, sessionId])

  const sessionTitle = useChatStore((s) => s.sessions.find((x) => x.id === sessionId)?.title) ?? '新会话'
  // dock 模式（right/bottom）决定布局容器方向；切模式 FileDock 内部订阅即可，这里只跟 class
  const dockMode = usePreviewStore((s) => s.dockMode)

  return (
    <div className="app-layout">
      {/* 跟随光标的环境光斑（纯装饰层，fixed + pointer-events:none，不吃点击） */}
      <CursorGlow />
      <ShortcutsHelp open={shortcutsOpen} onClose={() => setShortcutsOpen(false)} />
      {isNarrow && !collapsed && (
        <div className="sidebar-backdrop" onClick={() => setCollapsed(true)} />
      )}
      <Sidebar
        collapsed={collapsed}
        rail={!isNarrow && sidebarMode === 'rail'}
        resizable={!isNarrow}
        onExpand={toggleSidebarMode}
        onToggle={() => setCollapsed((v) => !v)}
      />

      <main className="chat-main">
        {/* 提示词模板弹窗：常驻挂载（防丢编辑状态），与视图切换无关 */}
        <PromptTemplateDialogs />

        {view === 'scenes' ? (
          /* 场景中心页面：占满侧栏以外的整个主区 */
          <SceneCenterPage
            onToggleSidebar={toggleSidebar}
            sidebarToggleLabel={sidebarToggleLabel}
          />
        ) : view === 'stats' ? (
          /* 用量统计页面：token 与工具调用两维度（PLAN-USAGE-STATS） */
          <StatsPage
            onToggleSidebar={toggleSidebar}
            sidebarToggleLabel={sidebarToggleLabel}
          />
        ) : view === 'git' ? (
          /* Git 整页形态：仅由右栏的「展开到整页」进入（diff 在窄栏里读不了，需要整页宽度） */
          <GitPanelPage
            sessionId={sessionId}
            onToggleSidebar={toggleSidebar}
            sidebarToggleLabel={sidebarToggleLabel}
          />
        ) : view === 'settings' ? (
          /* 设置页面（原右侧抽屉） */
          <SettingsPage
            onToggleSidebar={toggleSidebar}
            sidebarToggleLabel={sidebarToggleLabel}
          />
        ) : (
          <>
            {/* 顶栏 */}
            <header className="chat-header">
          <button
            type="button"
            className="chat-header__menu"
            onClick={toggleSidebar}
            data-tip={sidebarToggleLabel}
            aria-label={sidebarToggleLabel}
          >
            <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round">
              <line x1="3" y1="6" x2="21" y2="6" /><line x1="3" y1="12" x2="21" y2="12" /><line x1="3" y1="18" x2="21" y2="18" />
            </svg>
          </button>
          <div className="chat-header__title">
            <h1>{sessionTitle}</h1>
          </div>
          <span className={`chat-header__status ${busy ? 'busy' : 'idle'}`} data-tip={statusTitle || undefined}>
            {statusText}
          </span>
          {(() => {
            // 会话连线窗口数（含本窗口；心跳丢失 15s 内掉线）：数字缺失/为 0 时不渲染，
            // 避免会话刚打开的一瞬闪个空徽章
            const n = presenceCounts[sessionId]
            if (!n) return null
            const tip = `${n} 个窗口正在看此会话（含本窗口；切到其他会话或关闭的窗口约 15s 内不再计入）`
            return (
              <span className="chat-header__presence" data-tip={tip}>
                <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
                  <path d="M17 21v-2a4 4 0 0 0-4-4H5a4 4 0 0 0-4 4v2" />
                  <circle cx="9" cy="7" r="4" />
                  <path d="M23 21v-2a4 4 0 0 0-3-3.87" />
                  <path d="M16 3.13a4 4 0 0 1 0 7.75" />
                </svg>
                {n}
              </span>
            )
          })()}
          {/* 顶栏右侧图标组：统一底托（带背景色的父容器）+ 更紧的图标间距 */}
          <div className="chat-header__actions">
            <ThemePicker />
          {/* 话题轨迹入口：在右栏展开话题视图（原独立遮罩抽屉） */}
          <button
            type="button"
            className="chat-header__settings"
            onClick={() => openDockView('topic')}
            data-tip="对话话题变化"
            aria-label="对话话题变化"
          >
            <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
              <path d="M3 17l5-6 4 3 5-7 4 4" />
              <circle cx="3" cy="17" r="1.4" />
              <circle cx="8" cy="11" r="1.4" />
              <circle cx="12" cy="14" r="1.4" />
              <circle cx="17" cy="7" r="1.4" />
              <circle cx="21" cy="11" r="1.4" />
            </svg>
          </button>
          <button
            type="button"
            className="chat-header__settings"
            onClick={() => {
              // 多标签语义（评审 2026-12-08）：收起/关闭已内移到面板，图标重复点击
              // 就是新建终端标签；面板未开时先开面板并补一个标签
              if (!terminalOpen) {
                setTerminalOpen(true)
                useUiStore.getState().ensureTerminalTab()
              } else {
                useUiStore.getState().openTerminalTab()
              }
            }}
            data-tip={terminalOpen ? '新建终端标签' : '打开终端 (Ctrl+`)'}
            aria-label={terminalOpen ? '新建终端标签' : '打开终端'}
          >
            <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
              <polyline points="4 17 10 11 4 5" />
              <line x1="12" y1="19" x2="20" y2="19" />
            </svg>
          </button>
          {/* Git 面板入口：只有会话归属目录是 git 仓库时才出现（顶栏终端图标之后） */}
          {gitRepo && (
            <button
              type="button"
              className="chat-header__settings"
              onClick={() => openDockView('git')}
              data-tip={gitRepo.repoPath ? `Git 面板 · ${gitRepo.repoPath}` : 'Git 面板'}
              aria-label="Git 面板"
            >
              <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
                <circle cx="6" cy="6" r="2.2" />
                <circle cx="6" cy="18" r="2.2" />
                <circle cx="18" cy="9" r="2.2" />
                <path d="M6 8.2v7.6" />
                <path d="M18 11.2v1.3a3.5 3.5 0 0 1-3.5 3.5H8.2" />
              </svg>
            </button>
          )}
          <button
            type="button"
            className="chat-header__settings"
            onClick={() => setFolderPickerOpen(true)}
            data-tip="打开文件夹"
            aria-label="打开文件夹"
          >
            <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
              <path d="M22 19a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h5l2 3h9a2 2 0 0 1 2 2z" />
            </svg>
          </button>
          </div>
          {/* 设置入口在侧栏品牌区尾部（rail 态在底部），顶栏不放齿轮 */}
        </header>

            {/* header 下方：聊天流 + 文件 dock 并排（bottom 模式切纵向堆叠） */}
            <div className={`chat-dock-layout ${dockMode === 'bottom' ? 'chat-dock-layout--bottom' : ''}`}>
              <div className="chat-flow">
                {/* 消息列表 */}
                {/* 消息列表（--chat-font-size/-family 注入气泡正文的字号与字体族基准） */}
                <div className="chat-body" style={{ '--chat-font-size': `${chatFontSize}px`, '--chat-font-family': fontFamilyStack(chatFontFamily) } as CSSProperties}>
                  <MessageList />
                </div>

                {/* 中断横幅：上次回复因重启被打断时提示一键重发（生成中不显示） */}
                {!busy && <InterruptedTurnBanner sessionId={sessionId} />}

                {/* 确认浮卡：常驻输入框正上方（滚动流里会被滚走看不见，2026-12-09 重设计；
                    多确认项时上方胶囊行切换，对标 coworker ask-user） */}
                <ConfirmPanel />

                {/* plan 执行确认卡（PLAN-MODE-EXEC）：plan 回合结束询问是否按计划执行 */}
                <PlanExecPanel />

                {/* 任务轨道（PLAN-TASK-RAIL）：右侧浮动层，todo_write 批次清单可视化，零任务零渲染 */}
                <TaskRail />

                {/* 输入区(含快捷工具栏) */}
                <InputArea />
              </div>
              <FileDock />
            </div>

            {/* 内嵌终端面板（拍板 Q1=B 底部固定高度）：WS 断开即杀 PTY，关闭面板结束进程；
                错误边界兜底——面板崩溃只塌面板，可重试，不白屏整个应用 */}
            {terminalOpen && (
              <PanelErrorBoundary>
                <TerminalPanel sessionId={sessionId} />
              </PanelErrorBoundary>
            )}

            {/* 顶栏「打开文件夹」：选目录 → 右侧文件 dock 开该目录标签 */}
            <DirectoryPickerDialog
              open={folderPickerOpen}
              onPick={(path) => {
                setFolderPickerOpen(false)
                const name = path.split(/[\\/]/).filter(Boolean).pop() || path
                openFilePreview(path, name)
              }}
              onClose={() => setFolderPickerOpen(false)}
            />
          </>
        )}
      </main>
    </div>
  )
}
