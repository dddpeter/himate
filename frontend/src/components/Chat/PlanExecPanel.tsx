import { useChatStore } from '../../stores/chatStore'

/** 后端 plan 模式 system 提示约定的收尾标记（AssistantRegistry PLAN 注入段落）。 */
const PLAN_END_MARKER = '计划结束'

/**
 * plan 模式执行确认卡（PLAN-MODE-EXEC）：plan 回合结束（最后一条助手消息含「计划结束」标记）
 * 且会话空闲时，在输入框上方询问「是否按计划执行」。点「执行」→ 派发 plan-exec 事件，
 * 由 InputArea（streamChat 唯一持有方）切 craft 并发送执行指令；点「稍后」→ 按消息 id 忽略。
 *
 * <p>与 ConfirmPanel 同位约定：常驻输入框正上方、消息流滚动不影响可见性；视觉沿用确认浮卡
 * 令牌化样式（.plan-exec-panel 独立前缀）。纯本地判定（消息文本 + 会话模式 + busy），无服务端状态。
 */
export default function PlanExecPanel() {
  const sessionId = useChatStore((s) => s.sessionId)
  const messages = useChatStore((s) => s.messages)
  const chatMode = useChatStore((s) => s.sessionChatModes[sessionId] || 'craft')
  const isProcessing = useChatStore((s) => s.isProcessing)
  const busy = useChatStore((s) => !!s.busySessions[sessionId])
  const planDismissed = useChatStore((s) => s.planDismissed[sessionId])
  const dismissPlan = useChatStore((s) => s.dismissPlan)
  const setSessionChatMode = useChatStore((s) => s.setSessionChatMode)

  const lastAssistant = [...messages].reverse().find((m) => m.role === 'assistant')
  const planEnded = !!lastAssistant?.content?.includes(PLAN_END_MARKER)
  const dismissed = planDismissed != null && planDismissed === lastAssistant?.id
  const show = chatMode === 'plan'
    && !isProcessing
    && !busy
    && planEnded
    && !dismissed

  const onExec = () => {
    // 先切 craft（本地选择 + putConfig 写回粘滞），再派发执行事件——InputArea 消费时模式已就位
    setSessionChatMode(sessionId, 'craft')
    window.dispatchEvent(new CustomEvent('plan-exec', { detail: { sessionId } }))
  }

  const onDismiss = () => {
    if (lastAssistant) dismissPlan(sessionId, lastAssistant.id)
  }

  if (!show) return null

  return (
    <section className="plan-exec-panel" role="status" aria-label="计划执行确认">
      <div className="plan-exec-panel__card">
        <div className="plan-exec-panel__head">
          <span className="plan-exec-panel__badge" aria-hidden>📋</span>
          <span className="plan-exec-panel__title">计划已就绪</span>
          <span className="plan-exec-panel__mode">plan → craft</span>
        </div>
        <p className="plan-exec-panel__desc">助手已给出执行计划。是否切换到自由执行（craft）并按计划动手？</p>
        <div className="plan-exec-panel__actions">
          <button
            type="button"
            className="plan-exec-panel__btn plan-exec-panel__btn--exec"
            onClick={onExec}
          >
            执行计划
          </button>
          <button
            type="button"
            className="plan-exec-panel__btn"
            onClick={onDismiss}
          >
            稍后（继续讨论）
          </button>
        </div>
      </div>
    </section>
  )
}
