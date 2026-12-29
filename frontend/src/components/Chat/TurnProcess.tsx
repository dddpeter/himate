import { memo, useEffect, useMemo, useRef, useState } from 'react'
import type { ReactNode } from 'react'
import type { Message, SubagentRun, ToolCall, TurnSegment } from '../../types'
import { formatToolDuration, summarizeToolCall, toolDisplayName } from '../../utils/toolSummary'
import { openFilePreview } from '../../stores/previewStore'
import { CollapsibleIO, EditDiff, editDiffPairsOf, GitDiffView, hasGitDiffOutput, previewablePathOf } from './ToolCallParts'
import BarsSpinner from './BarsSpinner'
import MarkdownContent from './MarkdownContent'
import NarrationIcon from './NarrationIcon'
import { Icon } from './Sidebar'
import './TurnProcess.scss';

/**
 * 回复过程时序流（2026-12-11 重设计）：思考/解说/工具/技能按真实发生顺序交替平铺在
 * 气泡正文里，各块独立折叠——思考不再藏在统一折叠面板里，一眼看到推理脉络。
 *
 * 解说段（kind='text'）来自模型在两次工具调用之间输出的正文：useSSE 在下一个
 * tool_call 到达时按正文游标切出，落进时间线；最终回答不切，仍独立渲染在组外
 * （MessageItem 负责）。正文气泡渲染时按时间线把旁白前缀剥掉（narrationDedup），
 * 旁白只在时间线显示一次。
 *
 * 结构：[状态行「正在处理/已处理，用时 X」] → [思考块/解说行/工具块/技能块交替] → 最终正文
 *
 * 状态行是纯展示（2026-12-18 去整体折叠：过程区与回复气泡地位等同，不再一键收起）；
 * 连续 ≥3 个工具段折叠成一行摘要（TOOL_GROUP_MIN），点击展开——思考/旁白/技能天然打断分组。
 *
 * 数据源 message.timeline（useSSE 按事件到达顺序写入，随消息持久化）；旧消息没有
 * timeline 时从 thinking/toolCalls/skillsLoaded 推导，保证历史可渲染。
 *
 * 长度治理：百级工具行由工具折叠组（TOOL_GROUP_MIN）压缩——连续 ≥3 个工具段收成一行
 * 摘要，思考/旁白/技能天然打断分组，不整体省略任何段（2026-12-18 取消尾段折叠：
 * 「展开其余 N 块」会藏住末尾过程，与「过程区一眼看到在干什么」的目标相悖）。
 */

/** 连续工具段达到此数即折叠成一行摘要（门槛 3：2 个仍平铺） */
const TOOL_GROUP_MIN = 3

/** 只比较本组件真正读取的字段：流式 delta 每次都换新 message 对象（updateMessage 的
 *  map+spread），默认浅比较会全失效，过程区随之每帧重算。正文 content 不在其中——
 *  正文本就渲染在组外（MessageItem 负责），正文滚动不该拖过程区一起重渲染。 */
function sameProcessProps(prev: { message: Message }, next: { message: Message }): boolean {
  const a = prev.message
  const b = next.message
  return (
    a.id === b.id &&
    a.timeline === b.timeline &&
    a.toolCalls === b.toolCalls &&
    a.thinking === b.thinking &&
    a.skillsLoaded === b.skillsLoaded &&
    a.subagents === b.subagents &&
    a.progress === b.progress &&
    a.usage === b.usage &&
    a.timestamp === b.timestamp &&
    a.isStreaming === b.isStreaming &&
    a.stopped === b.stopped &&
    a.error === b.error
  )
}

