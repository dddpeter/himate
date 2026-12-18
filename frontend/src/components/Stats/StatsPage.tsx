import {
  useCallback,
  useEffect,
  useRef,
  useState,
  type CSSProperties,
  type MouseEvent,
  type ReactNode,
} from 'react'
import dayjs from 'dayjs'
import {
  fetchStatsDashboard,
  fetchStatsLlmCalls,
  fetchStatsToolCalls,
  type StatsDashboard,
  type StatsDayRow,
  type StatsEffortRow,
  type StatsLlmCallRow,
  type StatsModelRow,
  type StatsProviderRow,
  type StatsServerRow,
  type StatsToolCallRow,
  type StatsToolDayRow,
  type StatsToolRankRow,
} from '../../api/client'
import './StatsPage.scss';

/**
 * 用量统计页面（PLAN-USAGE-STATS）：LLM token 与工具调用两维度的账本视图。
 *
 * <p>数据源：{@code /api/v1/himate/stats/dashboard}（一次拉齐指标/趋势/排行/最近明细），
 * 明细表走分页端点。设计口径——指标为独立背景色卡片阵，各分区统一卡片容器
 * （2026-12-11 反馈），数字 tabular-nums、色彩全部来自全站主题变量（十套主题自适应），
 * 图表为手写 SVG/DOM（项目零图表依赖）。
 *
 * <p>由 ChatWindow 按 uiStore.view === 'stats' 渲染（hash #/stats）。
 */

const RANGES: { key: string; label: string }[] = [
  { key: '1', label: '今天' },
  { key: '7', label: '近 7 天' },
  { key: '30', label: '近 30 天' },
  { key: 'all', label: '全部' },
]

/** 色彩角色（十套主题都存在的三个语义色）：缓存=绿、输入=琥珀、输出=主题蓝。 */
const C_IN = 'var(--color-role-tool, oklch(0.78 0.14 75))'
const C_OUT = 'var(--color-primary)'
const C_CACHED = 'var(--color-role-ai, oklch(0.76 0.165 155))'

/** token 计数：<10000 原样 / ≥1G / ≥1M / else K，整值去 .0（对齐卡片 footer formatCount 口径）。 */
function fmtInt(v: number | null | undefined): string {
  const n = Number(v ?? 0)
  const one = (x: number): string => {
    const s = x.toFixed(1)
    return s.endsWith('.0') ? s.slice(0, -2) : s
  }
  if (n < 10_000) return String(Math.round(n))
  if (n >= 1_000_000_000) return `${one(n / 1_000_000_000)}G`
  if (n >= 1_000_000) return `${one(n / 1_000_000)}M`
  return `${one(n / 1_000)}K`
}

/** 耗时：<100ms 用 ms，其余统一 s（1 位小数），分钟以上 min——全页单一口径。 */
function fmtMs(v: number | null | undefined): string {
  const n = Number(v ?? 0)
  if (n <= 0) return '—'
  if (n < 100) return `${Math.round(n)}ms`
  if (n < 60_000) return `${(n / 1000).toFixed(1)}s`
  return `${Math.round(n / 60_000)}min`
}

function fmtPct(part: number, whole: number): string {
  if (whole <= 0) return '—'
  return `${Math.round((part / whole) * 100)}%`
}

/**
 * 按所选范围补齐日期槽位（评估 §4）：近 7/30 天 X 轴固定渲染完整日期序列，
 * 无数据的天补零行画 0 高度空柱——不再「范围 7 天只有 1 根孤零零的柱」。
 * 「全部」跨度不足 15 天时同样补足到最近 15 天（终点=今天，缺的天补 0；
 * 跨度够 15 天则按真实跨度原样渲染）。
 * 「今天」单槽无意义（趋势图走小时粒度，由 fillHourSlots 补），原样返回。
 */
function fillDaySlots<T extends { day: string }>(days: T[], range: string, zero: () => Omit<T, 'day'>): T[] {
  if (range === '1') return days
  const byDay = new Map(days.map((d) => [d.day, d]))
  const out: T[] = []
  if (range === '7' || range === '30') {
    const n = Number(range)
    if (days.length >= n) return days
    for (let i = n - 1; i >= 0; i--) {
      const day = dayjs().subtract(i, 'day').format('YYYY-MM-DD')
      out.push(byDay.get(day) ?? ({ ...(zero() as T), day }))
    }
    return out
  }
  // 「全部」：起点 = min(最早数据日, 今天-14 天)，终点 = 今天，不足 15 天也补满 15 天
  if (days.length >= 15) return days
  const today = dayjs()
  const floor = today.subtract(14, 'day')
  const first = days.length ? dayjs(days[0].day) : null
  const start = first && first.isValid() && first.isBefore(floor) ? first : floor
  for (let d = start; !d.isAfter(today, 'day'); d = d.add(1, 'day')) {
    const day = d.format('YYYY-MM-DD')
    out.push(byDay.get(day) ?? ({ ...(zero() as T), day }))
  }
  return out
}

/** 最近 24 小时的 24 个小时槽（'00'-'23'）：「今天」范围趋势图按小时渲染，空槽补零行。 */
function fillHourSlots<T extends { day: string }>(days: T[], zero: () => Omit<T, 'day'>): T[] {
  const byHour = new Map(days.map((d) => [d.day, d]))
  const out: T[] = []
  for (let i = 23; i >= 0; i--) {
    const hour = dayjs().subtract(i, 'hour').format('HH')
    const hit = byHour.get(hour)
    out.push(hit ?? ({ ...(zero() as T), day: hour }))
  }
  return out
}

