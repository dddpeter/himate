import { useEffect, useId, useLayoutEffect, useRef, useState } from 'react'
import { useChatStore } from '../../stores/chatStore'
import { deleteSession, health } from '../../api/client'
import './Sidebar.css'

/** 相对时间：刚刚 / n 分钟前 / n 小时前 / 昨天 / n 天前 / M/D */
function relTime(ts: number): string {
  const mins = Math.floor((Date.now() - ts) / 60_000)
  if (mins < 1) return '刚刚'
  if (mins < 60) return `${mins} 分钟前`
  const hours = Math.floor(mins / 60)
  if (hours < 24) return `${hours} 小时前`
  const days = Math.floor(hours / 24)
  if (days === 1) return '昨天'
  if (days < 7) return `${days} 天前`
  return new Date(ts).toLocaleDateString('zh-CN', { month: 'numeric', day: 'numeric' })
}

/** 会话"正在聊天"动效：渐变弧线轨道旋转 + 中心呼吸核（agent loading 风格）。
 *  常驻占位，靠 opacity 显隐——条件渲染会让标题在聊天开始/结束时左右跳动。 */
function LiveIndicator({ on }: { on: boolean }) {
  const gradId = useId()
  return (
    <svg
      className={`sidebar__session-live ${on ? 'sidebar__session-live--on' : ''}`}
      width="14"
      height="14"
      viewBox="0 0 24 24"
      fill="none"
      aria-hidden="true"
    >
      <defs>
        <linearGradient id={gradId} x1="2" y1="2" x2="22" y2="22" gradientUnits="userSpaceOnUse">
          <stop offset="0%" stopColor="var(--color-cyan)" />
          <stop offset="100%" stopColor="var(--color-cyan)" stopOpacity="0.15" />
        </linearGradient>
      </defs>
      {/* 底环：淡色轨道 */}
      <circle cx="12" cy="12" r="9" stroke="currentColor" strokeOpacity="0.18" strokeWidth="2.4" />
      {/* 旋转弧：渐变缺口光弧 */}
      <circle
        className="sidebar__session-live-arc"
        cx="12"
        cy="12"
        r="9"
        stroke={`url(#${gradId})`}
        strokeWidth="2.4"
        strokeLinecap="round"
        strokeDasharray="40 17"
      />
      {/* 中心呼吸核 */}
      <circle className="sidebar__session-live-core" cx="12" cy="12" r="2.6" fill="var(--color-cyan)" />
    </svg>
  )
}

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
      <rect width="24" height="24" rx="6" fill="#FA6125" />
      <path d="M7.4 5 H16.6 Q19.8 5 19.8 8.2 V12.4 Q19.8 15.6 16.6 15.6 H16.3 L16.3 17.9 L13.6 15.6 H7.4 Q4.2 15.6 4.2 12.4 V8.2 Q4.2 5 7.4 5 Z" fill="#fff" />
      <rect x="6.9" y="7.6" width="2.1" height="6" rx="0.6" fill="#F43F2E" />
      <rect x="11.1" y="7.6" width="2.1" height="6" rx="0.6" fill="#F43F2E" />
      <rect x="6.9" y="9.55" width="6.3" height="2.1" rx="0.6" fill="#F43F2E" />
      <rect x="15" y="9.9" width="2.1" height="3.7" rx="0.6" fill="#F43F2E" />
      <circle cx="16.05" cy="8.3" r="1.15" fill="#FFA51E" />
    </svg>
  ),
  Scenes: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <polygon points="13 2 3 14 12 14 11 22 21 10 12 10 13 2" />
    </svg>
  ),
  Ticket: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <path d="M2 9a3 3 0 0 1 0 6v2a2 2 0 0 0 2 2h16a2 2 0 0 0 2-2v-2a3 3 0 0 1 0-6V7a2 2 0 0 0-2-2H4a2 2 0 0 0-2 2Z" />
      <path d="M13 5v2" /><path d="M13 11v2" /><path d="M13 17v2" />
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
  { key: 'coupon', label: '领美团券', prompt: '帮我领美团券', icon: <Icon.Ticket /> },
]