const TurnProcess = memo(function TurnProcess({ message }: { message: Message }) {
  const streaming = !!message.isStreaming

  // 派生段序列按字段引用缓存：流式 delta 每次都换新 message 对象（updateMessage 的
  // map+spread），但 timeline/toolCalls 引用不变，此时跳过 resolveTimeline 的去重扫描。
  const segments = useMemo(
    () => resolveTimeline(message),
    [message.id, message.timeline, message.thinking, message.toolCalls, message.skillsLoaded],
  )
  /** 已展开的工具组（key = 组首段 id）：默认收起，点击摘要行展开 */
  const [openGroups, setOpenGroups] = useState<Set<string>>(() => new Set())
  // 流式中即使还没有任何事件也渲染状态行（「正在处理」是唯一的活跃信号）
  if (!segments.length && !streaming) return null

  // 停止收尾（stopped）优先于错误：用户主动停不是失败；无 usage 时耗时无权威值，不再估
  const stateText = streaming
    ? '正在处理'
    : message.stopped
      ? '已停止'
      : message.error
        ? '处理失败'
        : '已处理'

  const toggleGroup = (key: string) => {
    setOpenGroups((prev) => {
      const next = new Set(prev)
      if (next.has(key)) next.delete(key)
      else next.add(key)
      return next
    })
  }

  return (
    <div className="turn-process">
      {/* 状态行：纯展示（类名 turn-process__header 被 MessageList.scrollToLatestTurn 定位，勿改） */}
      <div className="turn-process__header">
        {streaming && <span className="turn-process__dot" aria-hidden />}
        <span className="turn-process__state">
          {stateText}
          <ElapsedText streaming={streaming} timestamp={message.timestamp} durationMs={message.usage?.durationMs} />
        </span>
        {streaming && <ProgressChips message={message} />}
        {streaming && <CurrentTaskLabel message={message} segments={segments} />}
      </div>

      <div className="turn-process__flow">
        {renderSegments(segments, message, streaming, openGroups, toggleGroup)}
      </div>
    </div>
  )
}, sameProcessProps)

export default TurnProcess

/** 状态行的耗时文本：流式中每秒自增。
 *  单独成组件是流式卡顿治理的关键（2026-12-29）——此前秒级 tick 挂在 TurnProcess 上，
 *  每秒触发整棵过程区（思考块/工具行/旁白 MarkdownContent）重渲染，几十行工具时人眼可感。
 *  现在 tick 只落在本组件内，父组件与段流不参与。 */
function ElapsedText({
  streaming,
  timestamp,
  durationMs,
}: {
  streaming: boolean
  timestamp: number
  durationMs?: number
}) {
  const [, setTick] = useState(0)
  useEffect(() => {
    if (!streaming || document.visibilityState !== 'visible') return
    const tick = () => setTick((v) => v + 1)
    const timer = setInterval(tick, 1000)
    const onVisible = () => {
      if (document.visibilityState === 'visible') tick()
    }
    document.addEventListener('visibilitychange', onVisible)
    return () => {
      clearInterval(timer)
      document.removeEventListener('visibilitychange', onVisible)
    }
  }, [streaming])

  const text = streaming
    ? formatElapsedShort(Math.max(0, Date.now() - timestamp))
    : formatElapsedSentence(durationMs)
  // 前半角逗号与文案同色，不该单独占位：无耗时时不渲染任何内容
  return text ? <>{`，用时 ${text}`}</> : null
}

/** 把段序列渲染成块流：连续 ≥TOOL_GROUP_MIN 个工具段并成一组折叠（展开态逐行平铺），
 *  其余段（思考/旁白/技能）原样渲染并天然打断分组。 */
