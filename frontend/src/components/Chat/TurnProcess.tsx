import { memo, useEffect, useRef, useState } from 'react'
import type { Message, ToolCall, TurnSegment } from '../../types'
import { formatToolDuration, summarizeToolCall } from '../../utils/toolSummary'
import { openFilePreview } from '../../stores/previewStore'
import { CollapsibleIO, EditDiff, editDiffPairsOf, previewablePathOf } from './ToolCallParts'
import BarsSpinner from './BarsSpinner'
import { Icon } from './Sidebar'
import './TurnProcess.scss';

/**
 * 回复过程时序流（2026-12-11 重设计）：思考/解说/工具/技能按真实发生顺序交替平铺在
 * 气泡正文里，各块独立折叠——思考不再藏在统一折叠面板里，一眼看到推理脉络。
 *
 * 解说段（kind='text'）来自模型在两次工具调用之间输出的正文：useSSE 在下一个
 * tool_call 到达时按正文游标切出，落进时间线；最终回答不切，仍独立渲染在组外
 * （MessageItem 负责）。正文气泡保留全文，解说段在时间线里另有一份，便于对照时序。
 *
 * 结构：[状态行「正在处理/已处理，用时 X」] → [思考块/解说行/工具块/技能块交替] → 最终正文
 *
 * 数据源 message.timeline（useSSE 按事件到达顺序写入，随消息持久化）；旧消息没有
 * timeline 时从 thinking/toolCalls/skillsLoaded 推导，保证历史可渲染。
 *
 * 长度治理：块数超过 TAIL_COLLAPSE_LIMIT 时默认只留前 TAIL_KEEP 个 + 「展开其余 N 块」，
 * 防长任务（百级工具行）把气泡撑爆；点击后全量展开。
 */

/** 触发尾段折叠的块数阈值：超过即把第 TAIL_KEEP 块之后藏进展开按钮 */
const TAIL_COLLAPSE_LIMIT = 14
/** 尾段折叠时保留可见的头部块数 */
const TAIL_KEEP = 8

export default function TurnProcess({ message }: { message: Message }) {
  // 状态行 = 总开关：收起时整个块流隐藏（只剩状态行），再点展开（2026-12-11 口准）
  const [flowOpen, setFlowOpen] = useState(true)
  const streaming = !!message.isStreaming
  // 流式中的秒级计时（完成后的耗时以 usage.durationMs 为权威值，随消息持久化）。
  // 页面隐藏时停跳：计时展示无人看，Interval 照跑会让长 timeline 气泡每秒全量
  // 重渲染（空闲 CPU 燃烧源）；隐藏期间 tick 归零无影响，回到前台计时器继续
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

  const segments = resolveTimeline(message)
  // hooks 顺序安全：tailOpen 必须在条件 return 之前声明（hooks 顺序不能随渲染路径变）
  const [tailOpen, setTailOpen] = useState(false)
  // 流式中即使还没有任何事件也渲染状态行（「正在处理」是唯一的活跃信号）
  if (!segments.length && !streaming) return null

  // 长度治理：块多时尾段默认收起（流式追加中动态超限也一样处理）
  const tailCollapsedByDefault = segments.length > TAIL_COLLAPSE_LIMIT
  const visible = tailCollapsedByDefault && !tailOpen
    ? segments.slice(0, TAIL_KEEP)
    : segments
  const hiddenCount = segments.length - visible.length

  const elapsedText = streaming
    ? formatElapsedShort(Math.max(0, Date.now() - message.timestamp))
    : formatElapsedSentence(message.usage?.durationMs)
  // 停止收尾（stopped）优先于错误：用户主动停不是失败；无 usage 时耗时无权威值，不再估
  const stateText = streaming
    ? '正在处理'
    : message.stopped
      ? '已停止'
      : message.error
        ? '处理失败'
        : '已处理'

  return (
    <div className="turn-process">
      <button
        type="button"
        className="turn-process__header"
        onClick={() => setFlowOpen((v) => !v)}
        data-tip={flowOpen ? '收起全部过程块' : '展开过程块'}
        aria-expanded={flowOpen}
      >
        {streaming && <span className="turn-process__dot" aria-hidden />}
        <span className="turn-process__state">
          {stateText}
          {elapsedText && `，用时 ${elapsedText}`}
        </span>
        {streaming && <ProgressChips message={message} />}
        {streaming && <CurrentTaskLabel message={message} segments={segments} />}
        <span className={`turn-process__collapse-icon${flowOpen ? '' : ' turn-process__collapse-icon--closed'}`} aria-hidden>⌃</span>
      </button>

      {flowOpen && (
      <div className="turn-process__flow">
        {visible.map((seg, i) => {
          const live = streaming && i === segments.length - 1
          if (seg.kind === 'thinking') return <ThinkingBlock key={seg.id} seg={seg} live={live} />
          if (seg.kind === 'text') return <NarrationRow key={seg.id} seg={seg} />
          if (seg.kind === 'skill') return <SkillRow key={seg.id} seg={seg} />
          return (
            <ToolRow
              key={seg.id}
              seg={seg}
              toolCall={(message.toolCalls ?? []).find((t) => t.id === seg.id)}
            />
          )
        })}
        {hiddenCount > 0 && (
          <button
            type="button"
            className="turn-process__more"
            onClick={() => setTailOpen(true)}
          >
            ⋯ 展开其余 {hiddenCount} 块
          </button>
        )}
        {/* 收起全部：长任务 flow 很长时不必滚回顶部点状态行（2026-12-11 反馈）；无块时不用收起 */}
        {visible.length > 0 && (
        <button
          type="button"
          className="turn-process__more"
          data-tip="收起全部过程块"
          onClick={() => setFlowOpen(false)}
        >
          ⌃ 收起
        </button>
        )}
      </div>
      )}
    </div>
  )
}

