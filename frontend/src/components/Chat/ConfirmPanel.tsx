import { useEffect, useRef, useState } from 'react'
import { useChatStore } from '../../stores/chatStore'
import { fetchShellStatus, settleShellConfirm } from '../../api/client'
import type { ConfirmRequest } from '../../types'
import './ConfirmPanel.scss';

/**
 * 确认浮卡：常驻聊天输入框正上方（coworker ask-user 同款位置——卡片在滚动流里会被
 * 滚走看不见，2026-12-09 重设计）。危险命令/敏感文件写确认的唯一交互面：
 * 工具行只留「等待确认」徽标，折叠体里的 ConfirmBox 已删除。
 *
 * <p>多确认项（2026-12-16 翻页导航改版）：服务端可能同时挂多条（并行工具/多会话），
 * 卡头右侧 ‹ 1/N › 逐条切换 + X 拒绝当前（coworker ask-user 翻页导航同款），单卡逐条回执。
 *
 * <p>数据源双通道：①SSE confirm_required 即时入队（attachConfirm 同步挂工具行徽标）；
 * ②每 3 秒 + 窗口聚焦的服务端对账——SSE 是 fire-and-forget，断线/刷新/晚接入收不到，
 * 服务端待确认列表是唯一权威事实源（不在列表的立即出队，deadlineAt 以服务端为准）。
 * 回执后立即出队消失（个人代理口径 2026-12：不留「已允许/已拒绝」挂底）。
 */
