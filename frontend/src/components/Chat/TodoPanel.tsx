import { useState } from 'react'
import { useChatStore } from '../../stores/chatStore'
import type { TodoItem } from '../../types'

/** 折叠态摘要条：进行中 >1 时补总数，否则显示当前进行中的条目内容（截断）。 */
const summarizeActive = (items: TodoItem[]): string => {
  const active = items.filter((t) => t.status === 'in_progress')
  if (active.length === 0) return ''
  return active.length > 1 ? `共 ${items.length} 项` : active[0].content
}

/**
 * 会话任务清单面板（PLAN-TODO-VISUALIZATION）：todo_write 全量快照的可视化。
 *
 * <p>零清单零渲染（与后端「空清单零注入」口径一致）；有清单时常驻输入框上方
 * （与 ConfirmPanel / PlanExecPanel 同位约定，消息流滚动不影响可见性）。
 *
 * <p>折叠态显示进度摘要（进行中优先、全完成显示完成度）；点摘要条展开完整列表。
 * 三态视觉：pending 空心圆灰 / in_progress 呼吸点+加粗 / completed ✓+删除线灰。
 * 空清单或无条目的会话不渲染任何 DOM（零噪音）。
 */
export default function TodoPanel() {
  const sessionId = useChatStore((s) => s.sessionId)
  const todos = useChatStore((s) => s.todosBySession[sessionId])
  const [expanded, setExpanded] = useState(false)

  if (!todos || todos.length === 0) return null

  const done = todos.filter((t) => t.status === 'completed').length
  const allDone = done === todos.length

  return (
    <section className={`todo-panel${expanded ? ' todo-panel--expanded' : ''}`} aria-label="任务清单">
      <button
        type="button"
        className="todo-panel__summary"
        onClick={() => setExpanded((v) => !v)}
        aria-expanded={expanded}
      >
        <span className="todo-panel__icon" aria-hidden>✓</span>
        <span className="todo-panel__label">
          {allDone ? `已完成 ${done}/${todos.length}` : summarizeActive(todos) || `${todos.length} 项任务`}
        </span>
        <span className="todo-panel__count">{done}/{todos.length}</span>
        <span className="todo-panel__chevron" aria-hidden>{expanded ? '▾' : '▸'}</span>
      </button>
      {expanded && (
        <ul className="todo-panel__list">
          {todos.map((t, i) => (
            <li
              key={`${i}-${t.content.slice(0, 24)}`}
              className={`todo-panel__item todo-panel__item--${t.status}`}
            >
              <span className="todo-panel__state" aria-hidden>
                {t.status === 'completed' ? '✓' : t.status === 'in_progress' ? '◐' : '○'}
              </span>
              <span className="todo-panel__content" title={t.content}>{t.content}</span>
              {t.priority && t.priority !== 'medium' && (
                <span className={`todo-panel__prio todo-panel__prio--${t.priority}`}>
                  {t.priority === 'high' ? '高' : '低'}
                </span>
              )}
            </li>
          ))}
        </ul>
      )}
    </section>
  )
}
