import { useEffect, useState } from 'react'
import { useChatStore } from '../../stores/chatStore'
import type { TodoItem } from '../../types'
import { Icon } from './Sidebar'
import './TodoCard.scss'

/** 时长格式化：s → `Xs`，分 → `Xm Ys`，时 → `Xh Ym`（PLAN-TASK-RAIL §3.4）。 */
const fmtDur = (ms: number): string => {
  const s = Math.max(0, Math.floor(ms / 1000))
  if (s < 60) return `${s}s`
  const m = Math.floor(s / 60)
  if (m < 60) return `${m}m ${s % 60}s`
  return `${Math.floor(m / 60)}h ${m % 60}m`
}

const nowMs = () => Date.now()

/** 单条任务行（PLAN-TASK-RAIL §4.3：三态 + 时间；key 用稳定 id 防 React 复用错节点）。
 *  行体用原生 button 承载交互：点击展开被省略号截断的全文（键盘 Enter/Space 与
 *  :focus-visible 免费获得），aria-expanded 对读屏声明展开态。 */
function TodoRow({ item, now }: { item: TodoItem; now: number }) {
  const [expanded, setExpanded] = useState(false)
  const isLegacy = !item.id
  let time: string | null = null
  if (!isLegacy) {
    if (item.status === 'in_progress') {
      time = item.startedAt ? `已进行 ${fmtDur(now - item.startedAt)}` : '—'
    } else if (item.status === 'completed') {
      time = item.startedAt && item.endedAt ? fmtDur(item.endedAt - item.startedAt) : '—'
    }
  }
  const removed = item.removedAt != null
  const state = removed ? 'removed' : item.status
  return (
    <li className="todo-card__item-wrap">
      <button
        type="button"
        className={`todo-card__item todo-card__item--${state}${expanded ? ' todo-card__item--expanded' : ''}`}
        onClick={() => setExpanded((v) => !v)}
        aria-expanded={expanded}
        title={item.content}
      >
        <span className="todo-card__state" aria-hidden>
          {removed ? <Icon.X /> : item.status === 'completed' ? <Icon.Check /> : item.status === 'in_progress' ? <Icon.HalfCircle /> : <Icon.Circle />}
        </span>
        {item.priority && !removed && (
          <span className={`todo-card__prio todo-card__prio--${item.priority}`}>
            {item.priority === 'high' ? '高' : item.priority === 'medium' ? '中' : '低'}
          </span>
        )}
        <span className="todo-card__content">{item.content}</span>
        {removed && <span className="todo-card__removed-tag">已移除</span>}
        {time && <span className="todo-card__time">{time}</span>}
      </button>
    </li>
  )
}

/**
 * 任务卡（PLAN-TASK-RAIL §4.2/§4.5）：TaskRail 的第一个入驻卡。
 *
 * <p>上区当前批（closedAt=null，三态 + in_progress 实时计时），下区已封批历史
 * （默认折叠、按 closedAt 倒序，行内只读含「已移除」标记）。
 * 零清单零渲染由 TaskRail 把关；卡内头部可收缩成紧凑条。
 */
