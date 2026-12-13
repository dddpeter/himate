import { create } from 'zustand'

/** 主题偏好：system=跟随系统深浅色（色系取默认克莱因蓝），其余为显式主题 */
export type ThemePref =
  | 'system'
  | 'dark-klein' | 'dark-warm' | 'dark-green' | 'dark-pink' | 'dark-purple'
  | 'light-klein' | 'light-warm' | 'light-green' | 'light-pink' | 'light-purple'

/** 显式主题（data-theme 属性值）；system 不直接对应属性，解析后落其中之一 */
export type ResolvedTheme =
  | 'dark-klein' | 'dark-warm' | 'dark-green' | 'dark-pink' | 'dark-purple'
  | 'light-klein' | 'light-warm' | 'light-green' | 'light-pink' | 'light-purple'

export const THEME_KEY = 'himate-theme'

const isThemePref = (v: unknown): v is ThemePref =>
  v === 'system' || v === 'dark-klein' || v === 'dark-warm' || v === 'dark-green' ||
  v === 'dark-pink' || v === 'dark-purple' ||
  v === 'light-klein' || v === 'light-warm' || v === 'light-green' ||
  v === 'light-pink' || v === 'light-purple'

/** localStorage 安全读写（同 chatStore 模式：隐私模式降级内存态） */
function lsGet(key: string, fallback: ThemePref): ThemePref {
  try {
    const raw = localStorage.getItem(key)
    const parsed = raw ? (JSON.parse(raw) as unknown) : fallback
    return isThemePref(parsed) ? parsed : fallback
  } catch {
    return fallback
  }
}
function lsSet(key: string, value: ThemePref) {
  try { localStorage.setItem(key, JSON.stringify(value)) } catch { /* ignore */ }
}

/** 解析偏好为实际主题：system 档按系统深浅色取克莱因蓝系 */
export function resolveTheme(pref: ThemePref, systemDark: boolean): ResolvedTheme {
  if (pref !== 'system') return pref
  return systemDark ? 'dark-klein' : 'light-klein'
}

/** 把主题写到 <html data-theme>（非颜色 token 只在 :root，覆盖块只管颜色） */
let switchTimer: number | undefined
export function applyTheme(theme: ResolvedTheme, animate = false) {
  const root = document.documentElement
  if (animate) {
    // 切换瞬间挂过渡类：颜色在 300ms 内平滑渐变，避免明暗剧变闪屏；320ms 后摘除
    root.classList.add('theme-switching')
    if (switchTimer !== undefined) window.clearTimeout(switchTimer)
    switchTimer = window.setTimeout(() => root.classList.remove('theme-switching'), 320)
  }
  root.dataset.theme = theme
}

const media = window.matchMedia('(prefers-color-scheme: dark)')

interface ThemeState {
  themePref: ThemePref
  /** 系统当前是否深色（'system' 档的解析依据，切换 OS 深浅色时更新） */
  systemDark: boolean
  setThemePref: (pref: ThemePref) => void
}

export const useThemeStore = create<ThemeState>((set, get) => ({
  themePref: lsGet(THEME_KEY, 'system'),
  systemDark: media.matches,

  setThemePref: (pref) => {
    lsSet(THEME_KEY, pref)
    set({ themePref: pref })
    applyTheme(resolveTheme(pref, get().systemDark), true)
  },
}))

/** 应用初始主题（main.tsx render 前调用，防闪烁）；并挂系统深浅色监听实现实时跟随 */
export function initTheme() {
  const { themePref, systemDark } = useThemeStore.getState()
  applyTheme(resolveTheme(themePref, systemDark))
  // OS 深浅色切换：仅影响 'system' 档（显式主题不受系统变化影响）
  media.addEventListener('change', (e) => {
    useThemeStore.setState({ systemDark: e.matches })
    const pref = useThemeStore.getState().themePref
    if (pref === 'system') applyTheme(e.matches ? 'dark-klein' : 'light-klein', true)
  })
}

/** 当前生效主题（ThemePicker 图标态/代码高亮切换用） */
export function currentResolvedTheme(): ResolvedTheme {
  const { themePref, systemDark } = useThemeStore.getState()
  return resolveTheme(themePref, systemDark)
}
