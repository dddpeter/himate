import { create } from 'zustand'

/**
 * 文件预览全局态（侧边 dock 面板，复刻 Octop 的 chat dock）：
 * 任何事件处理器都能 `openFilePreview(path, filename)` 直开一个文件 tab。
 * 多 tab、按路径去重（同文件只开一个 tab）、keep-alive 由挂载层负责；
 * 关闭面板只收起不丢 tab，切会话才清空。无全量 persist——
 * 仅 dockMode / dockWidth / 视图快照（刷新后按会话还原 tab，FileDock 负责落盘与触发还原）。
 */

export type DockMode = 'right' | 'bottom'

/** dock 视图：文件预览 / Git 面板 / 话题轨迹。三者共用同一块右栏，一次只显示一个。
 *  刻意不做成 tab 的一种：tab 条语义是「同一事物的多个实例」，文件是内容、另两个是工具视图。 */
export type DockView = 'files' | 'git' | 'topic'

export interface DockTab {
  /** tab 唯一标识：直接用路径（同文件只开一个 tab 的去重键） */
  id: string
  /** 文件绝对路径（后端预览端点按它解析 + 白名单校验） */
  path: string
  /** 展示用文件名（缺省取 path 尾段） */
  filename: string
}

const DOCK_MODE_KEY = 'himate:dock-mode'
const DOCK_WIDTH_KEY = 'himate:dock-width'
/** 源码视图自动换行偏好：跨 tab/会话共享（默认开，对齐历史行为） */
const SOURCE_WRAP_KEY = 'himate:source-wrap'
/** 面板视图快照：刷新后按会话匹配还原（hash 路由保证刷新回到同一会话） */
const DOCK_VIEW_KEY = 'himate:dock-view'

interface DockViewSnapshot {
  session: string
  open: boolean
  activeTabId: string | null
  tabs: DockTab[]
}

function readViewSnapshot(): DockViewSnapshot | null {
  try {
    const raw = localStorage.getItem(DOCK_VIEW_KEY)
    if (!raw) return null
    const j = JSON.parse(raw) as DockViewSnapshot
    if (!Array.isArray(j.tabs)) return null
    return j
  } catch {
    return null
  }
}

function writeViewSnapshot(session: string, s: { open: boolean; activeTabId: string | null; tabs: DockTab[] }): void {
  try {
    localStorage.setItem(DOCK_VIEW_KEY, JSON.stringify({ session, open: s.open, activeTabId: s.activeTabId, tabs: s.tabs }))
  } catch { /* 隐私模式写不进就算了 */ }
}

function readDockMode(): DockMode {
  try {
    return localStorage.getItem(DOCK_MODE_KEY) === 'bottom' ? 'bottom' : 'right'
  } catch {
    return 'right'
  }
}

function readDockWidth(): number {
  try {
    const n = Number(localStorage.getItem(DOCK_WIDTH_KEY))
    return Number.isFinite(n) && n >= 280 && n <= 1200 ? n : 460
  } catch {
    return 460
  }
}

function readSourceWrap(): boolean {
  try {
    return localStorage.getItem(SOURCE_WRAP_KEY) !== '0'
  } catch {
    return true
  }
}

interface PreviewState {
  /** dock 面板是否展开（收起不清 tab） */
  open: boolean
  /** 当前视图（不持久化：刷新回 files，与终端面板同一取向） */
  dockView: DockView
  tabs: DockTab[]
  activeTabId: string | null
  dockMode: DockMode
  /** 右侧模式的面板宽度（bottom 模式不用，高度走 CSS） */
  dockWidth: number
  /** 源码视图自动换行（渲染/源码切换与 text 类共用，localStorage 持久化） */
  sourceWrap: boolean
  openFilePreview: (path: string, filename?: string) => void
  /** 切视图（文件 / Git / 话题）；不改变 open，由调用方决定要不要开面板 */
  setDockView: (v: DockView) => void
  /** 顶栏入口：展开面板并切到指定工具视图（git / topic），不碰文件 tab */
  openDockView: (v: Exclude<DockView, 'files'>) => void
  closeTab: (id: string) => void
  setActiveTab: (id: string) => void
  /** 收起面板（tab 保留，keep-alive 不卸载） */
  closeDock: () => void
  setDockMode: (m: DockMode) => void
  setDockWidth: (w: number) => void
  setSourceWrap: (v: boolean) => void
  /** 刷新恢复：快照会话 === 当前会话才还原 tab/激活项/开合（切会话语义不变，照旧清空） */
  restoreView: (sessionId: string) => void
  /** 快照落盘（FileDock 订阅变更后调用，带会话标签；sessionId 未就绪时跳过防脏写） */
  saveViewSnapshot: (sessionId: string) => void
  /** 切会话清空（Octop 同款语义：换上下文不留旧文件的 tab） */
  clearTabs: () => void
}

