import { useEffect, useState } from 'react'
import { fetchCheckpointDetail, fetchSessionCheckpoints, fetchSessionTopics } from '../../api/client'
import { useChatStore } from '../../stores/chatStore'
import type { CheckpointDetail, MemoryCheckpoint, SessionTopic } from '../../types'
import { Icon } from './Sidebar'
import './TopicTimeline.scss'

/** 归档原文最多展示的条数（超出给一行提示，避免抽屉被长对话撑爆）。 */
const MAX_DETAIL_MESSAGES = 40

/** 每段覆盖的回合数（至少 1，避免除零）。 */
function turnSpan(t: SessionTopic): number {
  return Math.max(1, (t.endTurn ?? t.startTurn) - t.startTurn + 1)
}

/** 段的轮次文案：单轮「第 3 轮」，多轮「第 3–7 轮」。 */
function turnText(t: SessionTopic): string {
  return t.endTurn !== t.startTurn ? `第 ${t.startTurn}–${t.endTurn} 轮` : `第 ${t.startTurn} 轮`
}

/** 时刻文案：与会话当天同日只给 HH:mm，跨天带 MM-DD（时间轴次要信息，不追求精确到秒）。 */
function clockText(ts: number, ref: number = Date.now()): string {
  const d = new Date(ts)
  const p = (n: number) => String(n).padStart(2, '0')
  const hm = `${p(d.getHours())}:${p(d.getMinutes())}`
  return new Date(ref).toDateString() === d.toDateString() ? hm : `${p(d.getMonth() + 1)}-${p(d.getDate())} ${hm}`
}

/** 段的时间区间：只覆盖一轮（起点=终点）就只给起点时刻。 */
function spanRange(t: SessionTopic): string {
  const from = clockText(t.startAt)
  if (t.endAt <= t.startAt) return from
  return `${from}–${clockText(t.endAt)}`
}

type CheckpointTone = 'primary' | 'warning' | 'error'

/** 检查点类型 → 中文标签与色调（kind 由后端 MemoryCheckpointStore 定义）。 */
function checkpointMeta(kind: string): { text: string; tone: CheckpointTone } {
  switch (kind) {
    case 'COMPACT': return { text: '上下文压缩', tone: 'primary' }
    case 'HARD_TRIM': return { text: '超限裁剪', tone: 'warning' }
    case 'DEGRADE': return { text: '工具输出降级', tone: 'warning' }
    case 'COMPACT_FAIL': return { text: '压缩失败', tone: 'error' }
    default: return { text: '检查点', tone: 'primary' }
  }
}

/** 归档原文的每条是 ChatMessage 序列化 JSON——字段宽松解析，不绑定具体版本字段名。 */
function parseArchivedMessage(m: unknown): { role: string; text: string } {
  if (!m || typeof m !== 'object') return { role: '消息', text: String(m ?? '') }
  const o = m as Record<string, unknown>
  const type = String(o.type ?? '').toUpperCase()
  const role = type.includes('USER') ? '用户' : type.includes('AI') ? 'HiMate' : '工具'
  const raw = typeof o.text === 'string' ? o.text : typeof o.content === 'string' ? o.content : ''
  const text = raw.trim() || '（此条无正文，可能是工具调用记录）'
  return { role, text }
}

/**
 * 把检查点按时间归入主题段：某段开始之后、下一段开始之前发生的压缩归该段；
 * 更早的归首段、更晚的归末段。压缩记录只有时刻没有回合号，靠发生时刻落在哪段起点之后定位。
 */
function groupCheckpoints(topics: SessionTopic[], checkpoints: MemoryCheckpoint[]): MemoryCheckpoint[][] {
  const groups: MemoryCheckpoint[][] = topics.map(() => [])
  if (topics.length === 0) return groups
  const sorted = [...checkpoints].sort((a, b) => a.createdAt - b.createdAt)
  for (const cp of sorted) {
    let idx = 0
    for (let i = 0; i < topics.length; i++) {
      if (cp.createdAt >= topics[i].startAt) idx = i
    }
    groups[idx].push(cp)
  }
  return groups
}

interface CheckpointView {
  cp: MemoryCheckpoint
  expanded: boolean
  loading: boolean
  /** undefined=未加载 · null=读取失败 · 其它=已加载 */
  detail: CheckpointDetail | null | undefined
  onToggle: () => void
}