function renderSegments(
  segments: TurnSegment[],
  message: Message,
  streaming: boolean,
  openGroups: Set<string>,
  toggleGroup: (key: string) => void,
) {
  const out: ReactNode[] = []
  let i = 0
  while (i < segments.length) {
    const seg = segments[i]
    if (seg.kind === 'subagent') {
      out.push(
        <SubagentBlock
          key={seg.id}
          seg={seg}
          run={message.subagents?.[seg.workerId ?? seg.id]}
        />,
      )
      i++
      continue
    }
    if (seg.kind !== 'tool') {
      const live = streaming && i === segments.length - 1
      if (seg.kind === 'thinking') out.push(<ThinkingBlock key={seg.id} seg={seg} live={live} />)
      else if (seg.kind === 'text') out.push(<NarrationRow key={seg.id} seg={seg} />)
      else out.push(<SkillRow key={seg.id} seg={seg} />)
      i++
      continue
    }
    // 统计从 i 起连续工具段长度
    let j = i
    while (j < segments.length && segments[j].kind === 'tool') j++
    const group = segments.slice(i, j)
    if (group.length >= TOOL_GROUP_MIN) {
      const key = group[0].id
      const open = openGroups.has(key)
      out.push(
        <ToolGroup
          key={key}
          group={group}
          message={message}
          open={open}
          onToggle={() => toggleGroup(key)}
        />,
      )
    } else {
      for (const s of group) {
        out.push(
          <ToolRow
            key={s.id}
            seg={s}
            toolCall={(message.toolCalls ?? []).find((t) => t.id === s.id)}
          />,
        )
      }
    }
    i = j
  }
  return out
}

/** 工具折叠组：连续 ≥3 个工具段收成一行摘要（工具名 × 次数 + 总次数 + 总耗时），点击展开 */
const ToolGroup = memo(function ToolGroup({
  group, message, open, onToggle,
}: {
  group: TurnSegment[]
  message: Message
  open: boolean
  onToggle: () => void
}) {
  // 组内按 id 建索引：百级工具时避免逐段 find 的 O(n·m) 比较（流式每秒重渲染会放大）
  const tcById = new Map((message.toolCalls ?? []).map((t) => [t.id, t]))
  const byName = new Map<string, number>()
  let totalMs = 0
  for (const seg of group) {
    const tc = tcById.get(seg.id)
    const name = seg.name ?? tc?.name ?? '?'
    byName.set(name, (byName.get(name) ?? 0) + 1)
    totalMs += tc?.durationMs ?? 0
  }
  const summary = [...byName.entries()]
    .sort((a, b) => b[1] - a[1])
    .map(([name, n]) => (n > 1 ? `${name} ×${n}` : name))
    .join(' · ')
  const duration = formatToolDuration(totalMs)
  return (
    <div className={`turn-process__group${open ? ' turn-process__group--open' : ''}`}>
      <button type="button" className="turn-process__group-head" onClick={onToggle} aria-expanded={open}>
        <span className="turn-process__row-icon turn-process__row-icon--tool" aria-hidden>
          <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
            <path d="M14.7 6.3a1 1 0 0 0 0 1.4l1.6 1.6a1 1 0 0 0 1.4 0l3.77-3.77a6 6 0 0 1-7.94 7.94l-6.91 6.91a2.12 2.12 0 0 1-3-3l6.91-6.91a6 6 0 0 1 7.94-7.94l-3.76 3.76z" />
          </svg>
        </span>
        <span className="turn-process__group-summary">{summary}</span>
        <span className="turn-process__group-meta">
          {group.length} 次调用{duration ? ` · ${duration}` : ''}
        </span>
        <span className={`turn-process__row-arrow ${open ? 'open' : ''}`} aria-hidden><Icon.ChevronDown /></span>
      </button>
      {open && group.map((seg) => (
        <ToolRow
          key={seg.id}
          seg={seg}
          toolCall={tcById.get(seg.id)}
        />
      ))}
    </div>
  )
})

/**
 * 子代理折叠组（PLAN-SUBAGENT-VISUAL）。
 *
 * <p>子代理动辄十几轮工具调用，混进主会话时间线会淹没主会话自己的推理脉络——
 * 故独立成一个折叠组：<b>默认收起</b>，收起时只显示「档位 · N 轮 · M 次工具调用 · 状态」，
 * 展开后看模型每轮输出与工具调用明细。
 *
 * <p>子代理在独立线程跑，用户此前只能黑盒等待（实测 14s/71s/最坏 500s），
 * 且子代理内的确认卡是自动放行的（见 WorkerAutoApprove）——折叠组让这些过程可见，
 * 用户才能判断「它在干什么、该不该继续等」。
 */
