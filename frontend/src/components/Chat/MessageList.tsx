import { useEffect, useRef } from 'react'
import { useChatStore } from '../../stores/chatStore'
import MessageItem from './MessageItem'
import { Icon } from './Sidebar'
import './MessageList.css'

/** 消息列表，含空状态提示与自动滚动（新消息/流式输出时跟随底部）。 */
export default function MessageList() {
  const { messages, streamingSessions, sessionId } = useChatStore()
  const currentStreaming = !!streamingSessions[sessionId]
  const bottomRef = useRef<HTMLDivElement>(null)
  const lastCount = useRef(0)
  const lastLen = useRef(0)

  useEffect(() => {
    const countChanged = messages.length !== lastCount.current
    const streamLen = messages[messages.length - 1]?.content.length ?? 0
    const contentGrew = !countChanged && streamLen > lastLen.current
    lastCount.current = messages.length
    lastLen.current = streamLen
    // 新消息到达或流式内容增长时滚动；工具调用更新不抢滚动
    if (countChanged || (currentStreaming && contentGrew)) {
      bottomRef.current?.scrollIntoView({ behavior: countChanged ? 'smooth' : 'auto', block: 'end' })
    }
  }, [messages, currentStreaming])

  if (messages.length === 0) {
    return (
      <div className="message-list message-list--empty">
        <div className="empty-hint">
          <div className="empty-hint__logo"><Icon.Logo /></div>
          <h2>你好，我是 himate-agent</h2>
          <p>我可以帮你聊天问答、分析文档、深度调研、生成图片/语音/PPT。</p>
          <div className="empty-hint__tags">
            <span><Icon.Doc /> 文档问答</span>
            <span><Icon.Search /> 深度调研</span>
            <span><Icon.Image /> 图片生成</span>
          </div>
        </div>
      </div>
    )
  }

  return (
    <div className="message-list">
      {messages.map((m) => (
        <MessageItem key={m.id} message={m} />
      ))}
      <div ref={bottomRef} />
    </div>
  )
}