/** 槽位标签：天粒度 MM-DD；小时粒度 'HH:00'（24 槽隔 3 小时标一个，挤不下全标）。 */
function slotLabel(slot: string, granularity: 'day' | 'hour'): string {
  return granularity === 'hour' ? `${slot}:00` : dayjs(slot).format('MM-DD')
}

/** 思考强度档位展示名（null=模型默认）。 */
function effortLabel(effort: string | null): string {
  if (!effort || !effort.trim()) return '模型默认'
  const map: Record<string, string> = { none: '关闭', minimal: '极简', low: '低', medium: '中', high: '高' }
  return map[effort.trim().toLowerCase()] ?? effort
}

/** 模型名去掉日期后缀等噪音，排行条展示用。 */
function shortModel(model: string | null): string {
  return model && model.trim() ? model : '(未知)'
}

// ==================== 图表 hover 浮层（自定义、跟随指针） ====================

type ChartTipState = { x: number; y: number; content: ReactNode } | null

/**
 * 图表悬浮浮层状态：替代 SVG 原生 <title>（约 1s 延迟、样式不可控），
 * 指针在图表上移动即实时跟随显示关键数值。
 */
function useChartTip(): {
  tip: ChartTipState
  show: (e: { clientX: number; clientY: number }, content: ReactNode) => void
  hide: () => void
} {
  const [tip, setTip] = useState<ChartTipState>(null)
  const show = useCallback((e: { clientX: number; clientY: number }, content: ReactNode) => {
    setTip({ x: e.clientX, y: e.clientY, content })
  }, [])
  const hide = useCallback(() => setTip(null), [])
  return { tip, show, hide }
}

/** 浮层本体：position: fixed 跟随指针；贴右缘翻到左侧，贴顶缘翻到下方。 */
function ChartTip({ tip }: { tip: ChartTipState }) {
  if (!tip) return null
  const flipX = tip.x > window.innerWidth - 230
  const flipY = tip.y < 90
  const style: CSSProperties = {
    left: flipX ? tip.x - 14 : tip.x + 14,
    top: flipY ? tip.y + 18 : tip.y - 10,
    transform: flipX
      ? (flipY ? 'translate(-100%, 0)' : 'translate(-100%, -100%)')
      : (flipY ? 'none' : 'translate(0, -100%)'),
  }
  return (
    <div className="stats-chart-tip" role="tooltip" style={style}>
      {tip.content}
    </div>
  )
}

/** 浮层内的一行「标签 — 数值」。 */
function TipRow({ label, value, color }: { label: string; value: string; color?: string }) {
  return (
    <div className="stats-chart-tip__row">
      <span className="stats-chart-tip__label">
        {color && <span className="stats-legend__swatch" style={{ background: color }} />}
        {label}
      </span>
      <span className="stats-chart-tip__value">{value}</span>
    </div>
  )
}

// ==================== token 天趋势（SVG 迷你柱 × 2，独立量程） ====================

/**
 * 每日 token 迷你柱（评估 §3）：输入与输出拆成两张小图各画各的量程——原堆叠单图里
 * 输入 10.8万 vs 输出 302（1:360），输出段被压成不可见的细条。输入图叠缓存命中子段
 * （缓存是输入的子集，量纲相同，堆叠语义成立，保持琥珀/绿语义色）；输出图单序列独享
 * 全高，柱色按槽循环多色盘（评估 2026-12-11 多色体系）。
 * granularity=hour 时 day 字段为两位小时串（'00'-'23'），「今天」范围渲染最近 24 小时。
 */