const SubagentBlock = memo(function SubagentBlock({ seg, run }: { seg: TurnSegment; run?: SubagentRun }) {
  // 默认收起：子代理是旁路过程，主会话的推理脉络优先
  const [open, setOpen] = useState(false)
  const tier = run?.tier ?? (seg.name?.includes('只读') ? 'scout' : 'worker')
  const label = tier === 'scout' ? '只读侦察子代理' : '可写执行子代理'
  const turns = run?.turns ?? []
  const tools = run?.tools ?? []
  const status = run?.status ?? 'running'
  const statusText = status === 'running' ? '运行中' : status === 'done' ? '已完成'
    : status === 'timeout' ? '超时' : status === 'failed' ? '失败' : status
  return (
    <div className={`turn-process__subagent${open ? ' turn-process__subagent--open' : ''}`}>
      <button
        type="button"
        className="turn-process__subagent-head"
        onClick={() => setOpen((v) => !v)}
        aria-expanded={open}
      >
        <span className="turn-process__row-icon turn-process__row-icon--subagent" aria-hidden>
          <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
            <circle cx="12" cy="5" r="2.5" />
            <circle cx="5" cy="19" r="2.5" />
            <circle cx="19" cy="19" r="2.5" />
            <path d="M12 7.5v4M12 11.5H5v5M12 11.5h7v5" />
          </svg>
        </span>
        <span className="turn-process__subagent-title">{label}</span>
        <span className="turn-process__subagent-meta">
          {turns.length > 0 && `${turns.length} 轮`}
          {turns.length > 0 && tools.length > 0 && ' · '}
          {tools.length > 0 && `${tools.length} 次工具调用`}
          {turns.length === 0 && tools.length === 0 && ' 等待中…'}
        </span>
        <span className={`turn-process__subagent-status turn-process__subagent-status--${status}`}>
          {statusText}
        </span>
        <span className={`turn-process__row-arrow ${open ? 'open' : ''}`} aria-hidden><Icon.ChevronDown /></span>
      </button>
      {open && (
        <div className="turn-process__subagent-body">
          {turns.length === 0 && tools.length === 0 && (
            <div className="turn-process__subagent-empty">子代理尚未产出可展示的过程</div>
          )}
          {tools.map((t) => (
            <div key={t.toolId} className="turn-process__subagent-tool">
              <div className="turn-process__subagent-tool-head">
                <span className="turn-process__subagent-tool-name">{t.toolName}</span>
                {t.durationMs != null && (
                  <span className="turn-process__subagent-tool-meta">{formatToolDuration(t.durationMs)}</span>
                )}
                {!t.done && <span className="turn-process__subagent-tool-meta">执行中…</span>}
              </div>
              {t.input && (
                <pre className="turn-process__subagent-code">{t.input}</pre>
              )}
              {t.output && (
                <pre className="turn-process__subagent-code turn-process__subagent-code--out">{t.output}</pre>
              )}
            </div>
          ))}
          {turns.map((t) => (
            <div key={t.round} className="turn-process__subagent-turn">
              <div className="turn-process__subagent-turn-head">第 {t.round} 轮</div>
              {t.text && <MarkdownContent text={t.text} />}
            </div>
          ))}
        </div>
      )}
    </div>
  )
})

