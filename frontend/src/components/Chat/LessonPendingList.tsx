import { useState } from 'react'
import type { LessonCandidate } from '../../types'
import { adoptLesson, discardLesson } from '../../api/client'
import { Icon } from './Sidebar'
import './LessonPendingList.scss'

/**
 * 待确认教训候选列表（PLAN-LESSON-CONFIRM-LITE 阶段 3 轻量闭环）。
 *
 * 数据流：拉取为主——会话加载时与回合结束后延迟补拉（蒸馏是收尾后异步跑的，
 * SSE 事件推不出去，见后端 StreamHub completeAll 时序）；本组件只负责渲染与动作。
 *
 * 定位与 CompactionBanner 同层（消息流顶部、不落消息体、无阻断）：默认折叠成
 * 一行轻提示，展开逐条列出标题+正文+置信度，「采纳 / 丢弃」即时生效。
 * 采纳后展示落盘去向（outcome），支持 scope 纠正（蒸馏误判落点时切
 * project/global 再采纳）。
 */
export function LessonPendingList({ candidates, onResolved }: {
  candidates: LessonCandidate[]
  onResolved: (id: number) => void
}) {
  const [expanded, setExpanded] = useState(false)
  const [busyId, setBusyId] = useState<number | null>(null)
  const [outcomes, setOutcomes] = useState<Record<number, string>>({})
  const [scopeOverride, setScopeOverride] = useState<Record<number, 'project' | 'global'>>({})

  if (candidates.length === 0) {
    return null
  }
  const resolvedCount = Object.keys(outcomes).length
  const pendingCount = candidates.length - resolvedCount

  const handleAdopt = async (c: LessonCandidate) => {
    if (busyId !== null) return
    setBusyId(c.id)
    const outcome = await adoptLesson(c.id, scopeOverride[c.id])
    setBusyId(null)
    if (outcome !== null) {
      setOutcomes((prev) => ({ ...prev, [c.id]: outcome }))
      onResolved(c.id)
    }
  }

  const handleDiscard = async (c: LessonCandidate) => {
    if (busyId !== null) return
    setBusyId(c.id)
    const ok = await discardLesson(c.id)
    setBusyId(null)
    if (ok) {
      onResolved(c.id)
    }
  }

  return (
    <div className="lesson-pending">
      <button
        type="button"
        className="lesson-pending__header"
        onClick={() => setExpanded((v) => !v)}
        data-tip="回合收尾后由观察记录蒸馏产出的候选教训；采纳才会写盘（模型无直接写权），丢弃不留痕"
      >
        <span className="lesson-pending__dot" aria-hidden />
        本回合提炼出 {pendingCount} 条候选教训——点此{expanded ? '收起' : '查看并确认'}
      </button>
      {expanded && (
        <div className="lesson-pending__list" role="list">
          {candidates.map((c) => (
            <div key={c.id} className="lesson-pending__item" role="listitem">
              <div className="lesson-pending__item-title">
                <span className="lesson-pending__scope" data-scope={c.scope}>
                  {c.scope === 'project' ? '项目' : '全局'}
                </span>
                {c.title}
                <span className="lesson-pending__confidence" data-tip="蒸馏置信度 0-1">
                  {(c.confidence * 100).toFixed(0)}%
                </span>
              </div>
              <div className="lesson-pending__item-body">{c.body}</div>
              {outcomes[c.id] ? (
                <div className="lesson-pending__item-outcome" data-tip="采纳已写盘的位置">
                  <Icon.CheckCircle /> {outcomes[c.id]}
                </div>
              ) : (
                <div className="lesson-pending__actions">
                  <button
                    type="button"
                    className="lesson-pending__btn lesson-pending__btn--adopt"
                    disabled={busyId === c.id}
                    onClick={() => handleAdopt(c)}
                  >
                    采纳
                  </button>
                  <button
                    type="button"
                    className="lesson-pending__btn lesson-pending__btn--discard"
                    disabled={busyId === c.id}
                    onClick={() => handleDiscard(c)}
                  >
                    丢弃
                  </button>
                  <button
                    type="button"
                    className="lesson-pending__btn lesson-pending__btn--rescope"
                    disabled={busyId === c.id}
                    data-tip="蒸馏误判落点时纠正：project=项目 docs/lessons，global=MEMORY.md"
                    onClick={() => setScopeOverride((prev) => ({
                      ...prev,
                      [c.id]: c.scope === 'project' ? 'global' : 'project',
                    }))}
                  >
                    改落 {(scopeOverride[c.id] ?? c.scope) === 'project' ? '全局' : '项目'}
                  </button>
                </div>
              )}
            </div>
          ))}
        </div>
      )}
    </div>
  )
}
