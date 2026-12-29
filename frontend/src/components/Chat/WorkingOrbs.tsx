import { useEffect, useRef } from 'react'
import './WorkingOrbs.scss'

/**
 * 工作中指示 icon（移植自 ZCode ChatLoadingOrbs，字形改为 H）：
 * 105 个点组成的 3D 旋转球体（每 3 点中亮 1 点，近实远淡），每 8.24s 周期中
 * 停留球体 5s → 弧线变形成加粗「H」（HiMate）停留 → 变形回球体。
 * Canvas 2D 绘制 + 30fps 节流。此前用 SVG 逐帧 setAttribute（每秒约 2.5 万次属性变更）
 * 会触发主线程 SVG 布局重绘，流式期间独占约 16% 主线程；Canvas 版实测 <5%（30fps 再减半）。
 * 颜色读 canvas 的 computed color（跟随容器 --color-primary），prefers-reduced-motion 下静止显示 H 点阵。
 */
/* 加粗 H 笔画点阵（viewBox 20×20）：左竖 x=4.2/5.2、右竖 x=14.8/15.8 双列加粗，横杠 y=9.2/10.8 双行加粗 */
const H_POINTS: ReadonlyArray<readonly [number, number]> = [
  [4.2, 4], [5.2, 4], [4.2, 5.6], [5.2, 5.6], [4.2, 7.2], [5.2, 7.2], [4.2, 8.8], [5.2, 8.8],
  [4.2, 10.4], [5.2, 10.4], [4.2, 12], [5.2, 12], [4.2, 13.6], [5.2, 13.6], [4.2, 15.2], [5.2, 15.2],
  [14.8, 4], [15.8, 4], [14.8, 5.6], [15.8, 5.6], [14.8, 7.2], [15.8, 7.2], [14.8, 8.8], [15.8, 8.8],
  [14.8, 10.4], [15.8, 10.4], [14.8, 12], [15.8, 12], [14.8, 13.6], [15.8, 13.6], [14.8, 15.2], [15.8, 15.2],
  [6.8, 9.2], [8.4, 9.2], [10, 9.2], [11.6, 9.2], [13.2, 9.2],
  [6.8, 10.8], [8.4, 10.8], [10, 10.8], [11.6, 10.8], [13.2, 10.8],
]
const POINT_COUNT = 105
const VIEW = 20
const FRAME_MS = 1000 / 30
const H_TARGETS = new Map(
  H_POINTS.map((point, index) => [Math.floor((index * POINT_COUNT) / H_POINTS.length), point] as const),
)
const SPHERE = Array.from({ length: POINT_COUNT }, (_, index) => {
  const y = 1 - (index / (POINT_COUNT - 1)) * 2
  const radius = Math.sqrt(Math.max(0, 1 - y * y))
  const theta = Math.PI * (3 - Math.sqrt(5)) * index
  return [Math.cos(theta) * radius, y, Math.sin(theta) * radius] as const
})
const easeMorph = (t: number) => (t < 0.5 ? 4 * t * t * t : 1 - Math.pow(-2 * t + 2, 3) / 2)
const morphAt = (elapsed: number) =>
  elapsed < 5000 ? 0
    : elapsed < 6296 ? easeMorph((elapsed - 5000) / 1296)
      : elapsed < 7160 ? 1
        : elapsed < 7952 ? 1 - easeMorph((elapsed - 7160) / 792)
          : 0

/** 第 index 个点在给定 morph / 旋转角下的 [x, y, r, opacity]（viewBox 坐标） */
function dotGeometry(index: number, morph: number, cos: number, sin: number): [number, number, number, number] {
  const [sx, sy, sz] = SPHERE[index]
  const orbX = VIEW / 2 + 8.5 * (sx * cos + sz * sin)
  const orbY = VIEW / 2 - 8.5 * sy
  const depth = (-sx * sin + sz * cos + 1) / 2
  const orbOpacity = index % 3 === 0 ? 0.35 + 0.6 * depth : 0
  const stagger =
    morph === 0 || morph === 1
      ? morph
      : Math.max(0, Math.min(1, morph + (index / POINT_COUNT - 0.5) * 0.06))
  const target = H_TARGETS.get(index)
  const [zx, zy] = target ?? [orbX, orbY]
  const dx = zx - orbX
  const dy = zy - orbY
  const length = Math.hypot(dx, dy) || 1
  const arc = Math.sin(Math.PI * stagger) * 0.45 * (index % 2 ? 1 : -1)
  return [
    orbX + dx * stagger - (dy / length) * arc,
    orbY + dy * stagger + (dx / length) * arc,
    0.528 + 0.11 * stagger,
    orbOpacity + ((target ? 1 : 0) - orbOpacity) * stagger,
  ]
}

function drawOrbs(ctx: CanvasRenderingContext2D, color: string, morph: number, angle: number) {
  ctx.clearRect(0, 0, VIEW, VIEW)
  ctx.fillStyle = color
  const cos = Math.cos(angle)
  const sin = Math.sin(angle)
  for (let index = 0; index < POINT_COUNT; index++) {
    const [x, y, r, opacity] = dotGeometry(index, morph, cos, sin)
    if (opacity <= 0.01) continue
    ctx.globalAlpha = opacity
    ctx.beginPath()
    ctx.arc(x, y, r, 0, Math.PI * 2)
    ctx.fill()
  }
  ctx.globalAlpha = 1
}

export default function WorkingOrbs({ className }: { className?: string }) {
  const canvasRef = useRef<HTMLCanvasElement>(null)

  useEffect(() => {
    const canvas = canvasRef.current
    const ctx = canvas?.getContext('2d')
    if (!canvas || !ctx) return
    const dpr = Math.min(window.devicePixelRatio || 1, 2)
    canvas.width = VIEW * dpr
    canvas.height = VIEW * dpr
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0)
    const reducedMotion = window.matchMedia('(prefers-reduced-motion: reduce)')
    let frameId = 0
    let lastDraw = 0
    let color = ''
    let colorRefreshIn = 0
    let startedAt: number | null = null

    const render = (now: number, startedAt: number | null) => {
      // 颜色每秒重读一次，主题切换后下一秒生效；静止态（startedAt 为 null）即 morph=1 的 H 点阵
      if (colorRefreshIn <= 0) {
        color = getComputedStyle(canvas).color
        colorRefreshIn = 30
      }
      colorRefreshIn--
      const morph = startedAt === null ? 1 : morphAt((now - startedAt) % 8240)
      drawOrbs(ctx, color, morph, (now / 2500) * Math.PI * 2)
    }
    const frame = (now: number) => {
      if (now - lastDraw >= FRAME_MS) {
        lastDraw = now
        render(now, startedAt)
      }
      frameId = window.requestAnimationFrame(frame)
    }
    const updateMotion = () => {
      window.cancelAnimationFrame(frameId)
      colorRefreshIn = 0
      if (reducedMotion.matches) {
        render(performance.now(), null)
        return
      }
      startedAt = performance.now()
      frameId = window.requestAnimationFrame(frame)
    }
    updateMotion()
    reducedMotion.addEventListener('change', updateMotion)
    return () => {
      window.cancelAnimationFrame(frameId)
      reducedMotion.removeEventListener('change', updateMotion)
    }
  }, [])

  return <canvas ref={canvasRef} aria-hidden="true" className={`working-orbs${className ? ` ${className}` : ''}`} />
}