function MiniTrendChart({ days, kind, granularity }: {
  days: StatsDayRow[]
  kind: 'in' | 'out'
  granularity: 'day' | 'hour'
}) {
  const areaRef = useRef<HTMLDivElement>(null)
  const svgRef = useRef<SVGSVGElement>(null)
  const [hoverIdx, setHoverIdx] = useState<number | null>(null)
  const { tip, show, hide } = useChartTip()
  const [width, setWidth] = useState(320)
  // 高度跟随卡片实际可用空间：同行卡片等高后图表填满剩余高度（2026-12-11 反馈）
  const [svgH, setSvgH] = useState(170)

  useEffect(() => {
    const el = areaRef.current
    if (!el) return
    const ro = new ResizeObserver((entries) => {
      const w = entries[0]?.contentRect.width
      const h = entries[0]?.contentRect.height
      if (w && w > 0) setWidth(w)
      // floor 防 svg 超出容器 1px 回灌 ResizeObserver
      if (h && h >= 100) setSvgH(Math.floor(h))
    })
    ro.observe(el)
    return () => ro.disconnect()
  }, [])

  const height = svgH
  const padL = 42
  const padR = 8
  const padT = 10
  const padB = 26
  const innerW = Math.max(40, width - padL - padR)
  const innerH = height - padT - padB

  const values = days.map((d) => {
    const input = Number(d.in_tokens) || 0
    const out = Number(d.out_tokens) || 0
    return kind === 'in' ? Math.max(input, Number(d.cached_tokens) || 0) : out
  })
  const max = Math.max(1, ...values)
  const slot = innerW / Math.max(1, days.length)
  const barW = Math.max(2, Math.min(slot * 0.62, 22))
  const steps = [0, max / 2, max]
  // 槽位标签密度：天粒度首尾+长范围抽样；小时粒度 24 槽每 3 小时标一个
  const labelOn = granularity === 'hour'
    ? (i: number) => i % 3 === 0
    : (i: number) => i === 0 || i === days.length - 1 || (days.length > 14 && i % Math.ceil(days.length / 10) === 0)

  const gridLines = steps.map((v, i) => {
    const y = padT + innerH - (v / max) * innerH
    return (
      <g key={i}>
        <line x1={padL} y1={y} x2={padL + innerW} y2={y} stroke="var(--color-border-light)" strokeWidth={1} />
        <text x={padL - 6} y={y + 3} textAnchor="end" fontSize={10} fill="var(--color-faint)">
          {fmtInt(v)}
        </text>
      </g>
    )
  })

  const bars = days.map((d, i) => {
    const x = padL + i * slot + (slot - barW) / 2
    const input = Number(d.in_tokens) || 0
    const cached = Math.min(Number(d.cached_tokens) || 0, input)
    const out = Number(d.out_tokens) || 0
    const hMain = ((kind === 'in' ? input : out) / max) * innerH
    const hCached = ((kind === 'in' ? cached : 0) / max) * innerH
    const mainColor = kind === 'in' ? C_IN : STACK_COLORS[i % STACK_COLORS.length]
    const total = input + out
    const slotText = labelOn(i) ? slotLabel(d.day, granularity) : ''
    const active = hoverIdx === i
    return (
      <g key={`${granularity}-${d.day}`}>
        {hMain - hCached > 0 && (
          <rect x={x} y={padT + innerH - hMain} width={barW} height={hMain - hCached}
            fill={mainColor} rx={1.5} opacity={hoverIdx == null || active ? 1 : 0.55} />
        )}
        {hCached > 0 && (
          <rect x={x} y={padT + innerH - hCached} width={barW} height={hCached}
            fill={C_CACHED} rx={1.5} opacity={hoverIdx == null || active ? 1 : 0.55} />
        )}
        {total === 0 && (
          <rect x={x} y={padT + innerH - 2} width={barW} height={2} fill="var(--color-border)" rx={1} />
        )}
        {slotText && (
          <text x={x + barW / 2} y={height - 8} textAnchor="middle" fontSize={10} fill="var(--color-faint)">
            {slotText}
          </text>
        )}
      </g>
    )
  })

  // 指针按 x 命中槽位（不是柱子本身）：空格槽也能悬浮看「当天 0」；
  // 命中态铺一条竖向色带，避免 2px 细柱必须精确压中才出提示。
  const onMove = (e: MouseEvent<SVGSVGElement>) => {
    const rect = svgRef.current?.getBoundingClientRect()
    if (!rect || rect.width <= 0) return
    const sx = ((e.clientX - rect.left) / rect.width) * width
    const i = Math.floor((sx - padL) / slot)
    if (i < 0 || i >= days.length) { setHoverIdx(null); hide(); return }
    setHoverIdx(i)
    const d = days[i]
    const input = Number(d.in_tokens) || 0
    const cached = Math.min(Number(d.cached_tokens) || 0, input)
    const out = Number(d.out_tokens) || 0
    const timeLabel = granularity === 'hour' ? `${d.day}:00` : dayjs(d.day).format('YYYY-MM-DD')
    show(e, (
      <>
        <div className="stats-chart-tip__title">{timeLabel}</div>
        <TipRow label="输入" value={fmtInt(input)} color={C_IN} />
        <TipRow label="其中缓存命中" value={fmtInt(cached)} color={C_CACHED} />
        <TipRow label="输出" value={fmtInt(out)} color={C_OUT} />
        <TipRow label="调用" value={`${fmtInt(d.calls)} 次`} />
      </>
    ))
  }

  const onLeave = () => { setHoverIdx(null); hide() }

  return (
    <div className="stats-trend-wrap">
      <div className="stats-trend-area" ref={areaRef}>
        <svg ref={svgRef} className="stats-trend__svg" width={width} height={height}
          role="img" aria-label={kind === 'in' ? '每日输入 token 柱状图' : '每日输出 token 柱状图'}
          onMouseMove={onMove} onMouseLeave={onLeave}>
          {gridLines}
          {hoverIdx != null && (
            <rect className="stats-trend__hover" x={padL + hoverIdx * slot} y={padT}
              width={slot} height={innerH} fill="var(--color-primary)" opacity={0.08} pointerEvents="none" />
          )}
          {bars}
        </svg>
      </div>
      <ChartTip tip={tip} />
    </div>
  )
}

// ==================== 工具天趋势（SVG 堆叠柱：成功/失败） ====================

/**
 * 每日工具调用堆叠柱：成功（主题蓝）在下、失败（红）在上，总高度 = 总调用数。
 * 与 token 趋势同构但更简：单指标、无缓存子段。
 */
