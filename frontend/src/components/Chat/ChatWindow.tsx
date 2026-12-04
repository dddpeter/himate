import { useEffect, useState } from 'react'
import { COMPACTION_TTL_MS, useChatStore } from '../../stores/chatStore'
import Sidebar, { Icon } from './Sidebar'
import MessageList from './MessageList'
import InputArea from './InputArea'
import ContextRing, { fmtTokens } from './ContextRing'
import SettingsDrawer from '../Settings/SettingsDrawer'
import SceneCenterDrawer from '../Scenes/SceneCenterDrawer'
import ModelPicker from '../ModelPicker/ModelPicker'
import './ChatWindow.css'

/** 聊天主窗口: 侧边栏 + 主区(Header + 消息列表 + 输入区)。
 *
 * <p>布局参考 ChatGPT/Claude: 左侧固定侧边栏 + 右侧主聊天区铺满剩余宽度。
 * 窄屏时侧边栏可收起(汉堡按钮切换)。
 */
export default function ChatWindow() {
  const { isProcessing, busySessions, streamingSessions, activeStreams, sessionId, refreshActiveStreams, compactions } = useChatStore()
  // 窄屏（≤768px）时侧边栏为覆盖层，初始即收起，避免遮住聊天区
  const [isNarrow, setIsNarrow] = useState(() => window.matchMedia('(max-width: 768px)').matches)
  const [collapsed, setCollapsed] = useState(isNarrow)
  const [drawerOpen, setDrawerOpen] = useState(false)
  // 场景中心抽屉（Sidebar「场景」入口经 open-scenes 事件打开）
  const [scenesOpen, setScenesOpen] = useState(false)
  // 模型选择器刷新版本号：抽屉关闭 / open-settings 事件后 +1
  const [pickerVersion, setPickerVersion] = useState(0)
  const [initialVersion] = useState(() => 1)

  // ModelPicker「管理模型档案」派发的 open-settings 事件 → 打开设置抽屉
  useEffect(() => {
    const open = () => setDrawerOpen(true)
    window.addEventListener('open-settings', open)
    // Sidebar「场景」入口 → 打开场景中心抽屉
    const openScenes = () => setScenesOpen(true)
    window.addEventListener('open-scenes', openScenes)
    return () => {
      window.removeEventListener('open-settings', open)
      window.removeEventListener('open-scenes', openScenes)
    }
  }, [])
  // 抽屉关闭后刷新档案列表（模型选择器保持最新）
  useEffect(() => {
    if (!drawerOpen) setPickerVersion((v) => v + 1)
  }, [drawerOpen])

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

  // 轮询服务端活跃流（3s）：驱动跨浏览器"正在聊天"动效与自动接入
  useEffect(() => {
    void refreshActiveStreams()
    const timer = setInterval(() => void refreshActiveStreams(), 3000)
    return () => clearInterval(timer)
  }, [refreshActiveStreams])

  // 当前会话是否在生成中（本窗口 / 本浏览器其他窗口 / 其他浏览器）
  const busy = (isProcessing && !!busySessions[sessionId])
    || !!streamingSessions[sessionId]
    || activeStreams.some((s) => s.sessionId === sessionId)

  // 上下文自动压缩提示：优先级高于「正在思考」——压缩本来就发生在下一轮请求之前，
  // 这段时间界面看着没动，必须告诉用户在干什么
  const compaction = compactions[sessionId]
  // 「压缩中」带兜底过期：进度事件丢失时不让提示一直挂着
  const compactionStale = !!compaction && Date.now() - compaction.receivedAt > COMPACTION_TTL_MS
  let statusText = busy ? '正在思考...' : '在线'
  let statusTitle = ''
  if (compaction && !compactionStale) {
    if (compaction.type === 'compacting') {
      statusText = '正在压缩上下文…'
      statusTitle = '对话记录已超过阈值，正在浓缩成摘要（原文会归档，之后可以回查）'
    } else if (compaction.type === 'compacted' && !busy) {
      statusText = '上下文已压缩'
      statusTitle = compaction.estTokens != null && compaction.estTokensAfter != null
        ? `${fmtTokens(compaction.estTokens)} → ${fmtTokens(compaction.estTokensAfter)} tokens，原文已归档为检查点 #${compaction.checkpointSeq ?? '?'}`
        : '原文已归档，之后可以回查'
    } else if (compaction.type === 'compaction_failed' && !busy) {
      statusText = '上下文压缩失败'
      statusTitle = '摘要生成失败，已保留完整对话，稍后会重试'
    }
  }
  // 终态提示（已压缩/失败）几秒后淡出，别一直盖住「在线」；组件需重渲染才来得及清
  useEffect(() => {
    const current = compactions[sessionId]
    if (!current || current.type === 'compacting') return
    const left = COMPACTION_TTL_MS - (Date.now() - current.receivedAt)
    const timer = setTimeout(() => useChatStore.getState().setCompaction(sessionId, null), Math.max(left, 0))
    return () => clearTimeout(timer)
  }, [compactions, sessionId])

  const sessionTitle = useChatStore((s) => s.sessions.find((x) => x.id === sessionId)?.title) ?? '新会话'

  /** 快捷动作: 填入输入框 (由 InputArea 暴露的方式触发)。 */
  const handleQuick = (prompt: string) => {
    // 通过自定义事件通知 InputArea 填入 prompt
    window.dispatchEvent(new CustomEvent('quick-prompt', { detail: prompt }))
  }

  return (
    <div className="app-layout">
      {isNarrow && !collapsed && (
        <div className="sidebar-backdrop" onClick={() => setCollapsed(true)} />
      )}
      <Sidebar collapsed={collapsed} onToggle={() => setCollapsed((v) => !v)} onQuick={handleQuick} />

      <main className="chat-main">
        {/* 顶栏 */}
        <header className="chat-header">
          <button
            type="button"
            className="chat-header__menu"
            onClick={() => setCollapsed((v) => !v)}
            title="切换侧边栏"
            aria-label="切换侧边栏"
          >
            <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round">
              <line x1="3" y1="6" x2="21" y2="6" /><line x1="3" y1="12" x2="21" y2="12" /><line x1="3" y1="18" x2="21" y2="18" />
            </svg>
          </button>
          <div className="chat-header__title">
            <Icon.Logo />
            <h1>{sessionTitle}</h1>
          </div>
          <span className={`chat-header__status ${busy ? 'busy' : 'idle'}`} title={statusTitle || undefined}>
            <ContextRing />
            {statusText}
          </span>
          <ModelPicker refresh={{ version: initialVersion + pickerVersion }} />
          <button
            type="button"
            className="chat-header__settings"
            onClick={() => setDrawerOpen(true)}
            title="设置"
            aria-label="设置"
          >
            <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
              <circle cx="12" cy="12" r="3" />
              <path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 1 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 1 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 1 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9a1.65 1.65 0 0 0 1.51 1H21a2 2 0 1 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z" />
            </svg>
          </button>
        </header>

        {/* 设置抽屉 */}
        {drawerOpen && <SettingsDrawer onClose={() => setDrawerOpen(false)} />}

        {/* 场景中心抽屉 */}
        {scenesOpen && <SceneCenterDrawer onClose={() => setScenesOpen(false)} />}

        {/* 消息列表 */}
        <div className="chat-body">
          <MessageList />
        </div>

        {/* 输入区(含快捷工具栏) */}
        <InputArea />
      </main>
    </div>
  )
}
