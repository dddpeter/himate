import { useEffect, useRef, useState } from 'react'
import { useChatStore, uid } from '../../stores/chatStore'
import { useSSE } from '../../hooks/useSSE'
import { uploadFile } from '../../api/client'
import { QUICK_ACTIONS, Icon } from './Sidebar'
import './InputArea.css'

/** 输入区域: 工具栏(快捷动作 + 上传) + 文本框 + 发送。
 *
 * <p>监听 window 的 `quick-prompt` 事件以接收来自侧边栏的快捷填充。
 */
export default function InputArea() {
  const [text, setText] = useState('')
  const [attached, setAttached] = useState<{ name: string; path: string; type: string } | null>(null)
  const [uploading, setUploading] = useState(false)
  const [uploadError, setUploadError] = useState<string | null>(null)
  /** 图片上传后的提示：图片理解依赖模型视觉能力，先告知以免答非所问 */
  const [imageNotice, setImageNotice] = useState<string | null>(null)
  const textareaRef = useRef<HTMLTextAreaElement>(null)
  const fileRef = useRef<HTMLInputElement>(null)

  const { isProcessing, addMessage, sessionId, touchSession, activeStreams, busySessions, activeModelId } = useChatStore()
  const { streamChat, watchSession, abort } = useSSE()
  // 当前会话是否在生成（切到别的会话时输入区不应被后台会话锁住）
  const currentBusy = isProcessing && !!busySessions[sessionId]

  // 跨浏览器自动接入：当前会话正在其他窗口/浏览器流式输出时，自动接入实时观看。
  // 以 startedAt 去重（同一轮只接入一次；流结束后清除，下一轮可再次接入）
  const watchedRef = useRef<Map<string, number>>(new Map())
  useEffect(() => {
    if (isProcessing) return
    const target = activeStreams.find((s) => s.sessionId === sessionId)
    if (!target) {
      watchedRef.current.delete(sessionId)
      return
    }
    // 仅当本窗口未在该会话上跑流/观看时才自动接入
    if (watchedRef.current.get(sessionId) === target.startedAt || busySessions[sessionId]) return
    watchedRef.current.set(sessionId, target.startedAt)
    void watchSession(sessionId)
  }, [activeStreams, sessionId, isProcessing, busySessions, watchSession])

  // 监听侧边栏快捷填充事件
  useEffect(() => {
    const handler = (e: Event) => {
      const prompt = (e as CustomEvent<string>).detail
      setText(prompt)
      textareaRef.current?.focus()
    }
    window.addEventListener('quick-prompt', handler)
    return () => window.removeEventListener('quick-prompt', handler)
  }, [])

  const send = async () => {
    const message = text.trim()
    if (!message && !attached) return

    // 用户消息 id 随请求上报：观看端复用同一 id，多窗口合并去重
    const userMsgId = uid()
    const isImage = attached?.type === 'image'
    addMessage({
      id: userMsgId,
      role: 'user',
      content: message,
      fileName: attached?.name,
      // 图片单独用 image 类型展示缩略图（/files/** 静态映射），文档仍走文件卡片
      fileUrl: isImage ? `/files/${attached!.path}` : undefined,
      type: attached ? (isImage ? 'image' : 'file') : 'text',
    })
    // 空消息+附件场景标题用文件名（原实现把标题设为空串）
    touchSession(message || attached?.name || (isImage ? '图片理解' : '文档分析'))

    setText('')
    const reqAttached = attached
    setAttached(null)

    await streamChat({
      message: message || (isImage ? '请描述这张图片的内容。' : '请分析这份文档'),
      sessionId,
      filePath: reqAttached?.path,
      fileType: reqAttached?.type,
      clientUserMessageId: userMsgId,
      modelId: activeModelId || undefined,
    })
  }

  /** steer 模式：处理中有输入→打断当前流并发送新消息；无输入→按钮即停止。 */
  const handleSendClick = () => {
    if (currentBusy && !text.trim() && !attached) {
      abort()
      return
    }
    send()
  }

  const handleKeyDown = (e: React.KeyboardEvent<HTMLTextAreaElement>) => {
    if (e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault()
      send()
    }
  }

  const handleFile = async (e: React.ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0]
    if (!file) return
    setUploading(true)
    setUploadError(null)
    try {
      const res = await uploadFile(file)
      setAttached({ name: res.fileName, path: res.filePath, type: res.fileType })
      setImageNotice(res.fileType === 'image'
        ? '图片理解需要支持视觉的模型（如 glm-4.5v）。当前模型若答"看不清"，请到 设置 → 模型 勾选「支持图片输入」并换成视觉模型。'
        : null)
    } catch (err) {
      // axios 错误优先取服务端返回的 error 字段（如类型白名单提示）
      const detail = err instanceof Error ? err.message : String(err)
      setUploadError(`上传失败：${detail}`)
    } finally {
      setUploading(false)
      if (fileRef.current) fileRef.current.value = ''
    }
  }

  return (
    <div className="input-area">
      {uploadError && (
        <div className="input-area__upload-error" role="alert">
          <span>{uploadError}</span>
          <button type="button" onClick={() => setUploadError(null)} aria-label="关闭提示">✕</button>
        </div>
      )}
      {imageNotice && !uploadError && (
        <div className="input-area__notice" role="status">
          <span>{imageNotice}</span>
          <button type="button" onClick={() => setImageNotice(null)} aria-label="关闭提示">✕</button>
        </div>
      )}
      {attached && (
        <div className="input-area__attachment">
          <Icon.Doc />
          <span className="input-area__attachment-name">{attached.name}</span>
          <button type="button" onClick={() => setAttached(null)} aria-label="移除附件">✕</button>
        </div>
      )}

      <div className="input-area__box">
        <div className="input-area__tools">
          <button
            type="button"
            className="input-area__tool-btn"
            onClick={() => fileRef.current?.click()}
            disabled={uploading}
            title="上传文档"
            aria-label="上传文档"
          >
            {uploading ? <span className="input-area__spinner" /> : <Icon.Doc />}
          </button>
          {QUICK_ACTIONS.filter((a) => a.key !== 'doc').map((a) => (
            <button
              key={a.key}
              type="button"
              className="input-area__tool-btn"
              onClick={() => { setText(a.prompt); textareaRef.current?.focus() }}
              title={a.label}
              aria-label={a.label}
            >
              {a.icon}
            </button>
          ))}
        </div>

        <textarea
          ref={textareaRef}
          className="input-area__textarea"
          placeholder="给 himate-agent 发送消息…"
          value={text}
          rows={1}
          onChange={(e) => setText(e.target.value)}
          onKeyDown={handleKeyDown}
        />

        <button
          type="button"
          className="input-area__send"
          onClick={handleSendClick}
          disabled={!currentBusy && !text.trim() && !attached}
          aria-label={currentBusy ? (text.trim() || attached ? '打断并发送' : '停止') : '发送'}
        >
          {currentBusy ? (
            text.trim() || attached ? (
              <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
                <line x1="22" y1="2" x2="11" y2="13" /><polygon points="22 2 15 22 11 13 2 9 22 2" />
              </svg>
            ) : (
              <span className="input-area__spinner input-area__spinner--light" />
            )
          ) : (
            <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
              <line x1="22" y1="2" x2="11" y2="13" /><polygon points="22 2 15 22 11 13 2 9 22 2" />
            </svg>
          )}
        </button>
      </div>

      <p className="input-area__hint">Enter 发送 · Shift+Enter 换行 · himate-agent 可能出错,请核实重要信息</p>

      {/* 后端白名单：.pdf/.docx/.pptx/.txt（老格式解析器不支持）+ 图片（多模态理解），accept 与之对齐 */}
      <input
        ref={fileRef}
        type="file"
        accept=".pdf,.docx,.pptx,.txt,.png,.jpg,.jpeg,.webp,.gif"
        onChange={handleFile}
        hidden
      />
    </div>
  )
}
