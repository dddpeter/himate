import { useEffect, useState } from 'react'
import { useChatStore } from '../../stores/chatStore'
import './ContextRing.scss';

/** 环形图半径与周长（SVG viewBox 20x20，r=8） */
const R = 8
const CIRC = 2 * Math.PI * R

/** 档案未配 contextWindow 时的极端降级分母（仅老后端不带 contextWindow 时兜底，新后端恒下发真实/兜底窗口）。 */
const LEGACY_FALLBACK_WINDOW = 128_000

/** token 数人性化格式：13447 → 13.4k，1048576 → 1.0M，999 以下原样。 */
export function fmtTokens(n: number): string {
  if (n >= 1_000_000) return `${(n / 1_000_000).toFixed(1)}M`
  if (n >= 1_000) return `${(n / 1000).toFixed(1)}k`
  return String(n)
}

/**
 * 输入框工具栏上下文指示：环形图 + 用量文字（<已使用>/<窗口总量>）显示当前会话上下文占用。
 * 文字与环同色，占用越高越暖（绿 → 黄 → 红）；无 usage 数据时只显示环（窗口量可能为估算，不展示假数字）；
 * 悬停显示明细（向上弹出，工具栏位于屏幕底部）；流式期间跟随最新消息实时更新（usage 在 done 前到达，无需等流结束）。
 */
export default function ContextRing() {
  // 末条带 usage 的消息在 selector 内派生：订阅面从 messages 整数组收窄为 usage 对象
  // 引用——流式期间 messages 每 delta 新引用会让本组件每帧重渲染（输入框工具栏整体
  // reconcile），而 usage 在整个流式回合里引用稳定，仅 usage 事件到达时渲染一次。
  // 遍历取「最近一条带 usage 的消息」（本会话最近一轮的真实用量）：纯派生、不落 ref，
  // 切会话/清空/删除消息后自然回落到「无 usage」空态，不残留上一会话的占用数字
  // （旧 lastUsageRef 跨会话残留事故，2026-12-15）
  const usage = useChatStore((s) => {
    for (let i = s.messages.length - 1; i >= 0; i--) {
      const u = s.messages[i]?.usage
      if (u) return u
    }
    return null
  })
  // 本会话 busy（响应式订阅）：任一层计数 >0 即生成中。不再读全局 busySessions 总表，
  // 也不再 getState() 非响应式读 streamingSessions——旧写法把别的会话的生成当本会话
  // 呼吸动画，且跨标签页流式更新不触发重渲染（2026-12-15 排查实证）
  const busy = useChatStore((s) => (s.busySessions[s.sessionId] ?? 0) > 0
    || (s.streamingSessions[s.sessionId] ?? 0) > 0)
  const [hover, setHover] = useState(false)

  // 服务端恒下发窗口（缺档走压缩兜底 256K，PLAN-CONTEXT-RING-OVER-100）；常量只兜老后端
  const estimated = !usage?.contextWindow
  const windowTokens = usage?.contextWindow && usage.contextWindow > 0 ? usage.contextWindow : LEGACY_FALLBACK_WINDOW
  // 上下文占用按服务端记忆窗口的体量算：inputTokens 是一轮内多次模型调用（工具循环）的累计值，
  // 带 agentic 轮次时能到真实上下文的十几倍，不能当占用率用。contextTokens 缺失（旧后端/记忆
  // 未建/多实例）时显示「--」——绝不拿累计输入冒充占用率（2026-12-08 "1.0M/1.0M 红环" 事故实证）
  const contextKnown = usage?.contextTokens != null && usage.contextTokens > 0
  // 写法注意：`contextKnown && usage ? usage.contextTokens : 0` 里 tsc 的别名条件收窄不传导到
  // 属性访问（仍是 number | undefined），故用 ?? 链表达「contextKnown 时必非空」
  const used = contextKnown ? usage?.contextTokens ?? 0 : 0
  const ratio = contextKnown ? Math.min(used / windowTokens, 1) : 0
  const pct = Math.round(ratio * 100)
  const unknownUsage = usage != null && !contextKnown
  // 占用未知给中性灰；越高颜色越暖：绿 → 黄 → 红
  const color = unknownUsage
    ? 'var(--color-muted)'
    : ratio > 0.85 ? 'var(--color-error)' : ratio > 0.6 ? 'var(--color-warning)' : 'var(--color-success)'
  // 缓存命中率仍按本轮输入算（contextTokens 是窗口体量，与缓存口径无关）
  const cachedPct = usage?.inputTokens && usage.inputTokens > 0 && usage.cachedTokens != null
    ? Math.round((usage.cachedTokens / usage.inputTokens) * 100)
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
      {/* 用量文字与环同色：<已使用>/<窗口总量>；无 usage 或占用未知时窗口可能是估算值，不显示假数字 */}
      {usage && (
        <span className="ctx-ring__label" style={{ color }}>
          {unknownUsage ? '--' : fmtTokens(used)} / {fmtTokens(windowTokens)}
        </span>
      )}
      <svg width="18" height="18" viewBox="0 0 20 20" role="img" aria-label={unknownUsage ? '上下文占用未知' : usage ? `上下文 ${pct}% · ${fmtTokens(used)}/${fmtTokens(windowTokens)} tokens` : '上下文占用'}>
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
          {contextKnown && used > windowTokens && (
            <>
              <br />
              <i>真实水位已超档案窗口，等待服务端压缩</i>
            </>
          )}
          {usage.outputTokens != null && <> · 上轮输出 {fmtTokens(usage.outputTokens)}</>}
          {cachedPct != null && <> · 缓存 {cachedPct}%</>}
          {usage.turnCumulativeTokens != null && usage.turnCumulativeTokens > 0 && (
            <>
              <br />
              <i>本回合累计 {fmtTokens(usage.turnCumulativeTokens)} tokens（各跳 input+output，成本口径，不代表占用）</i>
            </>
          )}
          {unknownUsage && (
            <>
              <br />
              <i>服务端未上报窗口占用，本轮累计输入 {usage.inputTokens != null ? fmtTokens(usage.inputTokens) : '--'}（含工具循环的各次调用，不代表占用）</i>
            </>
          )}
          {usage.contextTokens != null && usage.inputTokens != null && usage.inputTokens !== usage.contextTokens
            && usage.turnCumulativeTokens == null && (
            <>
              <br />
              <i>本轮累计输入 {fmtTokens(usage.inputTokens)}（含工具循环的各次调用）</i>
            </>
          )}
          <br />
          <i>按服务端记忆窗口水位计算，不含系统提示与工具定义的固定开销</i>
          <br />
          <i>{usage.model}</i>
        </span>
      )}
    </span>
  )
}