interface SidebarProps {
  collapsed: boolean
  onToggle: () => void
  onQuick: (prompt: string) => void
}

/**
 * 滑动式选中指示器：一块绝对定位的浮层，用 transform 在选中项之间平滑移动。
 * 位置由 JS 量取（useLayoutEffect，绘制前同步，避免闪烁）；过渡只动 transform，
 * 走合成层不触发布局。列表滚动 / 窗口缩放 / 会话增删时重新定位。
 */
function SessionIndicator({ listRef, activeId }: { listRef: React.RefObject<HTMLDivElement>; activeId: string }) {
  const [rect, setRect] = useState<{ top: number; height: number } | null>(null)
  // 是否已落位：首次定位（页面打开 / 侧栏展开）直接出现，之后的位移才启用滑动过渡。
  // 用 state 而非 ref——置位后要触发重渲染把过渡类挂上去
  const [placed, setPlaced] = useState(false)

  useLayoutEffect(() => {
    const list = listRef.current
    if (!list) return
    const item = list.querySelector<HTMLElement>(`[data-session-id="${CSS.escape(activeId)}"]`)
    if (item) {
      setRect({ top: item.offsetTop, height: item.offsetHeight })
    } else if (placed) {
      // 选中项已不在列表里（被删/列表尚未同步）：先隐藏，等下一次内容变化再找
      setRect(null)
    }
  }, [listRef, activeId, placed])

  // 列表内容变化（会话增删、标题换行、删除确认条出现）后重量一次；
  // 观察的是会话项而非整表，滚动容器自身高度变化不触发
  useLayoutEffect(() => {
    const list = listRef.current
    if (!list) return
    const measure = () => {
      const item = list.querySelector<HTMLElement>('[data-session-id].sidebar__session--active')
      if (item) setRect({ top: item.offsetTop, height: item.offsetHeight })
    }
    const observer = new ResizeObserver(measure)
    Array.from(list.querySelectorAll('[data-session-id]')).forEach((el) => observer.observe(el))
    return () => observer.disconnect()
  }, [listRef, activeId])

  // 开启过渡的时机：挂载后连等两个动画帧。
  // 首屏会话列表是异步合并进来的（服务端历史 + 排序），选中项的位置在挂载后头几帧里还会变；
  // 若量到位置就立刻开启过渡，这些首屏重排会变成"选中块从上方滑下来"的动画。
  // 两帧足以覆盖"提交 → 浏览器已绘制首屏"的间隔，此后的位移才是用户操作触发的。
  useEffect(() => {
    let second = 0
    const first = requestAnimationFrame(() => {
      second = requestAnimationFrame(() => setPlaced(true))
    })
    return () => {
      cancelAnimationFrame(first)
      cancelAnimationFrame(second)
    }
  }, [])

  return (
    <span
      className={`sidebar__session-indicator ${placed ? 'sidebar__session-indicator--placed' : ''}`}
      aria-hidden="true"
      style={rect ? { transform: `translateY(${rect.top}px)`, height: rect.height, opacity: 1 } : { opacity: 0 }}
    />
  )
}