export const usePreviewStore = create<PreviewState>((set, get) => ({
  open: false,
  dockView: 'files',
  tabs: [],
  activeTabId: null,
  dockMode: readDockMode(),
  dockWidth: readDockWidth(),
  sourceWrap: readSourceWrap(),
  openFilePreview: (path, filename) => {
    const name = filename || path.split(/[\\/]/).pop() || path
    const existing = get().tabs.find((t) => t.id === path)
    if (existing) {
      // 开文件即回到文件视图：从 Git/话题里点开文件卡，不该出现「点了没反应」
      set({ open: true, dockView: 'files', activeTabId: existing.id })
      return
    }
    set((s) => ({
      open: true,
      dockView: 'files',
      tabs: [...s.tabs, { id: path, path, filename: name }],
      activeTabId: path,
    }))
  },
  setDockView: (v) => set({ dockView: v }),
  openDockView: (v) => set({ open: true, dockView: v }),
  closeTab: (id) =>
    set((s) => {
      const tabs = s.tabs.filter((t) => t.id !== id)
      // tab 清空自动收起；关的是激活 tab 就落回最后一个
      const stillActive = tabs.some((t) => t.id === s.activeTabId)
      return {
        tabs,
        open: tabs.length > 0 && s.open,
        activeTabId: stillActive ? s.activeTabId : (tabs[tabs.length - 1]?.id ?? null),
      }
    }),
  setActiveTab: (id) => set({ activeTabId: id }),
  closeDock: () => set({ open: false }),
  setDockMode: (m) => {
    try {
      localStorage.setItem(DOCK_MODE_KEY, m)
    } catch { /* 隐私模式写不进就算了 */ }
    set({ dockMode: m })
  },
  setDockWidth: (w) => {
    const clamped = Math.min(Math.max(Math.round(w), 280), 1200)
    try {
      localStorage.setItem(DOCK_WIDTH_KEY, String(clamped))
    } catch { /* 同上 */ }
    set({ dockWidth: clamped })
  },
  setSourceWrap: (v) => {
    try {
      localStorage.setItem(SOURCE_WRAP_KEY, v ? '1' : '0')
    } catch { /* 隐私模式写不进就算了 */ }
    set({ sourceWrap: v })
  },
  restoreView: (sessionId) => {
    if (!sessionId) return
    const snap = readViewSnapshot()
    if (!snap || snap.session !== sessionId || !snap.tabs.length) return
    // 只收合法条目（手改 localStorage 不至于把面板弄崩）
    const valid = snap.tabs.filter((t) => t && typeof t.id === 'string' && typeof t.path === 'string')
    if (!valid.length) return
    const active = valid.some((t) => t.id === snap.activeTabId) ? snap.activeTabId : valid[valid.length - 1].id
    set({ open: snap.open, tabs: valid, activeTabId: active })
  },
  saveViewSnapshot: (sessionId) => {
    if (!sessionId) return
    const s = get()
    writeViewSnapshot(sessionId, s)
  },
  clearTabs: () => set({ open: false, dockView: 'files', tabs: [], activeTabId: null }),
}))

/** 全局入口：事件处理器/工具卡直接调用，不经过 hook。 */
export function openFilePreview(path: string, filename?: string): void {
  usePreviewStore.getState().openFilePreview(path, filename)
}

/** 全局入口：顶栏图标直接调用，展开右栏并切到工具视图。 */
export function openDockView(v: Exclude<DockView, 'files'>): void {
  usePreviewStore.getState().openDockView(v)
}