/** 单条压缩记录：点头部展开归档原文（摘要全文 + 消息列表）。 */
function CheckpointItem({ cp, expanded, loading, detail, onToggle }: CheckpointView) {
  const meta = checkpointMeta(cp.kind)
  const summary = cp.summary?.trim()
  const messages = detail?.messages ?? []
  return (
    <li className={`topic-cp topic-cp--${meta.tone}`}>
      <button
        type="button"
        className="topic-cp__head"
        aria-expanded={expanded}
        onClick={onToggle}
        title={expanded ? '收起归档原文' : '展开查看归档原文'}
      >
        <span className="topic-cp__icon" aria-hidden><Icon.Compress /></span>
        <span className="topic-cp__kind">{meta.text}</span>
        <span className="topic-cp__meta">{cp.messageCount} 条消息 · {clockText(cp.createdAt)}</span>
        <span className={`topic-cp__chev${expanded ? ' topic-cp__chev--open' : ''}`} aria-hidden><Icon.Chevron /></span>
      </button>
      {!expanded && summary && <p className="topic-cp__summary" title={summary}>{summary}</p>}
      {expanded && (
        <div className="topic-cp__detail">
          {summary && <p className="topic-cp__summary topic-cp__summary--full">{summary}</p>}
          {loading ? (
            <p className="topic-cp__detail-hint">读取归档原文…</p>
          ) : detail === undefined || detail === null ? (
            <p className="topic-cp__detail-hint">原文读取失败（归档可能已清理）</p>
          ) : messages.length === 0 ? (
            <p className="topic-cp__detail-hint">这条归档没有原文消息</p>
          ) : (
            <ul className="topic-cp__messages">
              {messages.slice(0, MAX_DETAIL_MESSAGES).map((m, i) => {
                const mm = parseArchivedMessage(m)
                return (
                  <li key={i} className="topic-cp__msg">
                    <span className="topic-cp__msg-role">{mm.role}</span>
                    <span className="topic-cp__msg-text">{mm.text}</span>
                  </li>
                )
              })}
              {messages.length > MAX_DETAIL_MESSAGES && (
                <li className="topic-cp__detail-hint">仅展示前 {MAX_DETAIL_MESSAGES} 条，共 {messages.length} 条</li>
              )}
            </ul>
          )}
        </div>
      )}
    </li>
  )
}

/** 统计条：n 段主题 / 换题 n 次 / 共 n 轮 / 压缩 n 次。 */
function Stats({ topics, switches, totalTurns, cpCount }: {
  topics: number
  switches: number
  totalTurns: number
  cpCount: number
}) {
  return (
    <div className="topic-stats">
      {topics > 0 && (
        <>
          <span className="topic-stat"><b>{topics}</b> 段主题</span>
          <span className="topic-stat">换题 <b>{switches}</b> 次</span>
          <span className="topic-stat">共 <b>{totalTurns}</b> 轮对话</span>
        </>
      )}
      {cpCount > 0 && <span className="topic-stat topic-stat--cp">记忆压缩 <b>{cpCount}</b> 次</span>}
    </div>
  )
}

/** 抽屉：会话主题变化时间轴（PLAN-TOPIC-TIMELINE）。
 *
 * <p>数据只来自本轮之后的新记录——历史会话没有轨迹时展示空态说明，不回填。
 * 每段主题的宽度按覆盖轮数分配，让「一个主题聊了很久」在视觉上真的更长。
 * 记忆压缩检查点按发生时刻归入对应主题段，点开可看归档原文；主题段可一键定位回聊天里那一轮。
 */
