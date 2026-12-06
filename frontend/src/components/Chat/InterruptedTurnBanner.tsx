import { useEffect, useState } from 'react'
import { fetchLastInterruptedTurn } from '../../api/client'
import type { InterruptedTurn } from '../../types'
import './InterruptedTurnBanner.css'

/**
 * 会话中断横幅：上次回复因进程重启/崩溃被打断（服务端启动对账标记为 INTERRUPTED）时，
 * 在输入区上方提示并提供一键重发（走 quick-send 事件通道，与提示词模板同一条发送链路）。
 * 切换会话时重新查询；忽略/重发后本轮不再显示；会话忙（正在生成）时由父级隐藏。
 */
export default function InterruptedTurnBanner({ sessionId }: { sessionId: string }) {
  const [turn, setTurn] = useState<InterruptedTurn | null>(null)
  // 已处理（重发或忽略）的回合 id：同一回合本会话内不再打扰；换会话查询结果互不干扰
  const [dismissedId, setDismissedId] = useState<string | null>(null)

  useEffect(() => {
    let alive = true
    setTurn(null)
    void fetchLastInterruptedTurn(sessionId).then((t) => {
      if (alive) setTurn(t)
    })
    return () => {
      alive = false
    }
  }, [sessionId])

  if (!turn || dismissedId === turn.id) return null

  const resend = () => {
    if (!turn.userMessage.trim()) return
    window.dispatchEvent(new CustomEvent('quick-send', { detail: turn.userMessage }))
    setDismissedId(turn.id)
  }

  return (
    <div className="interrupted-banner" role="status">
      <span className="interrupted-banner__dot" aria-hidden="true" />
      <span className="interrupted-banner__text">
        上次回复在{turn.rounds > 0 ? `第 ${turn.rounds} 轮` : '开始后不久'}被中断（应用重启所致）
      </span>
      {turn.userMessage.trim() && (
        <button type="button" className="interrupted-banner__action" onClick={resend}>
          重新发送
        </button>
      )}
      <button
        type="button"
        className="interrupted-banner__dismiss"
        onClick={() => setDismissedId(turn.id)}
        aria-label="忽略"
        title="忽略"
      >
        ✕
      </button>
    </div>
  )
}