/** 本条消息是否带有过程内容（timeline/思考/工具/技能任一非空）——MessageItem 抑制三点占位用。 */
export function hasProcessContent(message: Message): boolean {
  return !!(message.timeline?.length
    || message.thinking?.length
    || message.toolCalls?.length
    || message.skillsLoaded?.length)
}

/** timeline 优先；旧消息从旧字段推导（思考拼接为一段 → 工具按序 → 未被 loadSkill 覆盖的技能）。 */
function resolveTimeline(message: Message): TurnSegment[] {
  if (message.timeline?.length) return message.timeline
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

/** 思考块（2026-12-11 重设计）：气泡正文里的独立块——主色左边条 + 淡底，头行
 *  「思考中…/已思考 · N 字」可点折叠；live 段（流式末段）自动展开直播、结束后自动收起。
 *  memo：流式 delta 只替换末段 seg 引用，历史思考块跳过重渲染。 */
const ThinkingBlock = memo(function ThinkingBlock({ seg, live }: { seg: TurnSegment; live: boolean }) {
  const [open, setOpen] = useState(live)
  const wasLive = useRef(live)
  useEffect(() => {
    if (wasLive.current && !live) setOpen(false)
    if (!wasLive.current && live) setOpen(true)
    wasLive.current = live
  }, [live])
  const text = seg.text ?? ''
  return (
    <div className={`turn-process__think ${live ? 'turn-process__think--live' : ''}`}>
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
        {!open && text && <span className="turn-process__row-preview">{text.length} 字</span>}
        <span className={`turn-process__row-arrow ${open ? 'open' : ''}`} aria-hidden><Icon.ChevronDown /></span>
      </button>
      {open && (
        <pre className="turn-process__thinking">
          {text}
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
  return (
    <div className={`turn-process__row ${running ? 'turn-process__row--running' : ''}`}>
      <button type="button" className="turn-process__row-head" onClick={() => setOpen((v) => !v)}>
        <span className="turn-process__row-icon turn-process__row-icon--tool" aria-hidden>
          <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
            {/* lucide wrench：工具行标识（与旧 ToolTrace 组头同款） */}
            <path d="M14.7 6.3a1 1 0 0 0 0 1.4l1.6 1.6a1 1 0 0 0 1.4 0l3.77-3.77a6 6 0 0 1-7.94 7.94l-6.91 6.91a2.12 2.12 0 0 1-3-3l6.91-6.91a6 6 0 0 1 7.94-7.94l-3.76 3.76z" />
          </svg>
        </span>
        <code className="turn-process__row-name">{seg.name ?? tc.name}</code>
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
          {hasDiff ? (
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
 *  异常长文本靠 pre-wrap + word-break 换行完整展示。memo：流式追加其他段时已落定的解说行跳过重渲染。 */
const NarrationRow = memo(function NarrationRow({ seg }: { seg: TurnSegment }) {
  const text = (seg.text ?? '').trim()
  if (!text) return null
  return (
    <div className="turn-process__narration" data-tip="模型在工具调用之间的解说">
      <span className="turn-process__narration-icon" aria-hidden>
        <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
          <path d="M21 15a2 2 0 0 1-2 2H7l-4 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2z" />
        </svg>
      </span>
      <span className="turn-process__narration-text">{text}</span>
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