function ToolTrendChart({ days, granularity }: { days: StatsToolDayRow[]; granularity: 'day' | 'hour' }) {
  const areaRef = useRef<HTMLDivElement>(null)
  const svgRef = useRef<SVGSVGElement>(null)
  const [hoverIdx, setHoverIdx] = useState<number | null>(null)
  const { tip, show, hide } = useChartTip()
  const [width, setWidth] = useState(400)
  // 同上：高度跟随卡片实际可用空间（与同排右侧表格卡片等高）
  const [svgH, setSvgH] = useState(190)

  useEffect(() => {
    const el = areaRef.current
    if (!el) return
    const ro = new ResizeObserver((entries) => {
      const w = entries[0]?.contentRect.width
      const h = entries[0]?.contentRect.height
      if (w && w > 0) setWidth(w)
      if (h && h >= 100) setSvgH(Math.floor(h))
    })
    ro.observe(el)
    return () => ro.disconnect()
  }, [])

  const height = svgH
  const padL = 46
  const padR = 8
  const padT = 10
  const padB = 26
  const innerW = Math.max(40, width - padL - padR)
  const innerH = height - padT - padB

  const totals = days.map((d) => Number(d.calls) || 0)
  const max = Math.max(1, ...totals)
  const slot = innerW / Math.max(1, days.length)
  const barW = Math.max(3, Math.min(slot * 0.62, 26))
  const steps = [0, max / 2, max]

  const gridLines = steps.map((v, i) => {
    const y = padT + innerH - (v / max) * innerH
    return (
      <g key={i}>
        <line x1={padL} y1={y} x2={padL + innerW} y2={y} stroke="var(--color-border-light)" strokeWidth={1} />
        <text x={padL - 6} y={y + 3} textAnchor="end" fontSize={10} fill="var(--color-faint)">
          {fmtInt(v)}
        </text>
      </g>
    )
  })

  const bars = days.map((d, i) => {
    const x = padL + i * slot + (slot - barW) / 2
    const calls = Number(d.calls) || 0
    const fails = Math.min(Number(d.fails) || 0, calls)
    const hCalls = (calls / max) * innerH
    const hFails = (fails / max) * innerH
    const yCalls = padT + innerH - hCalls
    const label = (granularity === 'hour' ? i % 3 === 0
      : i === 0 || i === days.length - 1 || (days.length > 14 && i % Math.ceil(days.length / 10) === 0))
      ? slotLabel(d.day, granularity)
      : ''
    const dim = hoverIdx == null || hoverIdx === i
    return (
      <g key={`${granularity}-${d.day}`}>
        {hCalls - hFails > 0 && <rect x={x} y={yCalls} width={barW} height={hCalls - hFails} fill={C_OUT} rx={1.5} opacity={dim ? 1 : 0.55} />}
        {hFails > 0 && <rect x={x} y={padT + innerH - hFails} width={barW} height={hFails} fill="var(--color-error)" rx={1.5} opacity={dim ? 1 : 0.55} />}
        {calls === 0 && (
          <rect x={x} y={padT + innerH - 2} width={barW} height={2} fill="var(--color-border)" rx={1} />
        )}
        {label && (
          <text x={x + barW / 2} y={height - 8} textAnchor="middle" fontSize={10} fill="var(--color-faint)">
            {label}
          </text>
        )}
      </g>
    )
  })

  // 同 token 图：按 x 命中槽位悬浮（空格槽也可看 0），命中态铺竖色带
  const onMove = (e: MouseEvent<SVGSVGElement>) => {
    const rect = svgRef.current?.getBoundingClientRect()
    if (!rect || rect.width <= 0) return
    const sx = ((e.clientX - rect.left) / rect.width) * width
    const i = Math.floor((sx - padL) / slot)
    if (i < 0 || i >= days.length) { setHoverIdx(null); hide(); return }
    setHoverIdx(i)
    const d = days[i]
    const calls = Number(d.calls) || 0
    const fails = Math.min(Number(d.fails) || 0, calls)
    const timeLabel = granularity === 'hour' ? `${d.day}:00` : dayjs(d.day).format('YYYY-MM-DD')
    show(e, (
      <>
        <div className="stats-chart-tip__title">{timeLabel}</div>
        <TipRow label="调用" value={`${fmtInt(calls)} 次`} color={C_OUT} />
        <TipRow label="失败" value={fails > 0 ? `${fmtInt(fails)} 次` : '0'} color="var(--color-error)" />
        <TipRow label="成功率" value={fmtPct(calls - fails, calls)} />
      </>
    ))
  }

  const onLeave = () => { setHoverIdx(null); hide() }

  return (
    <div className="stats-trend-wrap">
      <div className="stats-trend-area" ref={areaRef}>
        <svg ref={svgRef} className="stats-trend__svg" width={width} height={height} role="img" aria-label="每日工具调用堆叠柱状图"
          onMouseMove={onMove} onMouseLeave={onLeave}>
          {gridLines}
          {hoverIdx != null && (
            <rect className="stats-trend__hover" x={padL + hoverIdx * slot} y={padT}
              width={slot} height={innerH} fill="var(--color-primary)" opacity={0.08} pointerEvents="none" />
          )}
          {bars}
        </svg>
      </div>
      <ChartTip tip={tip} />
      <div className="stats-legend">
        <span><span className="stats-legend__swatch" style={{ background: C_OUT }} />成功</span>
        <span><span className="stats-legend__swatch" style={{ background: 'var(--color-error)' }} />失败</span>
      </div>
    </div>
  )
}

// ==================== 横向条形排行（模型 / 工具） ====================

