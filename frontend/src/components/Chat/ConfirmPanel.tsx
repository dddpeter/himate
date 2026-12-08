import { useEffect, useRef, useState } from 'react'
import { useChatStore } from '../../stores/chatStore'
import { fetchShellStatus, settleShellConfirm } from '../../api/client'
import type { ConfirmRequest } from '../../types'
import './TurnProcess.css'

/**
 * 会话级确认面板：待确认操作独立于思考块常驻消息列表底部（参考 hqins-coworker 的
 * AskUserPanel 模式）。此前 ConfirmBox 只在工具行折叠体内渲染，不点开思考块就看不到
 * 确认按钮，服务端超时（默认 5 分钟）自动拒绝（2026-12-08 事故）。回执后由 attachConfirm 的 settled
 * 态驱动消失。
 */
const CONFIRM_TIMEOUT_MS = 120_000

export default function ConfirmPanel() {
  const sessionId = useChatStore((s) => s.sessionId)
  const messages = useChatStore((s) => s.messages)
  const updateToolCall = useChatStore((s) => s.updateToolCall)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  // 错误/倒计时绑定到具体确认项：换新确认项时不会被上一次的残留带进来
  const errorForRef = useRef<string | null>(null)
  // 服务端确认项 120s 超时自动拒绝，这里同步倒计时：到点收卡并提示，不留可点但已失效的按钮
  const timeoutAtRef = useRef(0)
  const [remain, setRemain] = useState(0)
  const pendingRef = useRef<{ messageId: string; toolId: string; confirm: ConfirmRequest } | null>(null)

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
  // 定时器回调里取最新定位
  pendingRef.current = pending
  const pendingId = pending?.confirm.confirmId ?? null
  useEffect(() => {
    if (!pendingId) return
    timeoutAtRef.current = Date.now() + CONFIRM_TIMEOUT_MS
    setError(null)
    errorForRef.current = null
    const expire = (msg: string) => {
      setError(msg)
      errorForRef.current = pendingId
      const cur = pendingRef.current
      if (!cur) return
      setTimeout(() => {
        updateToolCall(cur.messageId, cur.toolId, { confirm: { ...cur.confirm, settled: true } }, sessionId)
      }, 2000)
    }
    // 倒计时：以服务端截止时刻为准（确认项可能弹得很晚，不能从弹出来才开始算）
    let stopped = false
    const tick = setInterval(() => {
      const left = timeoutAtRef.current - Date.now()
      setRemain(Math.max(0, Math.ceil(left / 1000)))
      if (left <= 0) {
        clearInterval(tick)
        expire('确认已超时自动拒绝，该操作未执行')
      }
    }, 1000)
    // 与服务端对账（每 3 秒 + 窗口聚焦）：①校正截止时刻 ②服务端已无该项（超时/他处回执/回合被停）
    // 立即收卡，不留可点却必失败的按钮。聚焦触发是因为打开/切换窗口后 SSE 断档，卡片可能来得晚
    const reconcile = () => {
      void fetchShellStatus().then((s) => {
        if (stopped || !s) return
        const item = s.pending.find((p) => p.id === pendingId)
        if (!item) {
          clearInterval(tick)
          expire('确认项已结束（超时或被取消），该操作未执行')
          return
        }
        if (item.deadlineAt && item.deadlineAt > 0) timeoutAtRef.current = item.deadlineAt
      })
    }
    reconcile()
    const poll = setInterval(reconcile, 3000)
    window.addEventListener('focus', reconcile)
    return () => {
      stopped = true
      clearInterval(tick)
      clearInterval(poll)
      window.removeEventListener('focus', reconcile)
    }
    // pendingId 变化（新确认项）才重置倒计时；同一项内 messages 变动不应重启
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [pendingId])
  if (!pending) return null
  // 上一次确认项的残留错误不带进新面板
  const shownError = errorForRef.current === pendingId ? error : null

  const settle = async (approve: boolean) => {
    setBusy(true)
    setError(null)
    const res = await settleShellConfirm(pending!.confirm.confirmId, approve)
    setBusy(false)
    if (!res.ok) {
      // 确认项多半已超时自动拒绝/被别处回执：同样收掉面板，错误短暂提示后消失
      setError(res.error ?? '回执失败')
      errorForRef.current = pending?.confirm.confirmId ?? null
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
        <span className="turn-process__confirm-timeout">
          {remain > 0 ? `剩余 ${remain} 秒，超时自动拒绝` : '等待服务端确认项信息…'}
        </span>
      </div>
      {shownError && <div className="turn-process__confirm-error">{shownError}</div>}
    </div>
  )
}