/** timeline 优先；旧消息从旧字段推导（思考拼接为一段 → 工具按序 → 未被 loadSkill 覆盖的技能）。 */
function resolveTimeline(message: Message): TurnSegment[] {
  // 按 id 去重（2026-12-24）：撞锁风暴时代同一轮被双 POST，两条 SSE 流往同一 assistant
  // 消息各写一份 timeline 段（同 id），已持久化进库。React 遇重复 key 会省略子节点致
  // 过程区渲染错乱——渲染前保留首条丢重复。写入侧 appendTimelineSegment 已按 id 幂等，
  // 这里是库内历史脏数据的兜底清洗
  const seen = new Set<string>()
  const timeline = message.timeline?.filter((seg) => {
    if (seen.has(seg.id)) return false
    seen.add(seg.id)
    return true
  })
  if (timeline?.length) return timeline
  const segments: TurnSegment[] = []
  const thinkText = (message.thinking ?? []).map((s) => s.text).join('')
  if (thinkText) segments.push({ kind: 'thinking', id: `${message.id}-think`, text: thinkText })
  const coveredSkills = new Set<string>()
  for (const tc of message.toolCalls ?? []) {
    segments.push({ kind: 'tool', id: tc.id, name: tc.name })
    if (tc.name === 'loadSkill' && tc.input) {
      try {
        const args = JSON.parse(tc.input) as { name?: unknown }
        if (typeof args.name === 'string') coveredSkills.add(args.name)
      } catch {
        // input 非 JSON 时忽略，技能名回落到下面的 skillsLoaded 兜底
      }
    }
  }
  for (const name of message.skillsLoaded ?? []) {
    if (!coveredSkills.has(name)) {
      segments.push({ kind: 'skill', id: `${message.id}-skill-${name}`, name })
    }
  }
  return segments
}

/** 状态行右侧「当前事项」单行预览：取 timeline 末段摘要，超长省略。
 *  仅流式中渲染（完成后没有"正在处理"的概念）；互补色取主题色色相 +180°。 */
function CurrentTaskLabel({ message, segments }: { message: Message; segments: TurnSegment[] }) {
  const last = segments[segments.length - 1]
  let text: string | null = null
  if (last) {
    if (last.kind === 'thinking') {
      text = '思考中…'
    } else if (last.kind === 'skill') {
      text = `加载技能：${last.name}`
    } else if (last.kind === 'text') {
      text = last.text?.trim().slice(0, 60) ?? null
    } else {
      // 工具段：优先 running 中的工具摘要，未落库 toolCalls 时退回工具名
      const tc = (message.toolCalls ?? []).find((t) => t.id === last.id)
      text = tc ? summarizeToolCall(tc.name, tc.input, 60) : (last.name ?? null)
    }
  }
  if (!text) return null
  return (
    <span className="turn-process__current" data-tip={text}>
      {text}
    </span>
  )
}

/** 流式计时（紧凑）：50s / 2m05s */
function formatElapsedShort(ms: number): string {
  const totalSec = Math.max(0, Math.round(ms / 1000))
  return totalSec >= 90
    ? `${Math.floor(totalSec / 60)}m${String(totalSec % 60).padStart(2, '0')}s`
    : `${totalSec}s`
}

/** 完成态耗时（句子级，截图口径）：2 分 20 秒 / 45 秒；无数据返回 null */
function formatElapsedSentence(ms?: number): string | null {
  if (ms == null || ms <= 0) return null
  const totalSec = Math.round(ms / 1000)
  if (totalSec < 60) return `${totalSec} 秒`
  return `${Math.floor(totalSec / 60)} 分 ${totalSec % 60} 秒`
}