function BarRanking({ rows }: { rows: StatsModelRow[] }) {
  const maxCalls = Math.max(1, ...rows.map((r) => Number(r.calls) || 0))
  return (
    <div className="stats-bars">
      {rows.map((r) => (
        <div
          key={`${r.model}-${r.provider}`}
          className="stats-bar-row"
          data-tip={`${shortModel(r.model)}${r.provider ? `（${r.provider}）` : ''}\n调用 ${fmtInt(r.calls)} 次${Number(r.fails) > 0 ? `（失败 ${r.fails}）` : ''}\n输入 ${fmtInt(r.in_tokens)} · 输出 ${fmtInt(r.out_tokens)}${Number(r.cached_tokens) > 0 ? ` · 缓存 ${fmtInt(r.cached_tokens)}` : ''}\n平均耗时 ${fmtMs(r.avg_ms)}`}
        >
          <span className="stats-bar-row__name">
            {shortModel(r.model)}
          </span>
          <span className="stats-bar-row__meta">
            {fmtInt(r.calls)} 次 · {fmtInt(r.in_tokens + r.out_tokens)} tok · {fmtMs(r.avg_ms)}
            {Number(r.fails) > 0 ? ` · 失败 ${r.fails}` : ''}
          </span>
          <div className="stats-bar-track">
            <div className="stats-bar-fill" style={{ width: `${Math.max(3, ((Number(r.calls) || 0) / maxCalls) * 100)}%` }} />
          </div>
        </div>
      ))}
    </div>
  )
}

// ==================== 提供商分布（水平堆叠条） ====================

/** 堆叠段取色：主题角色色循环（与主题无关的稳定序列，低饱和避免刺眼）。 */
const STACK_COLORS = [
  'var(--color-primary)',
  'var(--color-role-tool, oklch(0.78 0.14 75))',
  'var(--color-role-ai, oklch(0.76 0.165 155))',
  'var(--color-triad-a, oklch(0.63 0.16 22))',
  'var(--color-triad-b, oklch(0.63 0.16 142))',
  'var(--color-complement, oklch(0.63 0.16 82))',
]

function ProviderSplit({ rows }: { rows: StatsProviderRow[] }) {
  const totalCalls = rows.reduce((acc, r) => acc + (Number(r.calls) || 0), 0)
  if (!rows.length || totalCalls <= 0) {
    return <div className="stats-empty"><p>暂无模型调用记录</p></div>
  }
  return (
    <div>
      <div className="stats-stack">
        {rows.map((r, i) => (
          <div
            key={r.provider}
            className="stats-stack__seg"
            data-tip={`${r.provider || '(未归属)'}：${r.calls} 次（${fmtPct(r.calls, totalCalls)}）\n输入 ${fmtInt(r.in_tokens)} · 输出 ${fmtInt(r.out_tokens)}${Number(r.cached_tokens) > 0 ? ` · 缓存 ${fmtInt(r.cached_tokens)}` : ''}`}
            style={{ width: `${Math.max(1, ((Number(r.calls) || 0) / totalCalls) * 100)}%`, background: STACK_COLORS[i % STACK_COLORS.length] }}
          />
        ))}
      </div>
      <div className="stats-stack-legend">
        {rows.map((r, i) => (
          <div key={r.provider} className="stats-stack-legend__row">
            <span className="stats-legend__swatch" style={{ background: STACK_COLORS[i % STACK_COLORS.length] }} />
            <span className="stats-stack-legend__name">{r.provider || '(未归属)'}</span>
            <span className="stats-stack-legend__num">
              {r.calls} 次 · 输入 {fmtInt(r.in_tokens)} / 输出 {fmtInt(r.out_tokens)}
              {Number(r.cached_tokens) > 0 ? ` · 缓存 ${fmtInt(r.cached_tokens)}` : ''}
            </span>
          </div>
        ))}
      </div>
    </div>
  )
}

// ==================== MCP server 分布 ====================

/** MCP server 调用分布（与提供商分布同构的堆叠条 + 图例；内置工具不入组，后端已聚合为「(内置)」）。 */
function ServerSplit({ rows }: { rows: StatsServerRow[] }) {
  const totalCalls = rows.reduce((acc, r) => acc + (Number(r.calls) || 0), 0)
  if (!rows.length || totalCalls <= 0) {
    return <div className="stats-empty"><p>暂无工具调用记录</p></div>
  }
  return (
    <div>
      <div className="stats-stack">
        {rows.map((r, i) => (
          <div
            key={r.server}
            className="stats-stack__seg"
            data-tip={`${r.server}：${r.calls} 次（${fmtPct(r.calls, totalCalls)}）\n平均 ${fmtMs(r.avg_ms)}${Number(r.fails) > 0 ? ` · 失败 ${r.fails}` : ''}`}
            style={{ width: `${Math.max(1, ((Number(r.calls) || 0) / totalCalls) * 100)}%`, background: STACK_COLORS[i % STACK_COLORS.length] }}
          />
        ))}
      </div>
      <div className="stats-stack-legend">
        {rows.map((r, i) => (
          <div key={r.server} className="stats-stack-legend__row">
            <span className="stats-legend__swatch" style={{ background: STACK_COLORS[i % STACK_COLORS.length] }} />
            <span className="stats-stack-legend__name">{r.server}</span>
            <span className="stats-stack-legend__num">
              {r.calls} 次 · 平均 {fmtMs(r.avg_ms)}
              {Number(r.fails) > 0 ? ` · 失败 ${r.fails}` : ''}
            </span>
          </div>
        ))}
      </div>
    </div>
  )
}

// ==================== 思考分布 =====================

