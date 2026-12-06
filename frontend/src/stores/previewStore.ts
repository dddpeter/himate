import { create } from 'zustand'

/**
 * 文件预览全局态（侧边 dock 面板，复刻 Octop 的 chat dock）：
 * 任何事件处理器都能 `openFilePreview(path, filename)` 直开一个文件 tab。
 * 多 tab、按路径去重（同文件只开一个 tab）、keep-alive 由挂载层负责；
 * 关闭面板只收起不丢 tab，切会话才清空。无 persist——tab 是瞬时视图，
 * 仅 dockMode / dockWidth 持久化（localStorage 直读写）。
 */

export type DockMode = 'right' | 'bottom'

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

interface PreviewState {
  /** dock 面板是否展开（收起不清 tab） */
  open: boolean
  tabs: DockTab[]
  activeTabId: string | null
  dockMode: DockMode
  /** 右侧模式的面板宽度（bottom 模式不用，高度走 CSS） */
  dockWidth: number
  openFilePreview: (path: string, filename?: string) => void
  closeTab: (id: string) => void
  setActiveTab: (id: string) => void
  /** 收起面板（tab 保留，keep-alive 不卸载） */
  closeDock: () => void
  setDockMode: (m: DockMode) => void
  setDockWidth: (w: number) => void
  /** 切会话清空（Octop 同款语义：换上下文不留旧文件的 tab） */
  clearTabs: () => void
}

export const usePreviewStore = create<PreviewState>((set, get) => ({
  open: false,
  tabs: [],
  activeTabId: null,
  dockMode: readDockMode(),
  dockWidth: readDockWidth(),
  openFilePreview: (path, filename) => {
    const name = filename || path.split(/[\\/]/).pop() || path
    const existing = get().tabs.find((t) => t.id === path)
    if (existing) {
      set({ open: true, activeTabId: existing.id })
      return
    }
    set((s) => ({
      open: true,
      tabs: [...s.tabs, { id: path, path, filename: name }],
      activeTabId: path,
    }))
  },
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
  clearTabs: () => set({ open: false, tabs: [], activeTabId: null }),
}))

/** 全局入口：事件处理器/工具卡直接调用，不经过 hook。 */
export function openFilePreview(path: string, filename?: string): void {
  usePreviewStore.getState().openFilePreview(path, filename)
}
