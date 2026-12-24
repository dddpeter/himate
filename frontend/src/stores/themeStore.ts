import { create } from 'zustand'
import { getConfig, putConfig } from '../api/client'
import { applyRetint, getTheme, inkOnPrimary, type ThemePalette } from '../theme'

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
export const ACCENT_KEY = 'himate-accent'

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

/** 自定义强调色的 localStorage 读写（与主题偏好同款降级策略） */
function lsGetAccent(): string | null {
  try {
    const raw = localStorage.getItem(ACCENT_KEY)
    const parsed = raw ? (JSON.parse(raw) as unknown) : null
    return typeof parsed === 'string' && /^#[0-9a-f]{6}$/i.test(parsed) ? parsed : null
  } catch {
    return null
  }
}
function lsSetAccent(value: string | null) {
  try {
    if (value) localStorage.setItem(ACCENT_KEY, JSON.stringify(value))
    else localStorage.removeItem(ACCENT_KEY)
  } catch { /* ignore */ }
}

/** 解析偏好为实际主题：system 档按系统深浅色取克莱因蓝系 */
export function resolveTheme(pref: ThemePref, systemDark: boolean): ResolvedTheme {
  if (pref !== 'system') return pref
  return systemDark ? 'dark-klein' : 'light-klein'
}

/** 把主题写到 <html data-theme>（非颜色 token 只在 :root，覆盖块只管颜色）。
 *  明暗互换一律硬切：整页色系翻转时任何局部过渡都会暴露「某些属性没跟上」
 *  （background-image 渐变无法可靠插值、backdrop-filter 合成层缓存失效），
 *  表现为文字与背景不同步。全硬切反而干净，故不做过渡动画。 */
export function applyTheme(theme: ResolvedTheme) {
  document.documentElement.dataset.theme = theme
}

/** palette 槽位 → CSS 变量名（只映射重染会改的 accent 家族，中性色不在此列） */
const ACCENT_VARS: Array<[keyof ThemePalette, string]> = [
  ['primary', '--color-primary'],
  ['primaryHover', '--color-primary-hover'],
  ['primaryDark', '--color-primary-dark'],
  ['primaryLight', '--color-primary-light'],
  ['primaryLighter', '--color-primary-lighter'],
  ['icon', '--color-icon'],
  ['iconHover', '--color-icon-hover'],
  ['roleUser', '--color-user-bubble'],
  ['cyan', '--color-cyan'],
  ['cyanSoft', '--color-cyan-soft'],
  ['triadA', '--color-triad-a'],
  ['triadB', '--color-triad-b'],
  ['complement', '--color-complement'],
]

/**
 * 把自定义强调色写进根节点内联样式，覆盖主题块里的同名变量。
 *
 * 传空串/null 表示清除自定义、回到主题自带 accent——此时逐个 removeProperty，
 * 让 `[data-theme]` 块里的原值重新生效（内联样式优先级高于主题块，不摘掉就盖不回去）。
 *
 * 只写 accent 家族：中性色（bg/surface/text/border）是应用表面而非品牌，
 * 跟着种子旋转会让每套主题变成单色水洗。
 *
 * `--color-on-primary`（主色实底上的字/图标色）也在这里定：主题块里的静态值是
 * 「该主题自带 accent」的答案，一旦用户换了强调色就不再成立，必须跟着实际 primary
 * 重算——否则浅强调色配白字直接看不清。
 */
export function applyAccent(theme: ResolvedTheme, accent: string | null) {
  const root = document.documentElement
  for (const [, cssVar] of ACCENT_VARS) root.style.removeProperty(cssVar)
  root.style.removeProperty('--color-on-primary')

  const base = getTheme(theme)
  if (!base) return

  if (!accent) {
    root.style.setProperty('--color-on-primary', inkOnPrimary(base.colors.primary, base.surface))
    return
  }

  const patched = applyRetint(base, accent)
  for (const [key, cssVar] of ACCENT_VARS) {
    const value = patched[key]
    if (value) root.style.setProperty(cssVar, value)
  }
  root.style.setProperty('--color-on-primary', inkOnPrimary(patched.primary, base.surface))
}

const media = window.matchMedia('(prefers-color-scheme: dark)')

interface ThemeState {
  themePref: ThemePref
  /** 系统当前是否深色（'system' 档的解析依据，切换 OS 深浅色时更新） */
  systemDark: boolean
  /** 自定义强调色（#rrggbb）；null = 用主题自带 accent */
  accent: string | null
  setThemePref: (pref: ThemePref) => void
  /** 设置自定义强调色；传 null 恢复主题默认 */
  setAccent: (accent: string | null) => void
}

