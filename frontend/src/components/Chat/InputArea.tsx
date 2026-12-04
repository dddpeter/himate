import { useEffect, useRef, useState } from 'react'
import { useChatStore } from '../../stores/chatStore'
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
  const textareaRef = useRef<HTMLTextAreaElement>(null)
  const fileRef = useRef<HTMLInputElement>(null)

  const { isProcessing, addMessage, sessionId, touchSession } = useChatStore()
  const { streamChat, abort } = useSSE()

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
    if ((!message && !attached) || isProcessing) return

    addMessage({
      role: 'user',
      content: message,
      fileName: attached?.name,
      type: attached ? 'file' : 'text',
    })
    // 空消息+附件场景标题用文件名（原实现把标题设为空串）
    touchSession(message || attached?.name || '文档分析')

    setText('')
    const reqAttached = attached
    setAttached(null)

    await streamChat({
      message: message || '请分析这份文档',
      sessionId,
      filePath: reqAttached?.path,
      fileType: reqAttached?.type,
    })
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
            disabled={uploading || isProcessing}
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
              disabled={isProcessing}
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
          disabled={isProcessing}
        />

        <button
          type="button"
          className="input-area__send"
          onClick={isProcessing ? abort : send}
          disabled={!isProcessing && (!text.trim() && !attached)}
          aria-label={isProcessing ? '停止' : '发送'}
        >
          {isProcessing ? (
            <span className="input-area__spinner input-area__spinner--light" />
          ) : (
            <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
              <line x1="22" y1="2" x2="11" y2="13" /><polygon points="22 2 15 22 11 13 2 9 22 2" />
            </svg>
          )}
        </button>
      </div>

      <p className="input-area__hint">Enter 发送 · Shift+Enter 换行 · himate-agent 可能出错,请核实重要信息</p>

      {/* 后端白名单仅 .pdf/.docx/.pptx/.txt（老格式解析器不支持），accept 与之对齐 */}
      <input ref={fileRef} type="file" accept=".pdf,.docx,.pptx,.txt" onChange={handleFile} hidden />
    </div>
  )
}
