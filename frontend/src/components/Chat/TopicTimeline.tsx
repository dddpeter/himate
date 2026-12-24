import { useEffect, useState } from 'react'
import { fetchSessionTopics } from '../../api/client'
import type { SessionTopic } from '../../types'
import { Icon } from './Sidebar'
import './TopicTimeline.scss'

/** 时间轴宽度占比的计算口径：按每段覆盖的回合数（没有回退到 1，避免除零）。 */
function turnSpan(t: SessionTopic): number {
  return Math.max(1, (t.endTurn ?? t.startTurn) - t.startTurn + 1)
}

/** 相对时长的可读文本（时间轴次要信息，不追求精确）。 */
function spanText(t: SessionTopic): string {
  const turns = turnSpan(t)
  return turns === 1 ? '1 轮' : `${turns} 轮`
}

/** 抽屉：会话主题变化时间轴（PLAN-TOPIC-TIMELINE）。
 *
 * <p>数据只来自本轮之后的新记录——历史会话没有轨迹时展示空态说明，不回填。
 * 每段主题的宽度按覆盖轮数分配，让「一个主题聊了很久」在视觉上真的更长。
 */
export default function TopicTimeline({ open, sessionId, onClose }: {
  open: boolean
  sessionId: string
  onClose: () => void
}) {
  const [topics, setTopics] = useState<SessionTopic[]>([])
  const [loading, setLoading] = useState(false)

  // 打开时拉一次：轨迹随对话进展变化，重新打开即刷新（不开着轮询——它是回看视图）
  useEffect(() => {
    if (!open || !sessionId) return
    let cancelled = false
    setLoading(true)
    void fetchSessionTopics(sessionId).then((list) => {
      if (cancelled) return
      setTopics(list)
      setLoading(false)
    })
    return () => { cancelled = true }
  }, [open, sessionId])

  // Esc 关闭（与其它抽屉一致）
  useEffect(() => {
    if (!open) return
    const onKey = (e: KeyboardEvent) => { if (e.key === 'Escape') onClose() }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [open, onClose])

  if (!open) return null

  const totalTurns = topics.reduce((sum, t) => sum + turnSpan(t), 0)
  // 换题次数 = 段数 - 1（0 段/1 段都是没换过题）
  const switches = Math.max(0, topics.length - 1)

  return (
    <div
      className="topic-backdrop"
      onMouseDown={(e) => { if (e.target === e.currentTarget) onClose() }}
    >
      <aside className="topic-drawer" role="dialog" aria-modal="true" aria-label="对话主题变化">
        <div className="topic-drawer__head">
          <span className="topic-drawer__title">对话主题变化</span>
          <button type="button" className="topic-drawer__close" onClick={onClose} aria-label="关闭">
            <Icon.X />
          </button>
        </div>

        {loading ? (
          <p className="topic-drawer__hint">读取中…</p>
        ) : topics.length === 0 ? (
          <div className="topic-empty">
            <svg width="26" height="26" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.6" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
              <path d="M3 12h4l3-8 4 16 3-8h4" />
            </svg>
            <p className="topic-empty__title">这个会话还没有主题轨迹</p>
            <p className="topic-empty__desc">
              主题轨迹从本轮起开始记录：每轮结束判定是否换题，换题才落一个节点。
              历史会话不补数据——回填要对每轮重跑模型，成本与对话长度成正比。
            </p>
            <p className="topic-empty__desc">再聊几轮，这里就会出现主题变化的时间轴。</p>
          </div>
        ) : (
          <>
            <p className="topic-drawer__hint">
              共 {topics.length} 段主题 · 换题 {switches} 次 · 覆盖 {totalTurns} 轮对话
            </p>
            <div className="topic-drawer__body">
              <ol className="topic-track">
                {topics.map((t) => {
                  const ratio = totalTurns > 0 ? (turnSpan(t) / totalTurns) * 100 : 0
                  return (
                    <li key={t.seq} className="topic-node">
                      {/* 时间轴左列：圆点 + 连接线（伪元素画线，最后一项不画） */}
                      <span className="topic-node__rail" aria-hidden>
                        <span className="topic-node__dot" />
                      </span>
                      <div className="topic-node__main">
                        <div className="topic-node__head">
                          <span className="topic-node__label" title={t.label}>{t.label}</span>
                          <span className="topic-node__meta">{spanText(t)}</span>
                        </div>
                        {/* 覆盖区间的相对长度：聊得久的主题条更长，一眼看出重心 */}
                        <div className="topic-node__bar" role="presentation">
                          <span className="topic-node__bar-fill" style={{ width: `${Math.max(ratio, 3)}%` }} />
                        </div>
                        <span className="topic-node__range">
                          第 {t.startTurn}
                          {t.endTurn !== t.startTurn ? `–${t.endTurn}` : ''} 轮
                        </span>
                      </div>
                    </li>
                  )
                })}
              </ol>
            </div>
            <p className="topic-drawer__foot">
              判定基于每轮收尾的一次轻量调用；记录失败时该轮跳过，不影响对话。
            </p>
          </>
        )}
      </aside>
    </div>
  )
}
