import { useEffect, useRef } from 'react'
import { useChatStore } from '../../stores/chatStore'
import MessageItem from './MessageItem'
import { Icon } from './Sidebar'
import { EmptyTemplateCards } from './PromptTemplates'
import './MessageList.css'

/** 草稿归属选择器：新会话发出首条消息前，可选归属项目或保持无项目任务（转正后随首条消息落库）。 */
function DraftOwnerPicker() {
  const draft = useChatStore((s) => s.draft)
  const sessionId = useChatStore((s) => s.sessionId)
  const projects = useChatStore((s) => s.projects)
  const setDraftProject = useChatStore((s) => s.setDraftProject)
  if (!draft || draft.id !== sessionId) return null
  return (
    <label className="draft-owner">
      <span className="draft-owner__label">会话归属</span>
      <select
        className="draft-owner__select"
        value={draft.projectId ?? ''}
        onChange={(e) => setDraftProject(e.target.value || null)}
      >
        <option value="">无项目任务</option>
        {projects.map((p) => (
          <option key={p.id} value={p.id}>{p.name}</option>
        ))}
      </select>
    </label>
  )
}

/** 消息列表，含空状态提示与自动滚动（新消息/流式输出时跟随底部）。 */
/** 排队提示条：稳定驻留列表尾部，带「取消」按钮——写入 dismissedStreams 时间戳，
 *  与停止按钮同机制，轮询循环感知后补取消提示气泡并退出排队 */
function QueueHint({ sessionId }: { sessionId: string }) {
  return (
    <div className="queue-hint" role="status">
      <span className="queue-hint__dots" aria-hidden="true">
        <i /><i /><i />
      </span>
      <span className="queue-hint__text">排队中 · 当前回复结束后自动发送</span>
      <button
        type="button"
        className="queue-hint__cancel"
        title="取消排队，不再自动发送"
        onClick={() => useChatStore.getState().dismissStream(sessionId)}
      >
        取消
      </button>
    </div>
  )
}

export default function MessageList() {
  const { messages, streamingSessions, sessionId, requestRetry } = useChatStore()
  const currentStreaming = !!streamingSessions[sessionId]
  // 排队 loading：发送撞上服务端仍在生成（如停止后台跑到自然结束的旧流）时，
  // 列表尾部显示稳定提示条——不再反复增删占位气泡，消除页面抖动
  const queued = !!useChatStore((s) => s.queuedSessions[sessionId])
  const bottomRef = useRef<HTMLDivElement>(null)
  const lastCount = useRef(0)

  useEffect(() => {
    const countChanged = messages.length !== lastCount.current
    lastCount.current = messages.length
    // 新消息平滑滚动；流式期间任何更新都跟随底部——content 长度只是高度的近似，
    // 工具轨迹、usage 徽章、代码块闭合重排、图片加载都会在 content 不变时增高，漏滚就停在半路
    if (countChanged || currentStreaming) {
      bottomRef.current?.scrollIntoView({ behavior: countChanged ? 'smooth' : 'auto', block: 'end' })
    }
  }, [messages, currentStreaming])

  if (messages.length === 0) {
    return (
      <div className="message-list message-list--empty">
        <div className="empty-hint">
          <div className="empty-hint__logo"><Icon.Logo /></div>
          <h2>你好，我是 HiMate</h2>
          <p>我可以帮你聊天问答、分析文档、深度调研、生成图片/语音/PPT。</p>
          {/* 草稿态可选归属项目/无项目任务；已转正的会话不显示 */}
          <DraftOwnerPicker />
          {/* 提示词模板卡片网格（能力标签行已并入卡片，点击即用） */}
          <EmptyTemplateCards />
        </div>
      </div>
    )
  }

  return (
    <div className="message-list">
      {messages.map((m, i) => (
        <MessageItem
          key={m.id}
          message={m}
          onRetry={
            m.role === 'assistant' && m.error
              // 只回溯到紧邻的纯文本用户消息：附件类（文件/图片）上传后 filePath 不在本地留存，无法原样重发
              ? (() => {
                  for (let j = i - 1; j >= 0; j--) {
                    const prev = messages[j]
                    if (prev.role === 'user') {
                      return !prev.fileName && !!prev.content?.trim()
                        ? () => requestRetry(sessionId, m.id)
                        : undefined
                    }
                  }
                  return undefined
                })()
              : undefined
          }
        />
      ))}
      {queued && <QueueHint sessionId={sessionId} />}
      <div ref={bottomRef} />
    </div>
  )
}