/** 用户在水合返回前已手动选过主题/强调色 → 服务端旧值不得覆盖（与 Sidebar 折叠态同款守卫） */
let themeDirtyBeforeHydration = false
let accentDirtyBeforeHydration = false

export const useThemeStore = create<ThemeState>((set, get) => ({
  themePref: lsGet(THEME_KEY, 'system'),
  systemDark: media.matches,
  accent: lsGetAccent(),

  setThemePref: (pref) => {
    themeDirtyBeforeHydration = true
    lsSet(THEME_KEY, pref)
    set({ themePref: pref })
    const resolved = resolveTheme(pref, get().systemDark)
    applyTheme(resolved)
    // 换主题后自定义强调色要按新主题的表面重新做对比度校正
    applyAccent(resolved, get().accent)

    // 服务端真源同步写（失败静默）：localStorage 可能随端口漂移整库丢失
    void putConfig(THEME_SERVER_KEY, pref)
  },

  setAccent: (accent) => {
    accentDirtyBeforeHydration = true
    lsSetAccent(accent)
    set({ accent })
    applyAccent(resolveTheme(get().themePref, get().systemDark), accent)

    // 服务端真源同步写（失败静默）：localStorage 会随桌面壳端口漂移整库丢失
    void putConfig(ACCENT_SERVER_KEY, accent ?? ACCENT_NONE)
  },
}))

/** 服务端 app_config 持久化键（localStorage origin 隔离不可靠，见 lsGet 注释） */
const THEME_SERVER_KEY = 'ui.themePref'
const ACCENT_SERVER_KEY = 'ui.accent'
/** 「用户显式恢复主题默认」的落盘标记：与「服务端从未存过」（getConfig 返回 null）区分开，
 *  后者不得覆盖本地已有的强调色——老版本只写 localStorage，升级后首次水合不能清掉它。 */
const ACCENT_NONE = 'none'

/** 服务端水合：拉回持久真源覆盖内存态。首帧已按 localStorage 渲染，服务端值不同才重应用；
 *  返回前用户已手动选过主题则放弃（服务端快照是旧值，不得覆盖更新选择）。 */
export async function hydrateTheme(): Promise<void> {
  const raw = await getConfig(THEME_SERVER_KEY)
  if (!raw || themeDirtyBeforeHydration) return
  const serverPref = isThemePref(raw) ? raw : null
  if (!serverPref || serverPref === useThemeStore.getState().themePref) return
  lsSet(THEME_KEY, serverPref)
  useThemeStore.setState({ themePref: serverPref })
  const resolved = resolveTheme(serverPref, useThemeStore.getState().systemDark)
  applyTheme(resolved)
  applyAccent(resolved, useThemeStore.getState().accent)
}

/** 强调色的服务端水合：与 hydrateTheme 同款通道与脏值守卫。
 *  getConfig 返回 null（服务端没有记录）时保持本地值不动，只有读到显式标记才恢复默认。 */
export async function hydrateAccent(): Promise<void> {
  const raw = await getConfig(ACCENT_SERVER_KEY)
  if (raw === null || accentDirtyBeforeHydration) return
  const serverAccent = /^#[0-9a-f]{6}$/i.test(raw) ? raw : null
  if (serverAccent === useThemeStore.getState().accent) return
  lsSetAccent(serverAccent)
  useThemeStore.setState({ accent: serverAccent })
  const state = useThemeStore.getState()
  applyAccent(resolveTheme(state.themePref, state.systemDark), serverAccent)
}

/** 应用初始主题（main.tsx render 前调用，防闪烁）；并挂系统深浅色监听实现实时跟随 */
export function initTheme() {
  const { themePref, systemDark, accent } = useThemeStore.getState()
  const resolved = resolveTheme(themePref, systemDark)
  applyTheme(resolved)
  applyAccent(resolved, accent)
  // OS 深浅色切换：仅影响 'system' 档（显式主题不受系统变化影响）
  media.addEventListener('change', (e) => {
    useThemeStore.setState({ systemDark: e.matches })
    const pref = useThemeStore.getState().themePref
    if (pref === 'system') {
      const next = e.matches ? 'dark-klein' : 'light-klein'
      applyTheme(next)
      applyAccent(next, useThemeStore.getState().accent)
    }
  })
}