function EffortSplit({ rows, llmCalls }: { rows: StatsEffortRow[]; llmCalls: number }) {
  if (!rows.length) {
    return <div className="stats-empty"><p>暂无模型调用记录</p></div>
  }
  const on = rows.filter((r) => Number(r.thinking_on) === 1).reduce((acc, r) => acc + (Number(r.calls) || 0), 0)
  const off = rows.filter((r) => Number(r.thinking_on) !== 1).reduce((acc, r) => acc + (Number(r.calls) || 0), 0)
  const total = on + off || llmCalls || 1
  return (
    <div>
      <div className="stats-effort-gauge">
        <div
          className="stats-effort-gauge__seg"
          data-tip={`思考开启 ${on} 次（${fmtPct(on, total)}）`}
          style={{ width: `${(on / total) * 100}%`, background: C_OUT }}
        />
        <div
          className="stats-effort-gauge__seg"
          data-tip={`思考关闭 ${off} 次（${fmtPct(off, total)}）`}
          style={{ width: `${(off / total) * 100}%`, background: 'var(--color-surface-2)' }}
        />
      </div>
      <div className="stats-legend">
        <span><span className="stats-legend__swatch" style={{ background: C_OUT }} />思考开启 {fmtPct(on, total)}</span>
        <span>关闭 {fmtPct(off, total)}</span>
      </div>
      <div className="stats-effort-list">
        {rows.map((r, i) => (
          <div key={i} className="stats-effort-row">
            <span className={`stats-effort-row__badge ${Number(r.thinking_on) === 1 ? 'stats-effort-row__badge--on' : 'stats-effort-row__badge--off'}`}>
              {effortLabel(r.effort)}
            </span>
            <span className="stats-effort-row__num">{r.calls} 次 · 输出 {fmtInt(r.out_tokens)} tok · 平均 {fmtMs(r.avg_ms)}</span>
          </div>
        ))}
      </div>
    </div>
  )
}

// ==================== 工具排行 ====================

function ToolRankingTable({ rows }: { rows: StatsToolRankRow[] }) {
  if (!rows.length) {
    return <div className="stats-empty"><p>暂无工具调用记录</p><small>模型使用工具后自动累积</small></div>
  }
  return (
    <table className="stats-table">
      <thead>
        <tr>
          <th>工具</th><th>来源</th><th>次数</th><th>失败</th><th>平均耗时</th><th>最长</th>
        </tr>
      </thead>
      <tbody>
        {rows.map((r) => (
          <tr key={`${r.tool}-${r.mcp_server ?? 'builtin'}`}>
            <td>{r.tool}</td>
            <td>
              {r.mcp_server
                ? <span className="stats-table__tag">{r.mcp_server}</span>
                : <span className="stats-table__tag stats-table__tag--builtin">内置</span>}
            </td>
            <td>{r.calls}</td>
            <td className={Number(r.fails) > 0 ? 'stats-table__fail' : ''}>{Number(r.fails) > 0 ? r.fails : '—'}</td>
            <td>{fmtMs(r.avg_ms)}</td>
            <td>{fmtMs(r.max_ms)}</td>
          </tr>
        ))}
      </tbody>
    </table>
  )
}

// ==================== 明细 tabs ====================

type DetailTab = 'llm' | 'tools'

