import { useChatStore } from '../../stores/chatStore'
import MessageItem from './MessageItem'
import { Icon } from './Sidebar'
import './MessageList.css'

/** 消息列表，含空状态提示。 */
export default function MessageList() {
  const { messages } = useChatStore()

  if (messages.length === 0) {
    return (
      <div className="message-list message-list--empty">
        <div className="empty-hint">
          <div className="empty-hint__logo"><Icon.Logo /></div>
          <h2>你好，我是 comate-agent</h2>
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
    </div>
  )
}
