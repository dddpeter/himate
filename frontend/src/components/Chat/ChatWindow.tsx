import { useState } from 'react'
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
  const { isProcessing, sessions, sessionId } = useChatStore()
  const [collapsed, setCollapsed] = useState(false)
  const sessionTitle = sessions.find((s) => s.id === sessionId)?.title ?? '新会话'

  /** 快捷动作: 填入输入框 (由 InputArea 暴露的方式触发)。 */
  const handleQuick = (prompt: string) => {
    // 通过自定义事件通知 InputArea 填入 prompt
    window.dispatchEvent(new CustomEvent('quick-prompt', { detail: prompt }))
  }

  return (
    <div className="app-layout">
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
          <span className={`chat-header__status ${isProcessing ? 'busy' : 'idle'}`}>
            <span className="chat-header__status-dot" />
            {isProcessing ? '正在思考...' : '在线'}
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
