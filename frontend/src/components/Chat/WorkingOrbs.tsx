import { useEffect, useRef } from 'react'
import './WorkingOrbs.scss'

/**
 * 工作中指示 icon（移植自 ZCode ChatLoadingOrbs，字形改为 H）：
 * 105 个点组成的 3D 旋转球体（原版疏密：每 3 点中亮 1 点，近实远淡），每 8.24s 周期中
 * 停留球体 5s → 弧线变形成加粗「H」（HiMate）停留 → 变形回球体。
 * 颜色走 currentColor（跟随容器 --color-primary 或主题色）。
 * 动画由 requestAnimationFrame 直接写 SVG 属性（不触发 React 重渲染），
 * prefers-reduced-motion 下静止显示 H 点阵。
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

export default function WorkingOrbs({ className }: { className?: string }) {
  const groupRef = useRef<SVGGElement>(null)

  useEffect(() => {
    const dots = Array.from(groupRef.current?.querySelectorAll('circle') ?? [])
    if (!dots.length) return
    const reducedMotion = window.matchMedia('(prefers-reduced-motion: reduce)')
    let frameId = 0
    let startedAt = performance.now()

    const setDot = (dot: SVGCircleElement, x: number, y: number, r: number, opacity: number) => {
      dot.setAttribute('cx', x.toFixed(2))
      dot.setAttribute('cy', y.toFixed(2))
      dot.setAttribute('r', r.toFixed(2))
      dot.setAttribute('opacity', opacity.toFixed(2))
    }

    const frame = (now: number) => {
      const elapsed = (now - startedAt) % 8240
      const morph =
        elapsed < 5000 ? 0
          : elapsed < 6296 ? easeMorph((elapsed - 5000) / 1296)
            : elapsed < 7160 ? 1
              : elapsed < 7952 ? 1 - easeMorph((elapsed - 7160) / 792)
                : 0
      const angle = (now / 2500) * Math.PI * 2
      const cos = Math.cos(angle)
      const sin = Math.sin(angle)
      dots.forEach((dot, index) => {
        const sphere = SPHERE[index]
        const target = H_TARGETS.get(index)
        if (!sphere) return
        const [sx, sy, sz] = sphere
        const orbX = 10 + 8.5 * (sx * cos + sz * sin)
        const orbY = 10 - 8.5 * sy
        const depth = (-sx * sin + sz * cos + 1) / 2
        const orbOpacity = index % 3 === 0 ? 0.35 + 0.6 * depth : 0
        const stagger =
          morph === 0 || morph === 1
            ? morph
            : Math.max(0, Math.min(1, morph + (index / dots.length - 0.5) * 0.06))
        const [zx, zy] = target ?? [orbX, orbY]
        const dx = zx - orbX
        const dy = zy - orbY
        const length = Math.hypot(dx, dy) || 1
        const arc = Math.sin(Math.PI * stagger) * 0.45 * (index % 2 ? 1 : -1)
        setDot(
          dot,
          orbX + dx * stagger - (dy / length) * arc,
          orbY + dy * stagger + (dx / length) * arc,
          0.528 + 0.11 * stagger,
          orbOpacity + ((target ? 1 : 0) - orbOpacity) * stagger,
        )
      })
      frameId = window.requestAnimationFrame(frame)
    }

    const updateMotion = () => {
      window.cancelAnimationFrame(frameId)
      if (reducedMotion.matches) {
        dots.forEach((dot, index) => {
          const target = H_TARGETS.get(index)
          const [x, y] = target ?? [10, 10]
          setDot(dot, x, y, 0.638, target ? 1 : 0)
        })
      } else {
        startedAt = performance.now()
        frameId = window.requestAnimationFrame(frame)
      }
    }
    updateMotion()
    reducedMotion.addEventListener('change', updateMotion)
    return () => {
      window.cancelAnimationFrame(frameId)
      reducedMotion.removeEventListener('change', updateMotion)
    }
  }, [])

  return (
    <svg aria-hidden="true" viewBox="0 0 20 20" className={`working-orbs${className ? ` ${className}` : ''}`}>
      <g ref={groupRef} fill="currentColor">
        {SPHERE.map((_, index) => {
          const target = H_TARGETS.get(index)
          return (
            <circle
              key={index}
              cx={target?.[0] ?? 10}
              cy={target?.[1] ?? 10}
              r={0.55}
              opacity={target ? 1 : 0}
            />
          )
        })}
      </g>
    </svg>
  )
}
