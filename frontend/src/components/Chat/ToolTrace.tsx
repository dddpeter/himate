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
        <span className="tool-trace__icon">🔧</span>
        <span>工具调用 ({toolCalls.length})</span>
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
                <pre className="tool-trace__io tool-trace__io--in">入参: {tc.input}</pre>
              )}
              {tc.output && (
                <pre className="tool-trace__io tool-trace__io--out">结果: {tc.output}</pre>
              )}
            </li>
          ))}
        </ol>
      )}
    </div>
  )
}
