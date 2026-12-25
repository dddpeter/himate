/**
 * 全局快捷键（2026-12-25）。
 *
 * 为什么要有这个模块：此前快捷键散落在各处各自 addEventListener——ChatWindow 里
 * Ctrl+`、XlsxView 里 Ctrl+C、各对话框自己的 Esc。新增一个快捷键要翻全仓找有没有
 * 冲突，还容易出现「两个 handler 都响应同一个键」。
 *
 * 设计取舍：
 * 1) **单一监听器**：整个 app 只挂一个 keydown（capture 阶段，先于输入框拿到事件），
 *    按 id 注册按 id 注销。
 * 2) **文本输入框内默认不抢键**：在 input/textarea/contenteditable 里，只响应
 *    显式标了 `allowInInput: true` 的快捷键——否则 Ctrl+Z / Ctrl+A / Ctrl+K 这些
 *    浏览器与输入法的原生行为会被打断（用户来找的正是「输入框里 Ctrl+Z 不灵」）。
 * 3) **不让组合键穿透到原生行为**：命中即 preventDefault，未命中一律放行。
 * 4) 支持 `when` 谓词做上下文守卫（如「只在聊天视图」「只在不忙时」）。
 * 5) 支持 `event: 'keydown'` 的捕获阶段单一入口，避免与 React 的 onKeyDown 打架。
 */

export type ShortcutHandler = () => void

export interface ShortcutDef {
  /** 唯一 id，重复注册后者覆盖前者（便于局部场景临时改写行为） */
  id: string
  /**
   * 组合键描述，支持：
   *   ctrl / cmd / meta / alt / shift 修饰词
   *   单字符（a、/、?、`）或命名键（Enter、Escape、ArrowUp、F1、Space）
   * 例：'ctrl+z'、'ctrl+shift+k'、'mod+/'（mod = macOS 的 ⌘ / 其他平台的 Ctrl）
   */
  combo: string
  run: ShortcutHandler
  /** 在文本输入控件内也生效（默认 false：不打断输入法与浏览器原生编辑行为） */
  allowInInput?: boolean
  /** 上下文守卫：返回 false 时该快捷键不触发 */
  when?: () => boolean
  /** 展示用说明（快捷键面板读取；无则不出现在面板里） */
  label?: string
  /** 面板里的分组名 */
  group?: string
}

/** macOS 判定：mod 展开成 meta，其余平台展开成 ctrl */
export const isMac = typeof navigator !== 'undefined' && /Mac|iPhone|iPad/.test(navigator.platform || navigator.userAgent)

interface ParsedCombo {
  ctrl: boolean
  meta: boolean
  alt: boolean
  shift: boolean
  key: string
}

const cache = new Map<string, ParsedCombo>()

/** 'ctrl+shift+k' → { ctrl:true, shift:true, key:'k' }；解析结果缓存（热路径每键都算） */
export function parseCombo(combo: string): ParsedCombo {
  const hit = cache.get(combo)
  if (hit) return hit
  const parts = combo.toLowerCase().split('+').map((p) => p.trim())
  const out: ParsedCombo = { ctrl: false, meta: false, alt: false, shift: false, key: '' }
  for (const p of parts) {
    if (!p) continue
    if (p === 'ctrl' || p === 'control') out.ctrl = true
    else if (p === 'meta' || p === 'cmd' || p === 'command') out.meta = true
    else if (p === 'mod') {
      if (isMac) out.meta = true
      else out.ctrl = true
    } else if (p === 'alt' || p === 'option') out.alt = true
    else if (p === 'shift') out.shift = true
    else out.key = p
  }
  cache.set(combo, out)
  return out
}

/** 事件是否命中组合键。字母键用 e.key 小写比对，兼容大小写与 Shift 组合 */
function matches(e: KeyboardEvent, p: ParsedCombo): boolean {
  if (e.ctrlKey !== p.ctrl) return false
  if (e.metaKey !== p.meta) return false
  if (e.altKey !== p.alt) return false
  if (e.shiftKey !== p.shift) return false
  const key = (e.key || '').toLowerCase()
  if (p.key === 'space') return key === ' ' || e.code === 'Space'
  // 反引号在不同布局下 e.key 可能是 '`' 或 '~'（Shift 状态），统一按 code 兜底
  if (p.key === '`' || p.key === 'backquote') return e.code === 'Backquote'
  return key === p.key
}

/** 是否在文本输入控件内（含 contenteditable） */
export function isInTextInput(target: EventTarget | null): boolean {
  const el = target as HTMLElement | null
  if (!el || el.nodeType !== 1) return false
  const tag = el.tagName
  if (tag === 'INPUT' || tag === 'TEXTAREA') return true
  if (el.isContentEditable) return true
  return false
}

const registry = new Map<string, ShortcutDef>()
let bound = false

function onKeyDown(e: KeyboardEvent): void {
  if (e.isComposing || e.defaultPrevented) return
  const inInput = isInTextInput(e.target)
  for (const def of registry.values()) {
    if (inInput && !def.allowInInput) continue
    if (!matches(e, parseCombo(def.combo))) continue
    if (def.when && !def.when()) continue
    e.preventDefault()
    def.run()
    return
  }
}

function bind(): void {
  if (bound || typeof window === 'undefined') return
  bound = true
  // capture：先于输入框的 React onKeyDown 拿到事件，命中就 preventDefault 断掉原生行为
  window.addEventListener('keydown', onKeyDown, true)
}

/**
 * 注册一组快捷键，返回注销函数（组件/effect 卸载时调用）。
 * 同一个 id 重复注册会覆盖——调用方需保证卸载时各自注销，避免互相顶掉后残留。
 */
export function registerShortcuts(defs: ShortcutDef[]): () => void {
  bind()
  for (const d of defs) registry.set(d.id, d)
  return () => {
    for (const d of defs) {
      // 只在当前登记的确实是自己时才删（防止 A 注销把 B 后注册的同 id 删掉）
      if (registry.get(d.id) === d) registry.delete(d.id)
    }
  }
}

/** 面板用：拿到当前全部带 label 的快捷键（只读快照，供设置页/帮助面板展示） */
export function listShortcuts(): ShortcutDef[] {
  return [...registry.values()].filter((d) => !!d.label)
}

/** 组合键转展示文案：ctrl+shift+k → Ctrl+Shift+K；mod 在 macOS 显示 ⌘ */
export function comboLabel(combo: string): string {
  return combo
    .split('+')
    .map((raw) => {
      const p = raw.trim().toLowerCase()
      if (p === 'mod') return isMac ? '⌘' : 'Ctrl'
      if (p === 'ctrl' || p === 'control') return 'Ctrl'
      if (p === 'meta' || p === 'cmd' || p === 'command') return isMac ? '⌘' : 'Win'
      if (p === 'alt' || p === 'option') return isMac ? '⌥' : 'Alt'
      if (p === 'shift') return isMac ? '⇧' : 'Shift'
      if (p === 'escape') return 'Esc'
      if (p === 'space') return 'Space'
      if (p === 'arrowup') return '↑'
      if (p === 'arrowdown') return '↓'
      return raw.trim().length === 1 ? raw.trim().toUpperCase() : raw.trim()
    })
    .join(isMac ? '' : '+')
}
