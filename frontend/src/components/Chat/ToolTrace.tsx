import { useState } from 'react'
import type { ToolCall } from '../../types'
import './ToolTrace.css'

/** 工具调用过程展示（可折叠）。 */
export default function ToolTrace({ toolCalls }: { toolCalls: ToolCall[] }) {
  const [open, setOpen] = useState(true)

  return (
    <div className="tool-trace">
      <button
        type="button"
        className="tool-trace__header"
        onClick={() => setOpen((v) => !v)}
      >
        <span className="tool-trace__icon">
          <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
            <path d="M12 4a4 4 0 0 0-4 4 4 4 0 0 0-2 7 4 4 0 0 0 3 5h6a4 4 0 0 0 3-5 4 4 0 0 0-2-7 4 4 0 0 0-4-4z" />
            <path d="M9 14h.01M15 14h.01M10 17.5h4" />
          </svg>
        </span>
        <span>思考过程 ({toolCalls.length})</span>
        <span className={`tool-trace__arrow ${open ? 'open' : ''}`}>▾</span>
      </button>

      {open && (
        <ol className="tool-trace__list">
          {toolCalls.map((tc, idx) => (
            <li key={tc.id} className="tool-trace__item">
              <div className="tool-trace__item-head">
                <span className="tool-trace__step">{idx + 1}</span>
                <code className="tool-trace__name">{tc.name}</code>
                <span className={`tool-trace__status tool-trace__status--${tc.status}`}>
                  {tc.status === 'running' ? '执行中' : tc.status === 'completed' ? '完成' : '错误'}
                </span>
              </div>
              {tc.input && (
                <pre className="tool-trace__io tool-trace__io--in">{tc.input}</pre>
              )}
              {tc.output && (
                <pre className="tool-trace__io tool-trace__io--out">{tc.output}</pre>
              )}
            </li>
          ))}
        </ol>
      )}
    </div>
  )
}
