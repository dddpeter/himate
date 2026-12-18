import { create } from 'zustand'

/** 主区视图：chat=聊天 / scenes=场景中心页面 / stats=用量统计页面 / settings=设置页面。
 *  放 store 而非 ChatWindow 本地 state：Sidebar 要据它点亮导航项 active 态
 *  （原先靠单向 window 事件中转，Sidebar 永远不知道当前视图，rail 态没 active 效果）。 */
export type MainView = 'chat' | 'scenes' | 'stats' | 'settings'

/** 桌面侧栏宽度偏好：'wide'（宽栏，出厂默认）| 'rail'（窄 icon 栏）；窄屏覆盖层不受其影响 */
export type SidebarMode = 'rail' | 'wide'

/** 沿用旧版 ChatWindow 的存储键与裸字符串写入格式（非 JSON）：显式切换过的用户选择必须保留 */
const SIDEBAR_MODE_KEY = 'himate-sidebar-mode'

const isSidebarMode = (v: string | null): v is SidebarMode => v === 'rail' || v === 'wide'

/** 读持久化偏好：显式存值优先；从未选择（无存值）回退出厂默认宽侧边 */
function readSidebarMode(): SidebarMode {
  try {
    const raw = localStorage.getItem(SIDEBAR_MODE_KEY)
    return isSidebarMode(raw) ? raw : 'wide'
  } catch {
    return 'wide'
  }
}

/** 内嵌终端面板开关持久化键：'1' 开 / 缺失或其它关（拍板 Q2=默认关） */
const TERMINAL_OPEN_KEY = 'himate.terminal.open'

function readTerminalOpen(): boolean {
  try {
    return localStorage.getItem(TERMINAL_OPEN_KEY) === '1'
  } catch {
    return false
  }
}

/** 聊天字号持久化键；合法档位 12–20px，越界/缺失回退 13.5（历史默认值） */
const CHAT_FONT_SIZE_KEY = 'himate.chat.font-size'

export const CHAT_FONT_SIZE_MIN = 12
export const CHAT_FONT_SIZE_MAX = 20
export const CHAT_FONT_SIZE_DEFAULT = 13.5

function readChatFontSize(): number {
  try {
    const raw = Number(localStorage.getItem(CHAT_FONT_SIZE_KEY))
    return Number.isFinite(raw) && raw >= CHAT_FONT_SIZE_MIN && raw <= CHAT_FONT_SIZE_MAX
      ? raw
      : CHAT_FONT_SIZE_DEFAULT
  } catch {
    return CHAT_FONT_SIZE_DEFAULT
  }
}

/** 界面字号持久化键；合法档位 12–18px，越界/缺失回退 12（index.css body 基准） */
const UI_FONT_SIZE_KEY = 'himate.ui.font-size'

export const UI_FONT_SIZE_MIN = 12
export const UI_FONT_SIZE_MAX = 18
export const UI_FONT_SIZE_DEFAULT = 12

function readUiFontSize(): number {
  try {
    const raw = Number(localStorage.getItem(UI_FONT_SIZE_KEY))
    return Number.isFinite(raw) && raw >= UI_FONT_SIZE_MIN && raw <= UI_FONT_SIZE_MAX
      ? raw
      : UI_FONT_SIZE_DEFAULT
  } catch {
    return UI_FONT_SIZE_DEFAULT
  }
}

/**
 * 字体族档位（设置 → 界面）：'' = 跟随主题默认（--font）；其余为通配族名，
 * 由 index.css 注入 body（--ui-font-family）与 .chat-body（--chat-font-family）。
 */
export type FontFamilyChoice = '' | 'sans' | 'serif' | 'mono'

