/**
 * 全局轻量 tooltip（data-tip 属性驱动）。
 *
 * 背景：原生 title 提示约 1 秒才出现且样式/时机不可控，交互上普遍感觉「太慢」。
 * 这里在 document 级委托 mouseover/focusin，元素带 data-tip 属性即快速浮出
 * （约 120ms，键盘聚焦即时），视口边缘自动收拢，多行内容（含换行）按原样展示。
 *
 * 用法：`<button data-tip="说明文字">`；在应用入口调 initGlobalTooltip() 一次挂载。
 * 定位默认 right-bottom（锚目标右下角，越界收拢/翻转）。
 * 长期可保留 aria-label 兼顾可访问性（data-tip 只负责视觉提示）。
 */

const TIP_ID = 'global-tip'
const SHOW_DELAY_MS = 120

let tipEl: HTMLElement | null = null
let timer: number | undefined
let current: Element | null = null

function ensureEl(): HTMLElement {
  if (!tipEl) {
    tipEl = document.createElement('div')
    tipEl.id = TIP_ID
    tipEl.className = 'global-tip' // 样式挂钩：CSS 是类选择器 .global-tip（此前只设 id 导致样式全落空）
    tipEl.setAttribute('role', 'tooltip')
    document.body.appendChild(tipEl)
  }
  return tipEl
}

function hide(): void {
  window.clearTimeout(timer)
  current = null
  tipEl?.classList.remove('global-tip--visible')
}

function show(target: Element): void {
  const text = target.getAttribute('data-tip')
  if (!text) {
    hide()
    return
  }
  const el = ensureEl()
  el.textContent = text
  el.classList.add('global-tip--visible')
  // 定位（默认 right-bottom）：锚在目标右下角外扩一点；
  // 右侧放不下改挂目标左侧，再放不下按视口右缘收拢；下方放不下翻转到上方
  const r = target.getBoundingClientRect()
  const tw = el.offsetWidth
  const th = el.offsetHeight
  let x = r.right + 8
  let y = r.bottom + 6
  if (x + tw > window.innerWidth - 8) {
    x = Math.max(8, r.left - tw - 8)
  }
  if (x + tw > window.innerWidth - 8) {
    x = Math.max(8, window.innerWidth - tw - 8)
  }
  if (y + th > window.innerHeight - 8) {
    y = Math.max(8, r.top - th - 6)
  }
  el.style.left = `${Math.round(x)}px`
  el.style.top = `${Math.round(y)}px`
}

function onOver(e: Event): void {
  const target = (e.target as Element | null)?.closest?.('[data-tip]') ?? null
  if (!target) return
  // 不做同元素早退：悬停中元素被 React 重渲染替换时 mouseout 不会来，
  // current 会钉死在旧节点上——始终重置计时器，保证同一元素可重复触发
  current = target
  window.clearTimeout(timer)
  timer = window.setTimeout(() => {
    if (current === target) show(target)
  }, SHOW_DELAY_MS)
}

function onOut(e: Event): void {
  const target = (e.target as Element | null)?.closest?.('[data-tip]') ?? null
  if (target && target === current) hide()
}

function onFocusIn(e: Event): void {
  const target = (e.target as Element | null)?.closest?.('[data-tip]') ?? null
  if (!target || target === current) return
  current = target
  window.clearTimeout(timer)
  show(target) // 键盘导航即时显示，无延迟
}

export function initGlobalTooltip(): void {
  if (typeof document === 'undefined' || document.body.dataset.tipInit === '1') return
  document.body.dataset.tipInit = '1'
  document.addEventListener('mouseover', onOver, true)
  document.addEventListener('mouseout', onOut, true)
  document.addEventListener('focusin', onFocusIn, true)
  document.addEventListener('focusout', hide, true)
  // passive（client-passive-event-listeners）：hide 不调 preventDefault，
  // capture 阶段每帧 scroll 事件不该阻塞浏览器滚动合成
  window.addEventListener('scroll', hide, { capture: true, passive: true })
}