/** 流式中的预算进度 chips（搜索/抓取/轮数，从旧 ToolTrace 头部迁来）。 */
function ProgressChips({ message }: { message: Message }) {
  const p = message.progress
  return (
    <>
      {p?.searchUsed != null && p.searchUsed >= 0 && p.searchMax > 0 && (
        <span className="turn-process__chip" data-tip={`本会话搜索预算 ${p.searchUsed}/${p.searchMax}`}>
          搜索 {p.searchUsed}/{p.searchMax}
        </span>
      )}
      {p?.fetchUsed != null && p.fetchUsed >= 0 && p.fetchMax > 0 && (
        <span className="turn-process__chip" data-tip={`本会话网页抓取预算 ${p.fetchUsed}/${p.fetchMax}`}>
          抓取 {p.fetchUsed}/{p.fetchMax}
        </span>
      )}
      {p?.roundsUsed != null && p.roundsUsed >= 0 && p.roundsMax > 0 && (
        <span
          className={`turn-process__chip ${p.roundsUsed >= p.roundsMax ? 'turn-process__chip--hit' : ''}`}
          data-tip={`工具轮数预算 ${p.roundsUsed}/${p.roundsMax}——耗尽后可发「继续」接着做，进度不会丢`}
        >
          轮 {p.roundsUsed}/{p.roundsMax}
        </span>
      )}
    </>
  )
}

/** 思考首行预览（收起态替代字数）：取首个非空行，超 40 字省略 */
function firstLineOf(text: string): string {
  const line = text.split('\n').map((s) => s.trim()).find(Boolean) ?? ''
  return line.length > 40 ? `${line.slice(0, 40)}…` : line
}

/** 思考块直播渲染节流窗口（2026-12-23）：与 MarkdownContent 的 STREAM_RENDER_INTERVAL_MS
 *  对齐——thinking 直播 <pre> 文本每 delta 重排一次，长思考越到尾部开销越大。 */
const THINK_RENDER_INTERVAL_MS = 120

/** 思考块（2026-12-11 重设计）：气泡正文里的独立块——主色左边条 + 淡底，头行
 *  「思考中…/已思考 · N 字」可点折叠；live 段（流式末段）自动展开直播、结束后自动收起。
 *  memo：流式 delta 只替换末段 seg 引用，历史思考块跳过重渲染。 */
// named export 供单测直接挂载（2026-12-23）；文件默认导出仍是 TurnProcess
export const ThinkingBlock = memo(function ThinkingBlock({ seg, live }: { seg: TurnSegment; live: boolean }) {
  const [open, setOpen] = useState(live)
  const wasLive = useRef(live)
  useEffect(() => {
    if (wasLive.current && !live) setOpen(false)
    if (!wasLive.current && live) setOpen(true)
    wasLive.current = live
  }, [live])
  const text = seg.text ?? ''
  // 流式节流（2026-12-23，与 MarkdownContent 同款）：thinking 每 delta 变一次 seg 引用，
  // 直播态高频 setRenderText 让 <pre> 每帧重排长文本（长回复越到后面开销越大）；
  // 120ms 时间窗合并 delta，首 delta 立即渲染不延迟观感。live 转 false 立即刷终态，
  // 防止收尾时停在与真实差一帧的中间态。卸载清定时器，窗口中间态丢弃。
  const [renderText, setRenderText] = useState(text)
  const pendingRef = useRef(text)
  pendingRef.current = text
  const timerRef = useRef<ReturnType<typeof setTimeout> | undefined>(undefined)
  const lastRenderAtRef = useRef(0)
  useEffect(() => {
    if (text === renderText) return
    const sinceRender = Date.now() - lastRenderAtRef.current
    if (sinceRender < THINK_RENDER_INTERVAL_MS) {
      if (timerRef.current !== undefined) return
      timerRef.current = setTimeout(() => {
        timerRef.current = undefined
        setRenderText(pendingRef.current)
        lastRenderAtRef.current = Date.now()
      }, THINK_RENDER_INTERVAL_MS - sinceRender)
      return
    }
    lastRenderAtRef.current = Date.now()
    setRenderText(text)
  }, [text, renderText])
  // live→false 或卸载：立即刷终态/清理挂起定时器（依赖 text 确保终态含最后一个 delta）
  useEffect(() => {
    if (live) return
    if (timerRef.current !== undefined) {
      clearTimeout(timerRef.current)
      timerRef.current = undefined
    }
    if (text !== renderText) setRenderText(text)
  }, [live, text, renderText])
  useEffect(() => () => {
    if (timerRef.current !== undefined) clearTimeout(timerRef.current)
  }, [])
  return (
    <div className="turn-process__think">
      {/* TODO(耗时)：思考块暂不显示耗时，SSE 的 thinking 事件不带思考起止时间戳，
       *  前端拿不到数据源；补齐需改后端协议（收益不匹配风险，本轮按 plan §R4 砍掉） */}
      <button type="button" className="turn-process__think-head" onClick={() => setOpen((v) => !v)}>
        <span className="turn-process__row-icon" aria-hidden>
          <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
            {/* lucide brain：大脑轮廓 + 中缝与两半球 */}
            <path d="M12 18V5" />
            <path d="M15 13a4.17 4.17 0 0 1-3-4 4.17 4.17 0 0 1-3 4" />
            <path d="M17.707 6.294A3 3 0 1 0 12 5a3 3 0 1 0-5.707 1.294" />
            <path d="M17.996 5.125a4 4 0 0 1 2.526 5.77" />
            <path d="M18 18a4 4 0 0 0 2-7.465" />
            <path d="M19.967 17.482a4 4 0 1 1-7.967.517 4 4 0 1 1-7.967-.517" />
            <path d="M6 18a4 4 0 0 1-2-7.465" />
            <path d="M6.004 5.125a4 4 0 0 0-2.526 5.77" />
          </svg>
        </span>
        <span className="turn-process__row-label">{live ? '思考中…' : '已思考'}</span>
        {!open && text && <span className="turn-process__row-preview">{firstLineOf(text)}</span>}
        <span className={`turn-process__row-arrow ${open ? 'open' : ''}`} aria-hidden><Icon.ChevronDown /></span>
      </button>
      {open && (
        <pre className="turn-process__thinking">
          {renderText}
          {live && <span className="turn-process__thinking-cursor"><BarsSpinner size={12} /></span>}
        </pre>
      )}
    </div>
  )
})

