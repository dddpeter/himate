import { useEffect, useState } from 'react'
import { useChatStore } from '../../stores/chatStore'
import Sidebar, { Icon } from './Sidebar'
import MessageList from './MessageList'
import InputArea from './InputArea'
import './ChatWindow.css'

/** 聊天主窗口: 侧边栏 + 主区(Header + 消息列表 + 输入区)。
 *
 * <p>布局参考 ChatGPT/Claude: 左侧固定侧边栏 + 右侧主聊天区铺满剩余宽度。
 * 窄屏时侧边栏可收起(汉堡按钮切换)。
 */
export default function ChatWindow() {
  const { isProcessing, busySessions, streamingSessions, activeStreams, sessionId, refreshActiveStreams } = useChatStore()
  // 窄屏（≤768px）时侧边栏为覆盖层，初始即收起，避免遮住聊天区
  const [isNarrow, setIsNarrow] = useState(() => window.matchMedia('(max-width: 768px)').matches)
  const [collapsed, setCollapsed] = useState(isNarrow)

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
          <span className={`chat-header__status ${busy ? 'busy' : 'idle'}`}>
            <span className="chat-header__status-dot" />
            {busy ? '正在思考...' : '在线'}
          </span>
        </header>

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