export default function TopicTimeline({ open, sessionId, onClose, variant = 'drawer' }: {
  open: boolean
  sessionId: string
  onClose: () => void
  /** drawer：独立遮罩抽屉；dock：嵌在右侧面板里（不叠遮罩、不抢 Esc、自己滚） */
  variant?: 'drawer' | 'dock'
}) {
  const [topics, setTopics] = useState<SessionTopic[]>([])
  const [checkpoints, setCheckpoints] = useState<MemoryCheckpoint[]>([])
  const [loading, setLoading] = useState(false)
  // 展开的检查点 seq 与其归档原文（undefined=未加载 · null=失败）
  const [expandedCp, setExpandedCp] = useState<number | null>(null)
  const [cpDetails, setCpDetails] = useState<Record<number, CheckpointDetail | null>>({})
  const [cpLoading, setCpLoading] = useState<number | null>(null)
  const [jumpHint, setJumpHint] = useState('')
  // 主题段内压缩卡折叠态（默认全部收起；key=主题段 seq）
  const [openTopics, setOpenTopics] = useState<Record<number, boolean>>({})

  // 打开时拉一次：轨迹随对话进展变化，重新打开即刷新（不开着轮询——它是回看视图）
  useEffect(() => {
    if (!open || !sessionId) return
    let cancelled = false
    setLoading(true)
    setExpandedCp(null)
    setCpDetails({})
    setJumpHint('')
    setOpenTopics({})
    void Promise.all([fetchSessionTopics(sessionId), fetchSessionCheckpoints(sessionId)]).then(([t, c]) => {
      if (cancelled) return
      setTopics(t)
      setCheckpoints(c)
      setLoading(false)
    })
    return () => { cancelled = true }
  }, [open, sessionId])

  // Esc 关闭（与其它抽屉一致）；dock 形态不抢 Esc——右栏里按 Esc 去关整个面板是意外行为
  useEffect(() => {
    if (!open || variant === 'dock') return
    const onKey = (e: KeyboardEvent) => { if (e.key === 'Escape') onClose() }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [open, onClose, variant])

  if (!open) return null

  const toggleCp = (seq: number) => {
    if (expandedCp === seq) {
      setExpandedCp(null)
      return
    }
    setExpandedCp(seq)
    if (cpDetails[seq] !== undefined) return // 已加载（含失败）不重复拉
    setCpLoading(seq)
    void fetchCheckpointDetail(sessionId, seq).then((d) => {
      setCpDetails((prev) => ({ ...prev, [seq]: d }))
      setCpLoading((cur) => (cur === seq ? null : cur))
    })
  }

  const toggleTopicCp = (seq: number) => {
    setOpenTopics((prev) => ({ ...prev, [seq]: !prev[seq] }))
  }

  /** 定位到某段主题的第一轮用户消息（消息较早被折叠时提示先上滑加载）。 */
  const jumpToTurn = (t: SessionTopic) => {
    const msgs = useChatStore.getState().messages
    let count = 0
    for (const m of msgs) {
      if (m.role !== 'user') continue
      count++
      if (count !== t.startTurn) continue
      const el = document.querySelector(`[data-msg-id="${CSS.escape(m.id)}"]`)
      if (el) {
        el.scrollIntoView({ block: 'center', behavior: 'smooth' })
        setJumpHint('')
        // dock 形态下时间轴是常驻面板，定位后不收面板，方便连着看下一段
        if (variant === 'drawer') onClose()
      } else {
        setJumpHint(`第 ${t.startTurn} 轮消息较早、当前未加载——把消息列表上滑加载更早消息后再点定位`)
      }
      return
    }
    setJumpHint(`当前会话里找不到第 ${t.startTurn} 轮消息`)
  }

  const totalTurns = topics.reduce((sum, t) => sum + turnSpan(t), 0)
  // 换题次数 = 段数 - 1（0 段/1 段都是没换过题）
  const switches = Math.max(0, topics.length - 1)
  const groups = groupCheckpoints(topics, checkpoints)

  const renderCp = (cp: MemoryCheckpoint) => (
    <CheckpointItem
      key={cp.seq}
      cp={cp}
      expanded={expandedCp === cp.seq}
      loading={cpLoading === cp.seq}
      detail={cpDetails[cp.seq]}
      onToggle={() => toggleCp(cp.seq)}
    />
  )

  const content = loading ? (
    <p className="topic-drawer__hint">读取中…</p>
  ) : topics.length === 0 && checkpoints.length === 0 ? (
          <div className="topic-empty">
            <svg width="26" height="26" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.6" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
              <path d="M3 12h4l3-8 4 16 3-8h4" />
            </svg>
            <p className="topic-empty__title">这个会话还没有话题记录</p>
            <p className="topic-empty__desc">
              每聊完一轮，会自动判断这轮有没有换话题；换了话题才会在这里记一段。
            </p>
            <p className="topic-empty__desc">历史会话不回溯补记，再聊几轮就会出现时间轴。</p>
          </div>
        ) : topics.length === 0 ? (
          <>
            <Stats topics={0} switches={0} totalTurns={0} cpCount={checkpoints.length} />
            <div className="topic-drawer__body">
              <p className="topic-drawer__note">这个会话没有话题记录，以下是上下文压缩的归档：</p>
              <ul className="topic-cp-list topic-cp-list--standalone">
                {[...checkpoints].sort((a, b) => a.createdAt - b.createdAt).map(renderCp)}
              </ul>
            </div>
            <p className="topic-drawer__foot">
              话题从功能上线后的对话才记录；压缩归档来自上下文整理时的检查点。
            </p>
          </>
        ) : (
          <>
            <Stats topics={topics.length} switches={switches} totalTurns={totalTurns} cpCount={checkpoints.length} />
            <div className="topic-drawer__body">
              {jumpHint && <p className="topic-drawer__note topic-drawer__note--warn">{jumpHint}</p>}
              <ol className="topic-track">
                {topics.map((t, i) => {
                  const ratio = totalTurns > 0 ? (turnSpan(t) / totalTurns) * 100 : 0
                  const cps = groups[i] ?? []
                  const isCurrent = i === topics.length - 1
                  const cpOpen = !!openTopics[t.seq]
                  return (
                    <li key={t.seq} className="topic-node">
                      {/* 时间轴左列：圆点 + 连接线（伪元素画线，首尾自然截断） */}
                      <span className="topic-node__rail" aria-hidden>
                        <span className={`topic-node__dot${isCurrent ? ' topic-node__dot--current' : ''}`} />
                      </span>
                      <div className="topic-node__main">
                        <div className={`topic-node__card${isCurrent ? ' topic-node__card--current' : ''}`}>
                          <div className="topic-node__head">
                            <span className="topic-node__label" title={t.label}>{t.label}</span>
                            {isCurrent && <span className="topic-node__badge">当前</span>}
                            <span className="topic-node__time">{spanRange(t)}</span>
                          </div>
                          {/* 覆盖区间的相对长度：聊得久的主题条更长，一眼看出重心 */}
                          <div className="topic-node__bar" role="presentation">
                            <span className="topic-node__bar-fill" style={{ width: `${Math.max(ratio, 3)}%` }} />
                          </div>
                          <div className="topic-node__foot">
                            <span className="topic-node__range">{turnText(t)}</span>
                            {cps.length > 0 && (
                              <button
                                type="button"
                                className={`topic-node__cp-toggle${cpOpen ? ' topic-node__cp-toggle--open' : ''}`}
                                aria-expanded={cpOpen}
                                title={cpOpen ? '收起压缩记录' : '展开查看压缩记录'}
                                onClick={() => toggleTopicCp(t.seq)}
                              >
                                压缩 {cps.length} 次
                                <span className="topic-node__cp-chev" aria-hidden><Icon.Chevron /></span>
                              </button>
                            )}
                            <button
                              type="button"
                              className="topic-node__jump"
                              title={`跳到第 ${t.startTurn} 轮对话`}
                              onClick={() => jumpToTurn(t)}
                            >
                              定位
                            </button>
                          </div>
                          {cpOpen && cps.length > 0 && (
                            <ul className="topic-cp-list">
                              {cps.map(renderCp)}
                            </ul>
                          )}
                        </div>
                      </div>
                    </li>
                  )
                })}
              </ol>
            </div>
            <p className="topic-drawer__foot">
              话题由每轮结束后的自动判断得出；压缩归档来自上下文整理时的检查点，点开可看原文。
            </p>
          </>
        )

  // dock 形态：右栏已是容器，不再叠遮罩与标题栏（视图切换段已表明这是「话题」），也不做 dialog 语义
  if (variant === 'dock') {
    return <div className="topic-dock">{content}</div>
  }

  return (
    <div
      className="topic-backdrop"
      onMouseDown={(e) => { if (e.target === e.currentTarget) onClose() }}
    >
      <aside className="topic-drawer" role="dialog" aria-modal="true" aria-label="对话话题变化">
        <div className="topic-drawer__head">
          <span className="topic-drawer__title">对话话题变化</span>
          <button type="button" className="topic-drawer__close" onClick={onClose} aria-label="关闭">
            <Icon.X />
          </button>
        </div>
        {content}
      </aside>
    </div>
  )
}