export const FONT_FAMILY_OPTIONS: Array<{ value: FontFamilyChoice; label: string; stack: string }> = [
  { value: '', label: '默认', stack: '' },
  // 无衬线档：内嵌 IBM Plex Sans 优先（拉丁/数字/标点），CJK 落系统中文字体栈
  { value: 'sans', label: '无衬线', stack: "'IBM Plex Sans', 'PingFang SC', 'Microsoft YaHei', 'Noto Sans CJK SC', sans-serif" },
  { value: 'serif', label: '衬线', stack: "Georgia, 'Times New Roman', 'Noto Serif CJK SC', serif" },
  { value: 'mono', label: '等宽', stack: "'JetBrains Mono', ui-monospace, Consolas, monospace" },
]

const UI_FONT_FAMILY_KEY = 'himate.ui.font-family'
const CHAT_FONT_FAMILY_KEY = 'himate.chat.font-family'

function readFontFamily(key: string): FontFamilyChoice {
  try {
    const raw = localStorage.getItem(key)
    return FONT_FAMILY_OPTIONS.some((o) => o.value === raw) ? (raw as FontFamilyChoice) : ''
  } catch {
    return ''
  }
}

/** 选中档位 → CSS font-family 值（'' = 交回主题默认）。 */
export function fontFamilyStack(choice: FontFamilyChoice): string {
  return FONT_FAMILY_OPTIONS.find((o) => o.value === choice)?.stack ?? ''
}

interface UiState {
  view: MainView
  setView: (view: MainView) => void
  /** 桌面侧栏宽度偏好：启动默认与当前态合一（窄屏覆盖层模式不受影响） */
  sidebarMode: SidebarMode
  /** 切换即持久化（下次启动恢复），设置页与顶栏切换键共用 */
  setSidebarMode: (mode: SidebarMode) => void
  /** 「从此处编辑」：待回填输入框的消息文本（nonce 保证重复点击同一文本也能再次触发）。
   *  replace=true 时替换输入框现有内容（快捷提示词推荐用），否则追加（「从此处编辑」沿用旧行为） */
  composerEdit: { text: string; nonce: number; replace?: boolean } | null
  requestComposerEdit: (text: string, replace?: boolean) => void
  clearComposerEdit: () => void
  /** 内嵌终端面板开关（持久化；后端总闸默认关，见 TerminalSettings） */
  terminalOpen: boolean
  setTerminalOpen: (open: boolean) => void
  /** 内嵌终端标签 id 列表（内存态不持久化——PTY 不能跨刷新存活）；上限 8 对齐后端 MAX_SESSIONS */
  terminalTabs: number[]
  /** 当前激活的终端标签 id */
  terminalActiveId: number | null
  /** 新建终端标签并激活（顶栏图标重复点击即此入口） */
  openTerminalTab: () => void
  /** 关闭单个标签（杀其 PTY）；清空时连带收起面板 */
  closeTerminalTab: (id: number) => void
  /** 面板开但无标签时补一个（重启恢复场景，PTY 已死需新开） */
  ensureTerminalTab: () => void
  /** 聊天窗口正文字号（px，持久化；经 --chat-font-size 变量注入消息区） */
  chatFontSize: number
  setChatFontSize: (px: number) => void
  /** 界面基准字号（px，持久化；经 --ui-font-size 注入 body，全局缩放） */
  uiFontSize: number
  setUiFontSize: (px: number) => void
  /** 界面字体族档位（持久化；'' = 主题默认） */
  uiFontFamily: FontFamilyChoice
  setUiFontFamily: (v: FontFamilyChoice) => void
  /** 聊天窗口字体族档位（持久化；'' = 主题默认） */
  chatFontFamily: FontFamilyChoice
  setChatFontFamily: (v: FontFamilyChoice) => void
}