/** 左侧边栏: 品牌区 + 新会话 + 会话列表 + 快捷入口 + 底部。 */
export default function Sidebar({ collapsed, onQuick }: SidebarProps) {
  const { newSession, switchSession, removeSession, sessionId, sessions, busySessions, streamingSessions, activeStreams } = useChatStore()
  const [online, setOnline] = useState<boolean | null>(null)
  const [confirmDelete, setConfirmDelete] = useState<string | null>(null)
  const sessionListRef = useRef<HTMLDivElement>(null)

  // 正在聊天的会话 = 本浏览器标记 ∪ 服务端活跃流（跨浏览器可见）
  const liveSessionIds = new Set<string>([
    ...Object.keys(streamingSessions),
    ...activeStreams.map((s) => s.sessionId),
  ])

  // 服务健康轮询（30s；失败也反映真实状态而非硬编码"在线"）
  useEffect(() => {
    let alive = true
    const check = async () => {
      const ok = await health()
      if (alive) setOnline(ok)
    }
    check()
    const timer = setInterval(check, 30_000)
    return () => {
      alive = false
      clearInterval(timer)
    }
  }, [])

  const handleDelete = (id: string) => {
    // 二次确认防误触；正在生成的会话不允许删除（后台流还挂着）
    if (busySessions[id]) return
    // 确认后前端移除 + 通知后端清理记忆
    if (confirmDelete !== id) {
      setConfirmDelete(id)
      return
    }
    setConfirmDelete(null)
    removeSession(id)
    void deleteSession(id)
  }

  return (
    <aside className={`sidebar ${collapsed ? 'sidebar--collapsed' : ''}`}>
      {/* 品牌区 */}
      <div className="sidebar__brand">
        <Icon.Logo />
        {!collapsed && <span className="sidebar__brand-name">HiMate</span>}
      </div>

      {/* 新会话 */}
      <button
        type="button"
        className="sidebar__new"
        onClick={newSession}
        title="新会话"
      >
        <Icon.Plus />
        {!collapsed && <span>新会话</span>}
      </button>

      {/* 会话列表 */}
      {!collapsed && (
        <div className="sidebar__sessions" ref={sessionListRef}>
          <p className="sidebar__nav-title">历史会话</p>
          <SessionIndicator listRef={sessionListRef} activeId={sessionId} />
          {sessions.map((s) => (
            <div
              key={s.id}
              data-session-id={s.id}
              className={`sidebar__session ${s.id === sessionId ? 'sidebar__session--active' : ''}`}
            >
              <button
                type="button"
                className="sidebar__session-btn"
                onClick={() => switchSession(s.id)}
                title={s.title}
              >
                <span className="sidebar__session-title-wrap">
                  <LiveIndicator on={liveSessionIds.has(s.id)} />
                  <span className="sidebar__session-title">{s.title}</span>
                </span>
                {confirmDelete !== s.id && (
                  <span className="sidebar__session-time">{relTime(s.updatedAt)}</span>
                )}
              </button>
              {sessions.length > 1 && (
                confirmDelete === s.id ? (
                  <span className="sidebar__session-confirm">
                    <button type="button" className="sidebar__session-del sidebar__session-del--confirm"
                      onClick={() => handleDelete(s.id)} title="确认删除">删</button>
                    <button type="button" className="sidebar__session-del"
                      onClick={() => setConfirmDelete(null)} title="取消">✕</button>
                  </span>
                ) : (
                  <button
                    type="button"
                    className="sidebar__session-del"
                    onClick={() => handleDelete(s.id)}
                    disabled={!!busySessions[s.id]}
                    title={busySessions[s.id] ? '会话正在生成中，无法删除' : '删除会话'}
                  >
                    <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round">
                      <path d="M3 6h18M8 6V4a1 1 0 0 1 1-1h6a1 1 0 0 1 1 1v2m3 0v14a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V6" />
                    </svg>
                  </button>
                )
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
            >
              <span className="sidebar__nav-icon">{a.icon}</span>
              <span>{a.label}</span>
            </button>
          ))}
          {/* 场景中心：personal agent 场景化功能的聚合入口（open-scenes 事件 → ChatWindow 开抽屉） */}
          <button
            type="button"
            className="sidebar__nav-item"
            onClick={() => window.dispatchEvent(new CustomEvent('open-scenes'))}
          >
            <span className="sidebar__nav-icon"><Icon.Scenes /></span>
            <span>场景中心</span>
          </button>
        </nav>
      )}

      {/* 底部 */}
      {!collapsed && (
        <div className="sidebar__footer">
          <div className={`sidebar__footer-status ${online === false ? 'sidebar__footer-status--down' : ''}`}>
            <span className={`sidebar__dot ${online === false ? 'sidebar__dot--down' : ''}`} />
            <span>{online === null ? '检测中…' : online ? '服务在线' : '服务离线'}</span>
          </div>
          <p className="sidebar__footer-ver">v0.1 · AI 助手</p>
        </div>
      )}
    </aside>
  )
}

export { Icon }
