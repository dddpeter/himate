import { useEffect, useRef } from 'react'
import { useChatStore } from '../../stores/chatStore'
import MessageItem from './MessageItem'
import { Icon } from './Sidebar'
import './MessageList.css'

/** 消息列表，含空状态提示与自动滚动（新消息/流式输出时跟随底部）。 */
export default function MessageList() {
  const { messages, streamingSessions, sessionId, requestRetry } = useChatStore()
  const currentStreaming = !!streamingSessions[sessionId]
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
      <div ref={bottomRef} />
    </div>
  )
}
