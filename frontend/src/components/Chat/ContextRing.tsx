import { useEffect, useRef, useState } from 'react'
import { useChatStore } from '../../stores/chatStore'
import type { UsageInfo } from '../../types'
import './ContextRing.css'

/** 环形图半径与周长（SVG viewBox 20x20，r=8） */
const R = 8
const CIRC = 2 * Math.PI * R

/** 档案未配 contextWindow 时的估算窗口（仅用于比例展示，悬停会注明"估算"）。 */
const ESTIMATED_WINDOW = 128_000

/** token 数人性化格式：13447 → 13.4k，1048576 → 1.0M，999 以下原样。 */
function fmtTokens(n: number): string {
  if (n >= 1_000_000) return `${(n / 1_000_000).toFixed(1)}M`
  if (n >= 1_000) return `${(n / 1000).toFixed(1)}k`
  return String(n)
}

/**
 * 顶栏在线状态：环形图显示当前会话上下文占用（最近一轮输入 token / 上下文窗口）。
 * 悬停显示明细；流式期间跟随最新消息实时更新（usage 在 done 前到达，无需等流结束）。
 */
export default function ContextRing() {
  const messages = useChatStore((s) => s.messages)
  const busy = useChatStore((s) => Object.keys(s.busySessions).length > 0)
    || Object.keys(useChatStore.getState().streamingSessions).length > 0
  const [hover, setHover] = useState(false)
  const lastUsageRef = useRef<UsageInfo | null>(null)

  // 取最近一条带 usage 的 assistant 消息（本会话最近一轮的真实用量）
  let latest: UsageInfo | null = null
  for (let i = messages.length - 1; i >= 0; i--) {
    const u = messages[i]?.usage
    if (u) { latest = u; break }
  }
  if (latest) lastUsageRef.current = latest
  const usage = lastUsageRef.current

  const estimated = !usage?.contextWindow
  const windowTokens = usage?.contextWindow && usage.contextWindow > 0 ? usage.contextWindow : ESTIMATED_WINDOW
  const used = usage?.inputTokens ?? 0
  const ratio = Math.min(used / windowTokens, 1)
  const pct = Math.round(ratio * 100)
  // 占用越高颜色越暖：绿 → 黄 → 红
  const color = ratio > 0.85 ? 'var(--color-error, #ef4444)' : ratio > 0.6 ? 'var(--color-warning, #fbbf24)' : 'var(--color-success)'
  const cachedPct = used > 0 && usage?.cachedTokens != null
    ? Math.round((usage.cachedTokens / used) * 100)
    : null

  // streaming 中给进度条加呼吸动画
  useEffect(() => {
    if (!busy) setHover(false)
  }, [busy])

  return (
    <span
      className={`ctx-ring ${busy ? 'ctx-ring--busy' : ''}`}
      onMouseEnter={() => setHover(true)}
      onMouseLeave={() => setHover(false)}
    >
      <svg width="18" height="18" viewBox="0 0 20 20" role="img" aria-label={`上下文占用 ${pct}%`}>
        <circle className="ctx-ring__track" cx="10" cy="10" r={R} />
        <circle
          className="ctx-ring__arc"
          cx="10" cy="10" r={R}
          stroke={color}
          strokeDasharray={`${(CIRC * ratio).toFixed(2)} ${CIRC.toFixed(2)}`}
        />
      </svg>
      {hover && usage && (
        <span className="ctx-ring__tip">
          <b>上下文 {pct}%</b> · {fmtTokens(used)} / {fmtTokens(windowTokens)} tokens{estimated && '（估算）'}
          {usage.outputTokens != null && <> · 上轮输出 {fmtTokens(usage.outputTokens)}</>}
          {cachedPct != null && <> · 缓存 {cachedPct}%</>}
          <br />
          <i>{usage.model}</i>
        </span>
      )}
    </span>
  )
}