/** 工具块：行 = 工具名 + 人话摘要预览 + 状态（执行中/执行失败/耗时）；展开看输入输出/diff/确认卡。
 *  memo：流式 delta 只动 timeline 文本/toolCalls 尾部，已完成工具行 tc 引用不变，跳过重渲染——
 *  思考/工具块多时每秒 reconcile 几十行是人眼可感的卡顿源 */
const ToolRow = memo(function ToolRow({ seg, toolCall: tc }: { seg: TurnSegment; toolCall?: ToolCall }) {
  const [open, setOpen] = useState(false)
  if (!tc) return null
  const running = tc.status === 'running'
  const failed = tc.status === 'error'
  const duration = formatToolDuration(tc.durationMs)
  const previewPath = previewablePathOf(tc.name, tc.input)
  const hasDiff = editDiffPairsOf(tc.name, tc.input).length > 0
  const hasGitDiff = hasGitDiffOutput(tc.name, tc.output)
  return (
    <div className="turn-process__row">
      <button type="button" className="turn-process__row-head" onClick={() => setOpen((v) => !v)}>
        <span className="turn-process__row-icon turn-process__row-icon--tool" aria-hidden>
          <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
            {/* lucide wrench：工具行标识（与旧 ToolTrace 组头同款） */}
            <path d="M14.7 6.3a1 1 0 0 0 0 1.4l1.6 1.6a1 1 0 0 0 1.4 0l3.77-3.77a6 6 0 0 1-7.94 7.94l-6.91 6.91a2.12 2.12 0 0 1-3-3l6.91-6.91a6 6 0 0 1 7.94-7.94l-3.76 3.76z" />
          </svg>
        </span>
        <code className="turn-process__row-name">{toolDisplayName(seg.name ?? tc.name)}</code>
        <span className="turn-process__row-preview" data-tip={summarizeToolCall(tc.name, tc.input, 200)}>
          {summarizeToolCall(tc.name, tc.input, 80)}
        </span>
        {previewPath && (
          <span
            className="turn-process__eye"
            data-tip="预览文件"
            role="button"
            tabIndex={0}
            aria-label={`预览 ${previewPath}`}
            onClick={(e) => {
              e.stopPropagation()
              openFilePreview(previewPath)
            }}
            onKeyDown={(e) => {
              if (e.key === 'Enter' || e.key === ' ') {
                e.stopPropagation()
                openFilePreview(previewPath)
              }
            }}
          >
            <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
              <path d="M1 12s4-8 11-8 11 8 11 8-4 8-11 8-11-8-11-8z" />
              <circle cx="12" cy="12" r="3" />
            </svg>
          </span>
        )}
        {running && (
          <span className="turn-process__row-status turn-process__row-status--running">
            {tc.confirm && !tc.confirm.settled ? '等待确认' : '执行中'}
          </span>
        )}
        {failed && (
          <span className="turn-process__row-status turn-process__row-status--error">
            <Icon.AlertTriangle /> 执行失败
          </span>
        )}
        {!running && !failed && duration && <span className="turn-process__row-duration">{duration}</span>}
        <span className={`turn-process__row-arrow ${open ? 'open' : ''}`} aria-hidden><Icon.ChevronDown /></span>
      </button>

      {open && (
        <div className="turn-process__row-body">
          {hasGitDiff ? (
            /* gitDiff：unified diff 逐行着色（段头 + 文件头 + hunk 头 + 增删行） */
            <>
              <GitDiffView output={tc.output} />
              {tc.input && <CollapsibleIO kind="in" text={tc.input} />}
            </>
          ) : hasDiff ? (
            /* editFile/editFileBatch：替换对以红绿 diff 展示（diff 只进 UI，回喂模型的是精简回执） */
            <>
              <EditDiff name={tc.name} input={tc.input} />
              {tc.output && <CollapsibleIO kind="out" text={tc.output} />}
            </>
          ) : (
            <>
              {tc.input && <CollapsibleIO kind="in" text={tc.input} />}
              {tc.output && <CollapsibleIO kind="out" text={tc.output} />}
            </>
          )}
        </div>
      )}
    </div>
  )
})