export default function TodoCard() {
  const sessionId = useChatStore((s) => s.sessionId)
  const batches = useChatStore((s) => s.todosBySession[sessionId]) ?? []
  /** head 点击收起整卡（窄条态）；batch-meta 点击只收当前批 items——范围更小 */
  const [cardCollapsed, setCardCollapsed] = useState(true)
  /** head 点击只收当前批 items：批次概要与进度条保留，历史批各有独立开关 */
  const [itemsCollapsed, setItemsCollapsed] = useState(false)
  const [openBatches, setOpenBatches] = useState<Set<string>>(new Set())
  const [, setTick] = useState(0)

  const current = batches.find((b) => b.closedAt == null)
  const history = batches.filter((b) => b.closedAt != null)
  const hasActive = current?.items.some((t) => t.status === 'in_progress' && t.startedAt) ?? false

  // 切换会话视为「重新进入」：无论上个会话展开与否，新会话一律回到收缩态
  useEffect(() => {
    setCardCollapsed(true)
  }, [sessionId])

  // in_progress 实时计时：本地每秒跳动（以 SSE 到达时刻为基准，plan §3.4）
  useEffect(() => {
    if (!hasActive) return
    const t = setInterval(() => setTick((x) => x + 1), 1000)
    return () => clearInterval(t)
  }, [hasActive])

  if (batches.length === 0) return null

  const now = nowMs()
  const done = current ? current.items.filter((t) => t.status === 'completed').length : 0
  const total = current?.items.length ?? 0
  const activeElapsed = current?.items
    .filter((t) => t.status === 'in_progress' && t.startedAt)
    .reduce((max, t) => Math.max(max, now - (t.startedAt as number)), 0) ?? 0
  const batchNo = history.length + 1

  // 展开键：遗留批（batch_id NULL，后端合批后 batchId=null、closedAt=0）没有 batchId，
  // 须回退到 closedAt；否则点击处理里 batchId && … 短路，这一批永远点不开。
  const batchKey = (b: { batchId: string | null; closedAt?: number | null }) =>
    b.batchId ?? `legacy-${b.closedAt ?? 0}`

  const toggleBatch = (key: string) => {
    setOpenBatches((prev) => {
      const next = new Set(prev)
      if (next.has(key)) next.delete(key)
      else next.add(key)
      return next
    })
  }

  return (
    <section className={`todo-card${cardCollapsed ? ' todo-card--collapsed' : ''}`} aria-label="任务清单">
      <button
        type="button"
        className="todo-card__head"
        onClick={() => setCardCollapsed((v) => !v)}
        aria-expanded={!cardCollapsed}
      >
        <span className={`todo-card__head-icon${hasActive ? " todo-card__head-icon--loading" : ""}`} aria-hidden>
          {hasActive ? <Icon.Loader /> : <Icon.Check />}
        </span>
        <span className="todo-card__head-title">任务清单</span>
        {!cardCollapsed && total > 0 && (
          <span className="todo-card__head-count">{done}/{total}</span>
        )}
        <span className="todo-card__head-chevron" aria-hidden>{cardCollapsed ? <Icon.ChevronRight /> : <Icon.ChevronDown />}</span>
      </button>

      {!cardCollapsed && current && (
        <div className="todo-card__current">
          <button
            type="button"
            className="todo-card__batch-meta"
            onClick={() => setItemsCollapsed((v) => !v)}
            aria-expanded={!itemsCollapsed}
          >
            <span>{`第 ${batchNo} 批`}</span>
            <span>·</span>
            <span>{total > 0 && done === total ? `已完成 ${done}/${total}` : `${done}/${total}`}</span>
            {activeElapsed > 0 && (
              <>
                <span>·</span>
                <span>已进行 {fmtDur(activeElapsed)}</span>
              </>
            )}
            {/* 行尾进度条：完成度一眼可读，纯装饰（右侧文字已传达计数） */}
            {total > 0 && (
              <span
                className={`todo-card__progress${done === total ? ' todo-card__progress--done' : ''}`}
                aria-hidden="true"
              >
                <span className="todo-card__progress-fill" style={{ width: `${(done / total) * 100}%` }} />
              </span>
            )}
            <span className="todo-card__batch-chev" aria-hidden>{itemsCollapsed ? <Icon.ChevronRight /> : <Icon.ChevronDown />}</span>
          </button>
          {current.items.length > 0 && !itemsCollapsed && (
            <ul className="todo-card__list">
              {current.items.map((t, i) => (
                <TodoRow key={t.id ?? `idx-${i}-${t.content.slice(0, 24)}`} item={t} now={now} />
              ))}
            </ul>
          )}
        </div>
      )}

      {!cardCollapsed && history.length > 0 && (
        <div className="todo-card__history">
          {history.map((b, idx) => {
            const bNo = history.length - idx
            const key = batchKey(b)
            const open = openBatches.has(key)
            const bDone = b.items.filter((t) => t.status === 'completed').length
            return (
              <div key={key} className="todo-card__closed-batch">
                <button
                  type="button"
                  className="todo-card__closed-head"
                  onClick={() => toggleBatch(key)}
                  aria-expanded={open}
                >
                  <span>{`第 ${bNo} 批`}</span>
                  <span className="todo-card__closed-summary">{bDone}/{b.items.length}</span>
                  <span className="todo-card__closed-chev" aria-hidden>{open ? <Icon.ChevronDown /> : <Icon.ChevronRight />}</span>
                </button>
                {open && (
                  <ul className="todo-card__list todo-card__list--closed">
                    {b.items.map((t, i) => (
                      <TodoRow key={t.id ?? `idx-${i}-${t.content.slice(0, 24)}`} item={t} now={now} />
                    ))}
                  </ul>
                )}
              </div>
            )
          })}
        </div>
      )}
    </section>
  )
}