function DetailTables({ range }: { range: string }) {
  const [tab, setTab] = useState<DetailTab>('llm')
  const [llmRows, setLlmRows] = useState<StatsLlmCallRow[]>([])
  const [toolRows, setToolRows] = useState<StatsToolCallRow[]>([])
  const [llmDone, setLlmDone] = useState(false)
  const [toolDone, setToolDone] = useState(false)
  const [busy, setBusy] = useState(false)

  const PAGE = 60

  const load = useCallback((tab: DetailTab, offset: number, replace: boolean) => {
    setBusy(true)
    const p = tab === 'llm'
      ? fetchStatsLlmCalls(range, PAGE, offset)
        .then((r) => { setLlmRows((prev) => (replace ? r.items : [...prev, ...r.items])); setLlmDone(r.items.length < PAGE) })
      : fetchStatsToolCalls(range, PAGE, offset)
        .then((r) => { setToolRows((prev) => (replace ? r.items : [...prev, ...r.items])); setToolDone(r.items.length < PAGE) })
    p.finally(() => setBusy(false)).catch(() => setBusy(false))
  }, [range])

  useEffect(() => {
    load('llm', 0, true)
    load('tools', 0, true)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [range])

  const hasMore = tab === 'llm' ? !llmDone : !toolDone
  const more = () => load(tab, tab === 'llm' ? llmRows.length : toolRows.length, false)

  return (
    <div>
      <div className="stats-detail-tabs" role="tablist">
        <button type="button" className={tab === 'llm' ? 'stats-detail-tabs__active' : ''} onClick={() => setTab('llm')}>
          模型调用记录
        </button>
        <button type="button" className={tab === 'tools' ? 'stats-detail-tabs__active' : ''} onClick={() => setTab('tools')}>
          工具调用记录
        </button>
      </div>

      {tab === 'llm' && (llmRows.length === 0 ? (
        <div className="stats-empty"><p>所选范围内没有模型调用</p></div>
      ) : (
        <table className="stats-table">
          <thead>
            <tr>
              <th>时间</th><th>模型</th><th>提供商</th><th>思考</th><th>耗时</th>
              <th>输入</th><th>输出</th><th>缓存</th><th>状态</th>
            </tr>
          </thead>
          <tbody>
            {llmRows.map((r, i) => (
              <tr key={i}>
                <td>{dayjs(r.ts).format('MM-DD HH:mm:ss')}</td>
                <td className="stats-cell__model">{shortModel(r.model)}</td>
                <td>{r.provider || '—'}</td>
                <td>
                  <span className={`stats-thinking-dot ${Number(r.thinking_enabled) === 1 ? '' : 'stats-thinking-dot--off'}`} />
                  {Number(r.thinking_enabled) === 1 ? effortLabel(r.reasoning_effort) : '关闭'}
                </td>
                <td>{fmtMs(r.duration_ms)}</td>
                <td>{r.input_tokens == null ? '—' : fmtInt(r.input_tokens)}</td>
                <td>{r.output_tokens == null ? '—' : fmtInt(r.output_tokens)}</td>
                <td>{r.cached_tokens == null ? '—' : fmtInt(r.cached_tokens)}</td>
                <td className={Number(r.success) === 1 ? '' : 'stats-cell__err'} title={r.error ?? undefined}>
                  {Number(r.success) === 1 ? <span className="stats-status">成功</span> : `失败：${r.error ?? ''}`}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      ))}

      {tab === 'tools' && (toolRows.length === 0 ? (
        <div className="stats-empty"><p>所选范围内没有工具调用</p></div>
      ) : (
        <table className="stats-table">
          <thead>
            <tr>
              <th>时间</th><th>工具</th><th>来源</th><th>耗时</th><th>状态</th>
            </tr>
          </thead>
          <tbody>
            {toolRows.map((r, i) => (
              <tr key={i}>
                <td>{dayjs(r.ts).format('MM-DD HH:mm:ss')}</td>
                <td>{r.tool_name}</td>
                <td>
                  {r.mcp_server
                    ? <span className="stats-table__tag">{r.mcp_server}</span>
                    : <span className="stats-table__tag stats-table__tag--builtin">内置</span>}
                </td>
                <td>{fmtMs(r.duration_ms)}</td>
                <td className={Number(r.success) === 1 ? '' : 'stats-cell__err'} title={r.error ?? undefined}>
                  {Number(r.success) === 1 ? <span className="stats-status">成功</span> : `失败：${r.error ?? ''}`}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      ))}

      {hasMore && (
        <button type="button" className="stats-detail-more" onClick={more} disabled={busy}>
          {busy ? '加载中…' : '加载更多'}
        </button>
      )}
    </div>
  )
}

// ==================== 页面主体 ====================

export default function StatsPage({ onToggleSidebar, sidebarToggleLabel }: {
  onToggleSidebar: () => void
  sidebarToggleLabel: string
}) {
  // 默认「今天」（2026-12-11 反馈：最常用视角放最前）
  const [range, setRange] = useState('1')
  const [dash, setDash] = useState<StatsDashboard | null>(null)
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    let alive = true
    setLoading(true)
    setError(null)
    fetchStatsDashboard(range)
      .then((d) => { if (alive) setDash(d) })
      .catch((e) => { if (alive) setError(e?.message ?? '统计加载失败') })
      .finally(() => { if (alive) setLoading(false) })
    return () => { alive = false }
  }, [range])

  const llm = dash?.llm
  const tool = dash?.tool
  const granularity = dash?.trendGranularity ?? 'day'
  const fillSlots = <T extends { day: string }>(days: T[], zero: () => Omit<T, 'day'>): T[] =>
    granularity === 'hour' ? fillHourSlots(days, zero) : fillDaySlots(days, range, zero)
  const cacheHit = llm && Number(llm.in_tokens) > 0 ? fmtPct(Number(llm.cached_tokens), Number(llm.in_tokens)) : '—'
  const thinkShare = llm ? fmtPct(Number(llm.thinking_on), Number(llm.calls)) : '—'
  const toolFail = tool ? fmtPct(Number(tool.fails), Number(tool.calls)) : '—'
  const empty = dash && Number(llm?.calls) === 0 && Number(tool?.calls) === 0

  return (
    <div className="stats-page">
      <header className="stats-page__header">
        <button
          type="button"
          className="chat-header__menu"
          onClick={onToggleSidebar}
          data-tip={sidebarToggleLabel}
          aria-label={sidebarToggleLabel}
        >
          <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round">
            <line x1="3" y1="6" x2="21" y2="6" /><line x1="3" y1="12" x2="21" y2="12" /><line x1="3" y1="18" x2="21" y2="18" />
          </svg>
        </button>
        <h1 className="stats-page__title">用量统计</h1>
        <div className="stats-page__range" role="tablist" aria-label="时间范围">
          {RANGES.map((r) => (
            <button
              key={r.key}
              type="button"
              className={`stats-page__range-btn ${range === r.key ? 'stats-page__range-btn--active' : ''}`}
              onClick={() => setRange(r.key)}
            >
              {r.label}
            </button>
          ))}
        </div>
      </header>
      <div className="stats-page__rule" />

      {error && <div className="stats-error">统计加载失败：{error}</div>}
      {loading && !dash && <div className="stats-loading">正在加载统计…</div>}

      {dash && (
        <>
          {empty ? (
            <div className="stats-empty" style={{ margin: 'var(--space-5)' }}>
              <p>还没有用量记录</p>
              <small>随聊天与工具使用自动累积：每次模型调用、每次工具执行都会记录在这里</small>
            </div>
          ) : (
            <div className="stats-body">
              {/* 指标卡片阵：LLM 组 + 工具组，每张指标独立卡片 */}
              <div className="stats-section--wide stats-metrics">
                <div className="stats-metric">
                  <span className="stats-metric__value">{fmtInt(llm?.calls)}<small>次</small></span>
                  <span className="stats-metric__label">模型调用</span>
                  <span className="stats-metric__note">平均 {fmtMs(llm?.avg_ms)} · P95 {fmtMs(dash?.llmP95Ms)}</span>
                </div>
                <div className="stats-metric">
                  <span className={`stats-metric__value ${Number(llm?.fails) > 0 ? 'stats-metric__value--fail' : ''}`}>
                    {fmtInt(llm?.fails)}
                  </span>
                  <span className="stats-metric__label">调用失败</span>
                </div>
                <div className="stats-metric">
                  <span className="stats-metric__value">{fmtInt(llm?.in_tokens)}</span>
                  <span className="stats-metric__label">输入 tokens</span>
                  <span className="stats-metric__note">缓存命中 {cacheHit}</span>
                </div>
                <div className="stats-metric">
                  <span className="stats-metric__value">{fmtInt(llm?.out_tokens)}</span>
                  <span className="stats-metric__label">输出 tokens</span>
                  {Number(llm?.reasoning_tokens) > 0 && (
                    <span className="stats-metric__note">其中思考 {fmtInt(llm?.reasoning_tokens)}</span>
                  )}
                </div>
                <div className="stats-metric">
                  <span className="stats-metric__value">{fmtInt(llm?.cached_tokens)}</span>
                  <span className="stats-metric__label">缓存命中 tokens</span>
                </div>
                <div className="stats-metric">
                  <span className="stats-metric__value">{thinkShare}</span>
                  <span className="stats-metric__label">思考开启占比</span>
                </div>
                <div className="stats-metric">
                  <span className="stats-metric__value">{fmtInt(tool?.calls)}<small>次</small></span>
                  <span className="stats-metric__label">工具调用</span>
                  <span className="stats-metric__note">平均 {fmtMs(tool?.avg_ms)} · P95 {fmtMs(dash?.toolP95Ms)}</span>
                </div>
                <div className="stats-metric">
                  <span className={`stats-metric__value ${Number(tool?.fails) > 0 ? 'stats-metric__value--fail' : ''}`}>
                    {toolFail}
                  </span>
                  <span className="stats-metric__label">工具失败率</span>
                  <span className="stats-metric__note">最长 {fmtMs(tool?.max_ms)}</span>
                </div>
              </div>

              {/* 每日 token 趋势（宽栏）：输入/输出拆两张小图各画各的量程（评估 §3），
                  日期槽位按范围补齐（评估 §4） */}
              <div className="stats-section stats-section--wide">
                <h2 className="stats-section__title">每日 token 用量</h2>
                {(dash.llmTrend?.length ?? 0) === 0
                  ? <div className="stats-empty"><p>所选范围内没有模型调用</p></div>
                  : (
                    <>
                      <div className="stats-trend-pair">
                        <div className="stats-trend-card">
                          <h3 className="stats-trend-card__title">输入 tokens</h3>
                          <MiniTrendChart granularity={granularity} days={fillSlots(dash.llmTrend, () => ({ in_tokens: 0, out_tokens: 0, cached_tokens: 0, calls: 0 }))} kind="in" />
                        </div>
                        <div className="stats-trend-card">
                          <h3 className="stats-trend-card__title">输出 tokens</h3>
                          <MiniTrendChart granularity={granularity} days={fillSlots(dash.llmTrend, () => ({ in_tokens: 0, out_tokens: 0, cached_tokens: 0, calls: 0 }))} kind="out" />
                        </div>
                      </div>
                      {/* 图例提到组级：两张小图结构完全一致，等高不被单侧图例破坏 */}
                      <div className="stats-legend">
                        <span><span className="stats-legend__swatch" style={{ background: C_IN }} />输入</span>
                        <span><span className="stats-legend__swatch" style={{ background: C_CACHED }} />其中缓存命中</span>
                      </div>
                    </>
                  )}
              </div>

              {/* 模型排行 */}
              <div className="stats-section">
                <h2 className="stats-section__title">模型排行</h2>
                {(dash.byModel?.length ?? 0) === 0
                  ? <div className="stats-empty"><p>暂无模型调用记录</p></div>
                  : <BarRanking rows={dash.byModel} />}
              </div>

              {/* 思考分布 */}
              <div className="stats-section">
                <h2 className="stats-section__title">思考开关与强度</h2>
                <EffortSplit rows={dash.effortSplit ?? []} llmCalls={Number(llm?.calls) || 0} />
              </div>

              {/* 提供商分布 + MCP server 分布 */}
              <div className="stats-section">
                <h2 className="stats-section__title">提供商分布</h2>
                <ProviderSplit rows={dash.byProvider ?? []} />
              </div>

              <div className="stats-section">
                <h2 className="stats-section__title">MCP 来源分布</h2>
                <ServerSplit rows={dash.toolByServer ?? []} />
              </div>

              {/* 工具趋势 + 工具排行（日期槽位同口径补齐，评估 §4） */}
              <div className="stats-section">
                <h2 className="stats-section__title">每日工具调用</h2>
                {(dash.toolTrend?.length ?? 0) === 0
                  ? <div className="stats-empty"><p>所选范围内没有工具调用</p></div>
                  : <ToolTrendChart granularity={granularity} days={fillSlots(dash.toolTrend, () => ({ calls: 0, fails: 0 }))} />}
              </div>

              <div className="stats-section">
                <h2 className="stats-section__title">工具调用排行</h2>
                <ToolRankingTable rows={dash.toolRanking ?? []} />
              </div>

              {/* 明细 */}
              <div className="stats-section stats-section--wide">
                <h2 className="stats-section__title">明细</h2>
                <DetailTables range={range} />
              </div>
            </div>
          )}
        </>
      )}
    </div>
  )
}
