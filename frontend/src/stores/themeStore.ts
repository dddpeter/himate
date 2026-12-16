import { create } from 'zustand'
import { getConfig, putConfig } from '../api/client'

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

/** localStorage 安全读写（同 chatStore 模式：隐私模式降级内存态）。
 *  桌面壳端口漂移会换 origin 整库清空 localStorage（18089/18090/33933 三库并存实证），
 *  主题偏好现以 localStorage 为首帧缓存、服务端 app_config 为持久真源（hydrateTheme）。 */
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

/** 用户在水合返回前已手动选过主题 → 服务端旧值不得覆盖（与 Sidebar 折叠态同款守卫） */
let themeDirtyBeforeHydration = false

export const useThemeStore = create<ThemeState>((set, get) => ({
  themePref: lsGet(THEME_KEY, 'system'),
  systemDark: media.matches,

  setThemePref: (pref) => {
    themeDirtyBeforeHydration = true
    lsSet(THEME_KEY, pref)
    set({ themePref: pref })
    applyTheme(resolveTheme(pref, get().systemDark), true)
    // 服务端真源同步写（失败静默）：localStorage 可能随端口漂移整库丢失
    void putConfig(THEME_SERVER_KEY, pref)
  },
}))

/** 服务端 app_config 持久化键（localStorage origin 隔离不可靠，见 lsGet 注释） */
const THEME_SERVER_KEY = 'ui.themePref'

/** 服务端水合：拉回持久真源覆盖内存态。首帧已按 localStorage 渲染，服务端值不同才重应用；
 *  返回前用户已手动选过主题则放弃（服务端快照是旧值，不得覆盖更新选择）。 */
export async function hydrateTheme(): Promise<void> {
  const raw = await getConfig(THEME_SERVER_KEY)
  if (!raw || themeDirtyBeforeHydration) return
  const serverPref = isThemePref(raw) ? raw : null
  if (!serverPref || serverPref === useThemeStore.getState().themePref) return
  lsSet(THEME_KEY, serverPref)
  useThemeStore.setState({ themePref: serverPref })
  applyTheme(resolveTheme(serverPref, useThemeStore.getState().systemDark), true)
}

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
