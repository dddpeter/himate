import { useState } from 'react'
import { useChatStore } from '../../stores/chatStore'
import { settleShellConfirm } from '../../api/client'
import type { ConfirmRequest } from '../../types'
import './TurnProcess.css'

/**
 * 会话级确认面板：待确认操作独立于思考块常驻消息列表底部（参考 hqins-coworker 的
 * AskUserPanel 模式）。此前 ConfirmBox 只在工具行折叠体内渲染，不点开思考块就看不到
 * 确认按钮，120 秒超时自动拒绝（2026-12-08 事故）。回执后由 attachConfirm 的 settled
 * 态驱动消失。
 */
export default function ConfirmPanel() {
  const sessionId = useChatStore((s) => s.sessionId)
  const messages = useChatStore((s) => s.messages)
  const updateToolCall = useChatStore((s) => s.updateToolCall)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)

  // 从后往前找最后一条带未决确认的消息（与 attachConfirm 的定位逻辑一致）
  let pending: { messageId: string; toolId: string; confirm: ConfirmRequest } | null = null
  for (let i = messages.length - 1; i >= 0 && !pending; i--) {
    const calls = messages[i].toolCalls ?? []
    for (let j = calls.length - 1; j >= 0; j--) {
      const confirm = calls[j].confirm
      if (confirm && confirm.settled !== true) {
        pending = { messageId: messages[i].id, toolId: calls[j].id, confirm }
        break
      }
    }
  }
  if (!pending) return null

  const settle = async (approve: boolean) => {
    setBusy(true)
    setError(null)
    const res = await settleShellConfirm(pending!.confirm.confirmId, approve)
    setBusy(false)
    if (!res.ok) {
      // 确认项多半已超时自动拒绝/被别处回执：同样收掉面板，错误短暂提示后消失
      setError(res.error ?? '回执失败')
      setTimeout(() => {
        updateToolCall(
          pending!.messageId,
          pending!.toolId,
          { confirm: { ...pending!.confirm, settled: true } },
          sessionId,
        )
      }, 2500)
      return
    }
    updateToolCall(
      pending!.messageId,
      pending!.toolId,
      { confirm: { ...pending!.confirm, settled: true } },
      sessionId,
    )
  }

  return (
    <div className="turn-process__confirm turn-process__confirm--panel" role="alertdialog" aria-label="确认敏感操作">
      <div className="turn-process__confirm-head">
        <span className="turn-process__confirm-badge">
          <svg width="12" height="12" viewBox="0 0 16 16" fill="none" aria-hidden="true">
            <path d="M8 1.5 13.5 3.6v4.1c0 3.4-2.3 5.9-5.5 6.8-3.2-.9-5.5-3.4-5.5-6.8V3.6L8 1.5Z" stroke="currentColor" strokeWidth="1.4" strokeLinejoin="round" />
            <path d="m5.7 7.9 1.6 1.6 3-3.2" stroke="currentColor" strokeWidth="1.4" strokeLinecap="round" strokeLinejoin="round" />
          </svg>
          需要确认
        </span>
        <span className="turn-process__confirm-kind">{pending.confirm.description.startsWith('/') ? '写入文件' : '执行命令'}</span>
      </div>
      <code className="turn-process__confirm-target">{pending.confirm.description}</code>
      <div className="turn-process__confirm-actions">
        <button type="button" className="turn-process__btn turn-process__btn--allow" disabled={busy} onClick={() => settle(true)}>
          {busy ? '提交中…' : '允许'}
        </button>
        <button type="button" className="turn-process__btn turn-process__btn--deny" disabled={busy} onClick={() => settle(false)}>
          拒绝
        </button>
        <span className="turn-process__confirm-timeout">无操作 2 分钟后将自动拒绝</span>
      </div>
      {error && <div className="turn-process__confirm-error">{error}</div>}
    </div>
  )
}