export default function ConfirmPanel() {
  const sessionId = useChatStore((s) => s.sessionId)
  const queue = useChatStore((s) => s.sessionConfirms[sessionId]) ?? []
  const syncSessionConfirms = useChatStore((s) => s.syncSessionConfirms)
  const removeSessionConfirm = useChatStore((s) => s.removeSessionConfirm)
  const [selectedId, setSelectedId] = useState<string | null>(null)
  const [busyId, setBusyId] = useState<string | null>(null)
  const [now, setNow] = useState(Date.now())
  // 错误绑定到具体确认项：换项不带残留
  const [error, setError] = useState<{ id: string; text: string } | null>(null)
  // 已本地判死（超时）的确认项：出队前留 2 秒提示
  const expiredRef = useRef<Set<string>>(new Set())
  // 最近一次回执成功时刻：对账响应只接受发起晚于它的结果，
  // 拦截「回执前发出、回执后返回」的 stale 对账把已处理项重新塞回队列（关卡后重闪）
  const settledAtRef = useRef<number>(0)

  // 选中项跟随队列：当前项出队后自动落到剩余第一项
  const selected = queue.find((c) => c.confirmId === selectedId) ?? queue[0] ?? null

  // 服务端对账（3 秒 + 聚焦）：同步本会话全部待确认项——即时发现（SSE 丢失兜底）
  // 与即时收卡（服务端已无该项＝超时/他处回执/回合停止）都靠它
  useEffect(() => {
    if (!sessionId) return
    let stopped = false
    const reconcile = () => {
      const issuedAt = Date.now()
      void fetchShellStatus().then((s) => {
        if (stopped || !s || issuedAt < settledAtRef.current) return
        const items: ConfirmRequest[] = (s.pending ?? [])
          .filter((p) => p.sessionId === sessionId && p.state === 'pending')
          .map((p) => ({
            confirmId: p.id,
            description: p.description || p.command,
            command: p.command,
            kind: p.kind ?? 'shell',
            deadlineAt: p.deadlineAt && p.deadlineAt > 0 ? p.deadlineAt : undefined,
          }))
        syncSessionConfirms(sessionId, items)
      })
    }
    reconcile()
    const poll = setInterval(reconcile, 3000)
    window.addEventListener('focus', reconcile)
    return () => {
      stopped = true
      clearInterval(poll)
      window.removeEventListener('focus', reconcile)
    }
  }, [sessionId, syncSessionConfirms])

  // 倒计时秒刷（有确认项才开；deadline 未登记前不显示秒数）
  useEffect(() => {
    if (!selected) return
    const tick = setInterval(() => setNow(Date.now()), 1000)
    return () => clearInterval(tick)
  }, [selected?.confirmId])

  // 到点本地收卡：服务端超时自动拒绝与本地判定双保险，不留可点却必失败的按钮
  useEffect(() => {
    if (!selected?.deadlineAt) return
    if (now >= selected.deadlineAt && !expiredRef.current.has(selected.confirmId)) {
      expiredRef.current.add(selected.confirmId)
      const id = selected.confirmId
      setTimeout(() => removeSessionConfirm(sessionId, id), 2000)
    }
  }, [now, selected, sessionId, removeSessionConfirm])

  if (!selected) return null

  const index = queue.findIndex((c) => c.confirmId === selected.confirmId)
  const remain = selected.deadlineAt
    ? Math.max(0, Math.ceil((selected.deadlineAt - now) / 1000))
    : null
  const expired = remain === 0
  const busy = busyId === selected.confirmId
  const shownError = error?.id === selected.confirmId ? error.text : null

  const kindLabel = selected.kind === 'plan'
    ? '执行计划'
    : selected.kind === 'shell'
      ? (selected.description.startsWith('/') ? '写入文件' : '执行命令')
      : selected.description.startsWith('/') ? '写入文件' : '敏感操作'

  const settle = async (approve: boolean, allowRound = false) => {
    setBusyId(selected.confirmId)
    setError(null)
    const res = await settleShellConfirm(selected.confirmId, approve, allowRound)
    setBusyId(null)
    if (!res.ok) {
      // 确认项多半已超时自动拒绝/被别处回执：短暂提示后收卡
      setError({ id: selected.confirmId, text: res.error ?? '回执失败' })
      const id = selected.confirmId
      setTimeout(() => removeSessionConfirm(sessionId, id), 2500)
      return
    }
    // 回执成功：立即出卡并打时间戳（拦后续 stale 对账），结果由后续工具轨迹呈现；
    // 「本轮全部放行」= 本会话队列整体出队，已挂起的其他确认项也由服务端一并放行
    settledAtRef.current = Date.now()
    const clearedIds = allowRound ? queue.map((c) => c.confirmId) : [selected.confirmId]
    syncSessionConfirms(sessionId, allowRound ? [] : queue.filter((c) => c.confirmId !== selected.confirmId))
    // 同步把工具行 confirm 置 settled，徽标从「等待确认」回到「执行中」
    const { messages, updateToolCall } = useChatStore.getState()
    for (const m of messages) {
      for (const t of m.toolCalls ?? []) {
        if (t.confirm?.confirmId && clearedIds.includes(t.confirm.confirmId)) {
          updateToolCall(m.id, t.id, { confirm: { ...t.confirm, settled: true } }, sessionId)
        }
      }
    }
  }

  return (
    <section className="confirm-panel" role="alertdialog" aria-label="确认敏感操作">
      <div className="confirm-panel__card">
        <div className="confirm-panel__head">
          <span className="confirm-panel__badge">
            <svg width="12" height="12" viewBox="0 0 16 16" fill="none" aria-hidden="true">
              <path d="M8 1.5 13.5 3.6v4.1c0 3.4-2.3 5.9-5.5 6.8-3.2-.9-5.5-3.4-5.5-6.8V3.6L8 1.5Z" stroke="currentColor" strokeWidth="1.4" strokeLinejoin="round" />
              <path d="m5.7 7.9 1.6 1.6 3-3.2" stroke="currentColor" strokeWidth="1.4" strokeLinecap="round" strokeLinejoin="round" />
            </svg>
            需要确认
          </span>
          <span className="confirm-panel__kind">{kindLabel}</span>
          {/* 翻页导航（coworker ask-user 同款）：‹ 1/N › 逐条切换，X = 拒绝当前项 */}
          <nav className="confirm-panel__pager" aria-label="待确认操作翻页">
            <button
              type="button"
              className="confirm-panel__pager-btn"
              aria-label="上一条"
              disabled={index === 0 || busy}
              onClick={() => {
                setSelectedId(queue[index - 1].confirmId)
                setError(null)
              }}
            >
              <svg width="14" height="14" viewBox="0 0 24 24" fill="none" aria-hidden="true">
                <path d="m15 18-6-6 6-6" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" />
              </svg>
            </button>
            <span className="confirm-panel__pager-count">{index + 1}/{queue.length}</span>
            <button
              type="button"
              className="confirm-panel__pager-btn"
              aria-label="下一条"
              disabled={index === queue.length - 1 || busy}
              onClick={() => {
                setSelectedId(queue[index + 1].confirmId)
                setError(null)
              }}
            >
              <svg width="14" height="14" viewBox="0 0 24 24" fill="none" aria-hidden="true">
                <path d="m9 18 6-6-6-6" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" />
              </svg>
            </button>
            <button
              type="button"
              className="confirm-panel__pager-btn confirm-panel__pager-btn--deny"
              aria-label="拒绝当前"
              disabled={busy || expired}
              onClick={() => settle(false)}
            >
              <svg width="14" height="14" viewBox="0 0 24 24" fill="none" aria-hidden="true">
                <path d="M18 6 6 18M6 6l12 12" stroke="currentColor" strokeWidth="2" strokeLinecap="round" />
              </svg>
            </button>
          </nav>
        </div>
        <code className="confirm-panel__target">{selected.command ?? selected.description}</code>
        <div className="confirm-panel__footer">
          <span className="confirm-panel__timeout">
            {expired
              ? '已超时自动拒绝，该操作未执行'
              : remain != null
                ? `剩余 ${remain} 秒，超时自动拒绝`
                : '超时自动拒绝'}
          </span>
          <div className="confirm-panel__actions">
            <button
              type="button"
              className="confirm-panel__btn confirm-panel__btn--deny"
              disabled={busy || expired}
              onClick={() => settle(false)}
            >
              拒绝
            </button>
            <button
              type="button"
              className="confirm-panel__btn confirm-panel__btn--allow"
              disabled={busy || expired}
              onClick={() => settle(true)}
            >
              {busy ? '提交中…' : '允许'}
            </button>
            <button
              type="button"
              className="confirm-panel__btn confirm-panel__btn--allow-all"
              disabled={busy || expired}
              title="本回合内该会话的所有确认请求不再弹卡，直接放行（新回合恢复弹卡）"
              onClick={() => settle(true, true)}
            >
              本轮全部放行
            </button>
          </div>
        </div>
        {shownError && <div className="confirm-panel__error">{shownError}</div>}
      </div>
    </section>
  )
}
