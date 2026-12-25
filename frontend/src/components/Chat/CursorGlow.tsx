import { useEffect, useRef } from 'react'
import './CursorGlow.scss'

/**
 * 跟随光标的环境光斑（2026-12-25）。
 *
 * 视觉：一团柔和径向光斑跟随鼠标（::before），叠加「靠近光标的边框局部提亮」（::after）——
 * 四条 2px 边带各用一层径向渐变、圆心锚在光标坐标上，光标靠近哪条边，那条边就在对应
 * 位置亮一段，其余透明。具体画法见 CursorGlow.scss。
 *
 * 工程约束（与项目既有性能口径一致）：
 * 1) 指针位置**不写 React state**——pointermove 60~120Hz，setState 会让整个 app-layout
 *    重渲染（sidebar 每次重渲染都要 O(n) 分组排序，见 Sidebar 的流式卡顿治理注释）。
 *    这里直接写 CSS 自定义属性到容器元素，合成层内完成绘制。
 * 2) rAF 合并：一帧内的多次 pointermove 只落一次样式写入。
 * 3) 尊重 prefers-reduced-motion：系统要求减弱动效时不挂监听、整块不显示。
 * 4) 纯装饰层：pointer-events: none + aria-hidden，不参与交互、不挡点击。
 * 5) 仅在指针进入 app 内部时显示——移出窗口即淡出（不做「停在最后位置」的残留）。
 */
export default function CursorGlow() {
  const ref = useRef<HTMLDivElement | null>(null)

  useEffect(() => {
    const el = ref.current
    if (!el) return
    // 系统级减弱动效：不挂监听、保持隐藏
    const mq = window.matchMedia('(prefers-reduced-motion: reduce)')
    if (mq.matches) return

    let raf = 0
    let pending: { x: number; y: number } | null = null

    const flush = () => {
      raf = 0
      if (!pending) return
      el.style.setProperty('--glow-x', `${pending.x}px`)
      el.style.setProperty('--glow-y', `${pending.y}px`)
      pending = null
    }

    const onMove = (e: PointerEvent) => {
      pending = { x: e.clientX, y: e.clientY }
      // 首帧进入时立刻可见（不等一帧，避免刚进窗口时看不到光斑）
      if (!el.classList.contains('cursor-glow--on')) el.classList.add('cursor-glow--on')
      if (!raf) raf = requestAnimationFrame(flush)
    }
    // 离开窗口即淡出：监听 documentElement 的 pointerleave（指针移出窗口时必触发，
    // 不像 pointerout 那样被冒泡的子元素干扰，也不依赖 relatedTarget 是否为 null）
    const root = document.documentElement
    const onLeave = () => el.classList.remove('cursor-glow--on')
    const onBlur = () => el.classList.remove('cursor-glow--on')

    window.addEventListener('pointermove', onMove, { passive: true })
    root.addEventListener('pointerleave', onLeave)
    window.addEventListener('blur', onBlur)
    // 系统设置在运行中切换时同样生效（无需刷新）
    const onMq = () => {
      if (mq.matches) el.classList.remove('cursor-glow--on')
    }
    mq.addEventListener('change', onMq)

    return () => {
      if (raf) cancelAnimationFrame(raf)
      window.removeEventListener('pointermove', onMove)
      root.removeEventListener('pointerleave', onLeave)
      window.removeEventListener('blur', onBlur)
      mq.removeEventListener('change', onMq)
    }
  }, [])

  return <div ref={ref} className="cursor-glow" aria-hidden="true" />
}
