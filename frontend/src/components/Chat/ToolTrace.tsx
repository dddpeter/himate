import { useState } from 'react'
import { useChatStore } from '../../stores/chatStore'
import { settleShellConfirm } from '../../api/client'
import type { ToolCall } from '../../types'
import './ToolTrace.css'

/** 单条待确认操作：说明 + 允许/拒绝。回执后按钮变灰，等服务端继续。 */
function ConfirmBox({ messageId, toolId, confirm }: {
  messageId: string
  toolId: string
  confirm: NonNullable<ToolCall['confirm']>
}) {
  const sessionId = useChatStore((s) => s.sessionId)
  const updateToolCall = useChatStore((s) => s.updateToolCall)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const disabled = busy || confirm.settled

  const settle = async (approve: boolean) => {
    setBusy(true)
    setError(null)
    const res = await settleShellConfirm(confirm.confirmId, approve)
    setBusy(false)
    if (!res.ok) {
      // 多半是超时/已被别处回执：提示一下，工具那边会自己收尾
      setError(res.error ?? '回执失败')
      return
    }
    updateToolCall(messageId, toolId, { confirm: { ...confirm, settled: true } }, sessionId)
  }

  return (
    <div className="tool-trace__confirm" role="alertdialog" aria-label="确认敏感操作">
      <div className="tool-trace__confirm-text">
        <span className="tool-trace__confirm-badge">需要确认</span>
        {/* 服务端的 description 已带动词（如「修改敏感文件：xxx」），这里不再重复造句 */}
        <code className="tool-trace__confirm-target">{confirm.description}</code>
      </div>
      <div className="tool-trace__confirm-actions">
        <button
          type="button"
          className="tool-trace__btn tool-trace__btn--allow"
          disabled={disabled}
          onClick={() => settle(true)}
        >
          {busy ? '提交中…' : confirm.settled ? '已允许' : '允许'}
        </button>
        <button
          type="button"
          className="tool-trace__btn tool-trace__btn--deny"
          disabled={disabled}
          onClick={() => settle(false)}
        >
          {confirm.settled ? '已拒绝' : '拒绝'}
        </button>
      </div>
      {error && <div className="tool-trace__confirm-error">{error}</div>}
    </div>
  )
}

export default function ToolTrace({ messageId, toolCalls }: { messageId: string; toolCalls: ToolCall[] }) {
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
                  {tc.status === 'running'
                    ? (tc.confirm ? '等待确认' : '执行中')
                    : tc.status === 'completed' ? '完成' : '错误'}
                </span>
              </div>
              {tc.input && (
                <pre className="tool-trace__io tool-trace__io--in">{tc.input}</pre>
              )}
              {tc.confirm && tc.status === 'running' && (
                <ConfirmBox messageId={messageId} toolId={tc.id} confirm={tc.confirm} />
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