export const useUiStore = create<UiState>((set) => ({
  view: 'chat',
  setView: (view) => set({ view }),
  sidebarMode: readSidebarMode(),
  setSidebarMode: (mode) => {
    try { localStorage.setItem(SIDEBAR_MODE_KEY, mode) } catch { /* ignore */ }
    set({ sidebarMode: mode })
  },
  composerEdit: null,
  requestComposerEdit: (text, replace) => set({ composerEdit: { text, nonce: Date.now(), replace: !!replace } }),
  clearComposerEdit: () => set({ composerEdit: null }),
  terminalOpen: readTerminalOpen(),
  setTerminalOpen: (open) => {
    try { localStorage.setItem(TERMINAL_OPEN_KEY, open ? '1' : '0') } catch { /* ignore */ }
    if (!open) {
      // 关面板即结束全部会话（PTY 随卸载死亡）——标签同步清零，
      // 否则重开面板时旧标签 id 会逐个重连出僵尸 shell（评审自审）
      set({ terminalOpen: false, terminalTabs: [], terminalActiveId: null })
    } else {
      set({ terminalOpen: true })
    }
  },
  // 标签内存态：PTY 不能跨刷新存活，持久化无意义；id 自增不复用，避免 React key 撞车
  terminalTabs: [],
  terminalActiveId: null,
  openTerminalTab: () => {
    const { terminalTabs, terminalActiveId } = useUiStore.getState()
    // 上限 8：对齐后端 TerminalWebSocketHandler.MAX_SESSIONS，超限不再新建
    if (terminalTabs.length >= 8) {
      set({ terminalActiveId: terminalActiveId ?? terminalTabs[terminalTabs.length - 1] })
      return
    }
    const seq = (terminalTabs.length > 0 ? Math.max(...terminalTabs) : 0) + 1
    set({ terminalTabs: [...terminalTabs, seq], terminalActiveId: seq })
  },
  closeTerminalTab: (id) => {
    const { terminalTabs, terminalActiveId } = useUiStore.getState()
    const idx = terminalTabs.indexOf(id)
    const rest = terminalTabs.filter((t) => t !== id)
    if (rest.length === 0) {
      // 最后一个标签被关：连带收起面板（与旧单终端「关闭即结束」语义一致）
      try { localStorage.setItem(TERMINAL_OPEN_KEY, '0') } catch { /* ignore */ }
      set({ terminalTabs: [], terminalActiveId: null, terminalOpen: false })
      return
    }
    // 关闭的是激活标签则激活相邻（右邻优先，否则左邻）
    const next = terminalActiveId === id ? (rest[Math.min(idx, rest.length - 1)] ?? rest[0]) : terminalActiveId
    set({ terminalTabs: rest, terminalActiveId: next })
  },
  ensureTerminalTab: () => {
    const { terminalTabs } = useUiStore.getState()
    if (terminalTabs.length === 0) {
      useUiStore.getState().openTerminalTab()
    } else {
      set({ terminalActiveId: terminalTabs[terminalTabs.length - 1] })
    }
  },
  chatFontSize: readChatFontSize(),
  setChatFontSize: (px) => {
    const v = Math.min(CHAT_FONT_SIZE_MAX, Math.max(CHAT_FONT_SIZE_MIN, px))
    try { localStorage.setItem(CHAT_FONT_SIZE_KEY, String(v)) } catch { /* ignore */ }
    set({ chatFontSize: v })
  },
  uiFontSize: readUiFontSize(),
  setUiFontSize: (px) => {
    const v = Math.min(UI_FONT_SIZE_MAX, Math.max(UI_FONT_SIZE_MIN, px))
    try { localStorage.setItem(UI_FONT_SIZE_KEY, String(v)) } catch { /* ignore */ }
    set({ uiFontSize: v })
  },
  uiFontFamily: readFontFamily(UI_FONT_FAMILY_KEY),
  setUiFontFamily: (v) => {
    try { localStorage.setItem(UI_FONT_FAMILY_KEY, v) } catch { /* ignore */ }
    set({ uiFontFamily: v })
  },
  chatFontFamily: readFontFamily(CHAT_FONT_FAMILY_KEY),
  setChatFontFamily: (v) => {
    try { localStorage.setItem(CHAT_FONT_FAMILY_KEY, v) } catch { /* ignore */ }
    set({ chatFontFamily: v })
  },
}))