/** 解说行：模型在工具调用之间的中文旁白（如「先读一下 X 确认字段」）。
 *  不折叠、不做省略号截断——它就是一句进度说明，藏起来就失去「边做边说」的意义；
 *  旁白常夹 markdown（行内代码、加粗、列表、围栏块），走共享 MarkdownContent 管线渲染，
 *  与气泡正文同一套排版（remark-gfm + 代码块高亮 + 本地路径链接化），不再当纯文本塞 span。
 *  memo：流式追加其他段时已落定的解说行跳过重渲染。 */
const NarrationRow = memo(function NarrationRow({ seg }: { seg: TurnSegment }) {
  // 压缩连续换行（\n{2,} → 单个换行）：模型旁白常夹空行分段，过程区一行行堆叠太空；
  // 单个换行保留（多句解说换行仍可读）。markdown 语义不受影响（空行在段落内本就被折叠）。
  const text = (seg.text ?? '').replace(/\n{2,}/g, '\n').trim()
  if (!text) return null
  return (
    <div className="turn-process__narration">
      <span className="turn-process__narration-icon" aria-hidden>
        <NarrationIcon />
      </span>
      <div className="turn-process__narration-text">
        <MarkdownContent text={text} className="message-text" />
      </div>
    </div>
  )
})

/** 技能块：静态一行「已加载技能：xxx」（skill 事件在流首注入，用户指定路径）。 */
function SkillRow({ seg }: { seg: TurnSegment }) {
  return (
    <div className="turn-process__row turn-process__row--skill">
      <span className="turn-process__row-icon" aria-hidden><Icon.Zap /></span>
      <span className="turn-process__row-label">
        已加载技能：<span className="turn-process__skill-name">{seg.name}</span>
      </span>
    </div>
  )
}
