import { useChatStore } from '../../stores/chatStore'
import { deleteSession } from '../../api/client'
import './Sidebar.css'

/** 极简线性图标 (遵循 UI/UX 规范: 不用 emoji 作结构图标)。 */
const Icon = {
  Plus: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <line x1="12" y1="5" x2="12" y2="19" /><line x1="5" y1="12" x2="19" y2="12" />
    </svg>
  ),
  Search: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <circle cx="11" cy="11" r="8" /><line x1="21" y1="21" x2="16.65" y2="16.65" />
    </svg>
  ),
  Image: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <rect x="3" y="3" width="18" height="18" rx="2" /><circle cx="8.5" cy="8.5" r="1.5" /><path d="M21 15l-5-5L5 21" />
    </svg>
  ),
  Slides: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <rect x="3" y="4" width="18" height="12" rx="2" /><line x1="12" y1="16" x2="12" y2="20" /><line x1="8" y1="20" x2="16" y2="20" />
    </svg>
  ),
  Doc: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z" /><polyline points="14 2 14 8 20 8" />
    </svg>
  ),
  Logo: () => (
    <svg width="22" height="22" viewBox="0 0 24 24" fill="none">
      <rect width="24" height="24" rx="6" fill="#002fa7" />
      <path d="M8 14.5c0 1.4 1.3 2.5 3 2.5h2c1.7 0 3-1.1 3-2.5S14.7 12 13 12h-2c-1.7 0-3-1.1-3-2.5S9.3 7 11 7h2c1.7 0 3 1.1 3 2.5" stroke="#fff" strokeWidth="1.8" strokeLinecap="round" />
    </svg>
  ),
}

export interface QuickAction {
  key: string
  label: string
  prompt: string
  icon: React.ReactNode
}

/** 侧边栏快捷动作 (供主区输入栏复用)。 */
export const QUICK_ACTIONS: QuickAction[] = [
  { key: 'doc', label: '文档', prompt: '请分析这份文档', icon: <Icon.Doc /> },
  { key: 'research', label: '调研', prompt: '帮我调研一下 2026 年 AI Agent 的发展趋势', icon: <Icon.Search /> },
  { key: 'image', label: '画图', prompt: '帮我画一只在月球上的猫', icon: <Icon.Image /> },
  { key: 'ppt', label: 'PPT', prompt: '帮我生成一份关于产品发布的 PPT 大纲', icon: <Icon.Slides /> },
]

interface SidebarProps {
  collapsed: boolean
  onToggle: () => void
  onQuick: (prompt: string) => void
}

/** 左侧边栏: 品牌区 + 新会话 + 会话列表 + 快捷入口 + 底部。 */
export default function Sidebar({ collapsed, onQuick }: SidebarProps) {
  const { newSession, switchSession, removeSession, sessionId, sessions, isProcessing } = useChatStore()

  const handleDelete = async (id: string) => {
    removeSession(id)
    await deleteSession(id)
  }

  return (
    <aside className={`sidebar ${collapsed ? 'sidebar--collapsed' : ''}`}>
      {/* 品牌区 */}
      <div className="sidebar__brand">
        <Icon.Logo />
        {!collapsed && <span className="sidebar__brand-name">comate-agent</span>}
      </div>

      {/* 新会话 */}
      <button
        type="button"
        className="sidebar__new"
        onClick={newSession}
        disabled={isProcessing}
        title="新会话"
      >
        <Icon.Plus />
        {!collapsed && <span>新会话</span>}
      </button>

      {/* 会话列表 */}
      {!collapsed && (
        <div className="sidebar__sessions">
          <p className="sidebar__nav-title">历史会话</p>
          {sessions.map((s) => (
            <div
              key={s.id}
              className={`sidebar__session ${s.id === sessionId ? 'sidebar__session--active' : ''}`}
            >
              <button
                type="button"
                className="sidebar__session-btn"
                onClick={() => switchSession(s.id)}
                disabled={isProcessing}
                title={s.title}
              >
                <span className="sidebar__session-title">{s.title}</span>
              </button>
              {sessions.length > 1 && (
                <button
                  type="button"
                  className="sidebar__session-del"
                  onClick={() => handleDelete(s.id)}
                  disabled={isProcessing}
                  title="删除会话"
                >
                  <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round">
                    <path d="M3 6h18M8 6V4a1 1 0 0 1 1-1h6a1 1 0 0 1 1 1v2m3 0v14a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V6" />
                  </svg>
                </button>
              )}
            </div>
          ))}
        </div>
      )}

      {/* 快捷入口 */}
      {!collapsed && (
        <nav className="sidebar__nav">
          <p className="sidebar__nav-title">快捷操作</p>
          {QUICK_ACTIONS.map((a) => (
            <button
              key={a.key}
              type="button"
              className="sidebar__nav-item"
              onClick={() => onQuick(a.prompt)}
              disabled={isProcessing}
            >
              <span className="sidebar__nav-icon">{a.icon}</span>
              <span>{a.label}</span>
            </button>
          ))}
        </nav>
      )}

      {/* 底部 */}
      {!collapsed && (
        <div className="sidebar__footer">
          <div className="sidebar__footer-status">
            <span className="sidebar__dot" />
            <span>服务在线</span>
          </div>
          <p className="sidebar__footer-ver">v0.1 · AI 助手</p>
        </div>
      )}
    </aside>
  )
}

export { Icon }
