import { useEffect, useState } from 'react'
import { fetchLastInterruptedTurn } from '../../api/client'
import type { InterruptedTurn } from '../../types'
import './InterruptedTurnBanner.scss';

/**
 * 会话中断横幅：上次回复因进程重启/崩溃被打断（服务端启动对账标记为 INTERRUPTED）时，
 * 在输入区上方提示并提供两种补救：「从断点继续」（默认主按钮，不重跑——透传回合 id，
 * 服务端按存档家族直派原链路并绕过意图重分类，走 resume-turn 事件通道）与
 * 「重新发送」（原消息从零重跑，进度无法判断时用，走 quick-send 与提示词模板同链路）。
 * 切换会话时重新查询；忽略/任一操作后本轮不再显示；会话忙（正在生成）时由父级隐藏。
 */
export default function InterruptedTurnBanner({ sessionId }: { sessionId: string }) {
  const [turn, setTurn] = useState<InterruptedTurn | null>(null)
  // 已处理（续跑/重发或忽略）的回合 id：同一回合本会话内不再打扰；换会话查询结果互不干扰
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

  const resume = () => {
    const goal = (turn.taskGoal || '').trim() || turn.userMessage.trim()
    if (!goal) return
    // 与服务端 RESUME_GOAL_MAX 同口径：超长目标截断（服务端还有一道权威钳制）
    const capped = goal.length > 2000 ? goal.slice(0, 2000) + '…' : goal
    window.dispatchEvent(
      new CustomEvent('resume-turn', { detail: { turnId: turn.id, message: `继续当前任务：${capped}` } }),
    )
    setDismissedId(turn.id)
  }

  const resend = () => {
    if (!turn.userMessage.trim()) return
    window.dispatchEvent(new CustomEvent('quick-send', { detail: turn.userMessage }))
    setDismissedId(turn.id)
  }

  // 只有存档了链路家族（chat/research）的回合才可断点续跑；老数据/媒体类回合只保留重发
  const resumable = turn.family === 'chat' || turn.family === 'research'

  return (
    <div className="interrupted-banner" role="status">
      <span className="interrupted-banner__dot" aria-hidden="true" />
      <span className="interrupted-banner__text">
        上次回复在{turn.rounds > 0 ? `第 ${turn.rounds} 轮` : '开始后不久'}被中断（应用重启所致）
      </span>
      {resumable && (
        <button
          type="button"
          className="interrupted-banner__action interrupted-banner__action--primary"
          onClick={resume}
        >
          从断点继续
        </button>
      )}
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
        data-tip="忽略"
      >
        ×
      </button>
    </div>
  )
}
