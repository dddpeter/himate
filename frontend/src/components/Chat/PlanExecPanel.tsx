import { useChatStore } from '../../stores/chatStore'
import './PlanExecPanel.scss'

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
  // 末条 assistant 消息在 selector 内派生：订阅面从 messages 整数组收窄为稳定标量——
  // 原 [...messages].reverse().find 每 delta 拷贝整个数组 O(n)，且 messages 每 delta 新引用
  // 让本组件每帧重渲染（plan 会话流式时输入框上方每帧 reconcile）。selector 每次状态
  // 变化都会跑（便宜），但返回值是原始类型（id / boolean），Object.is 稳定 → 仅回合收尾
  // （新 assistant 消息）时才真正渲染。两个 selector 分开：合并成一个会返回对象字面量，
  // 新引用每帧不等，优化被抵消。
  const planAssistantId = useChatStore((s) => {
    for (let i = s.messages.length - 1; i >= 0; i--) {
      const m = s.messages[i]
      if (m.role === 'assistant') return m.id
    }
    return null
  })
  const planEnded = useChatStore((s) => {
    for (let i = s.messages.length - 1; i >= 0; i--) {
      const m = s.messages[i]
      if (m.role === 'assistant') return !!m.content?.includes(PLAN_END_MARKER)
    }
    return false
  })
  const chatMode = useChatStore((s) => s.sessionChatModes[sessionId] || 'craft')
  const isProcessing = useChatStore((s) => s.isProcessing)
  const busy = useChatStore((s) => !!s.busySessions[sessionId])
  const planDismissed = useChatStore((s) => s.planDismissed[sessionId])
  const dismissPlan = useChatStore((s) => s.dismissPlan)
  const setSessionChatMode = useChatStore((s) => s.setSessionChatMode)

  const dismissed = planDismissed != null && planDismissed === planAssistantId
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
    if (planAssistantId) dismissPlan(sessionId, planAssistantId)
  }

  if (!show) return null

  return (
    <section className="plan-exec-panel" role="status" aria-label="计划执行确认">
      <div className="plan-exec-panel__card">
        <div className="plan-exec-panel__head">
          <span className="plan-exec-panel__badge">
            <svg width="12" height="12" viewBox="0 0 16 16" fill="none" aria-hidden="true">
              <path d="M8 1.5 13.5 3.6v4.1c0 3.4-2.3 5.9-5.5 6.8-3.2-.9-5.5-3.4-5.5-6.8V3.6L8 1.5Z" stroke="currentColor" strokeWidth="1.4" strokeLinejoin="round" />
              <path d="m5.7 7.9 1.6 1.6 3-3.2" stroke="currentColor" strokeWidth="1.4" strokeLinecap="round" strokeLinejoin="round" />
            </svg>
            计划已就绪
          </span>
          <span className="plan-exec-panel__mode">plan → craft</span>
        </div>
        <p className="plan-exec-panel__desc">计划已写好，可以开始执行了。执行时会切换到自由模式。</p>
        <div className="plan-exec-panel__footer">
          <button
            type="button"
            className="plan-exec-panel__btn plan-exec-panel__btn--later"
            onClick={onDismiss}
          >
            稍后（继续讨论）
          </button>
          {/* 主推进钮：主色 pill + 明确动作文字，一眼可认 */}
          <button
            type="button"
            className="plan-exec-panel__btn plan-exec-panel__btn--exec"
            onClick={onExec}
          >
            按计划执行
            <svg width="14" height="14" viewBox="0 0 24 24" fill="none" aria-hidden="true">
              <path d="M5 12h14m-6-6 6 6-6 6" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" strokeLinejoin="round" />
            </svg>
          </button>
        </div>
      </div>
    </section>
  )
}
