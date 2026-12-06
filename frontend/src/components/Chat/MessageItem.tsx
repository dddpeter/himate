import React, { useEffect, useMemo, useRef, useState } from 'react'
import ReactMarkdown from 'react-markdown'
import remarkGfm from 'remark-gfm'
import SyntaxHighlighter from 'react-syntax-highlighter'
import { atelierForestDark, atelierForestLight } from 'react-syntax-highlighter/dist/esm/styles/hljs'
import { useThemeStore, resolveTheme } from '../../stores/themeStore'
import type { Message } from '../../types'
import { summarizeToolCall } from '../../utils/toolSummary'
import ToolTrace from './ToolTrace'
import Lightbox from './Lightbox'
import { MermaidBlock, SvgBlock } from './DiagramBlock'
import SceneCard from '../../scenes/SceneCard'
import { Icon } from './Sidebar'
import userAvatar from '../../assets/user-avatar.jpg'
import himateAvatar from '../../assets/himate-avatar.png'
import dayjs from 'dayjs'
import './MessageItem.css'

/** 空回复占位文案（历史空消息/被取消的流在渲染层兜底）。 */
const EMPTY_REPLY = '(回复为空)'

/** 思考过程块（前端从原始流剥离 think 标签内容 + 原生思考流）。
 *  流式思考时默认展开直播，正文开始输出后自动收起把焦点让给正文，可手动展开回看。 */
function ThinkingBlock({ steps, streaming }: { steps: NonNullable<Message['thinking']>; streaming?: boolean }) {
  const [open, setOpen] = useState(!!streaming)
  const wasStreaming = useRef(streaming)
  useEffect(() => {
    if (wasStreaming.current && !streaming) setOpen(false)
    wasStreaming.current = streaming
  }, [streaming])
  const text = steps.map((s) => s.text).join('')
  return (
    <div className="tool-trace">
      <button type="button" className="tool-trace__header" onClick={() => setOpen((v) => !v)}>
        <span className="tool-trace__icon">
          <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
            <path d="M12 4a4 4 0 0 0-4 4 4 4 0 0 0-2 7 4 4 0 0 0 3 5h6a4 4 0 0 0 3-5 4 4 0 0 0-2-7 4 4 0 0 0-4-4z" />
            <path d="M9 14h.01M15 14h.01M10 17.5h4" />
          </svg>
        </span>
        <span>{streaming ? '深度思考中…' : '已深度思考'}</span>
        {!open && text && <span className="tool-trace__names">{text.length} 字</span>}
        <span className={`tool-trace__arrow ${open ? 'open' : ''}`}>▾</span>
      </button>
      {open && (
        <pre className="tool-trace__io tool-trace__io--in tool-trace__thinking">
          {text}
          {streaming && <span className="streaming-cursor">▋</span>}
        </pre>
      )}
    </div>
  )
}

/** 代码块渲染组件。
 *
 * react-markdown v10 已移除 code 组件的 inline prop（v9 起废弃）：
 * 行内代码与块级代码都只会收到 {node, children, className?}。
 * 因此块级判定改由 pre 拦截完成：MarkdownAsync 渲染块级代码时结构为 pre > code，
 * pre 覆盖组件提取内层 code 的 className/children 渲染高亮器；
 * code 覆盖组件只会再收到行内代码（块级已被 pre 拦截），直接渲染原生 code。
 */
function CodeBlock({ className, children }: { className?: string; children?: React.ReactNode }) {
  const match = /language-(\w+)/.exec(className || '')
  const language = match ? match[1] : ''
  const codeString = String(children).replace(/\n$/, '')
  // 高亮配色与代码块底色随生效主题（底色 var(--color-codeblock-bg) 在 index.css 分主题定义）
  const themePref = useThemeStore((s) => s.themePref)
  const systemDark = useThemeStore((s) => s.systemDark)
  const lightMode = resolveTheme(themePref, systemDark).startsWith('light')

  // 结构图直接渲染成图（mermaid 走官方渲染器；svg 带预览/源码切换），失败回落源码
  if (language === 'mermaid') return <MermaidBlock code={codeString} lightMode={lightMode} />
  if (language === 'svg') return <SvgBlock code={codeString} lightMode={lightMode} />

  return (
    <SyntaxHighlighter
      style={lightMode ? atelierForestLight : atelierForestDark}
      language={language || 'text'}
      PreTag="div"
      customStyle={{
        margin: '6px 0',
        borderRadius: '8px',
        fontSize: '13px',
        background: 'var(--color-codeblock-bg)',
        border: '1px solid var(--color-border)',
      }}
      codeTagProps={{ style: { textShadow: 'none' } }}
    >
      {codeString}
    </SyntaxHighlighter>
  )
}

/** 时间戳显示 */
function Timestamp({ ts }: { ts: number }) {
  return <span className="message-timestamp">{dayjs(ts).format('HH:mm')}</span>
}

/** token 用量格式化：1234 → 1.2k */
function fmtTokens(n?: number): string {
  if (n == null) return '-'
  return n >= 1000 ? `${(n / 1000).toFixed(1)}k` : String(n)
}

/** assistant 气泡头部行尾的 token 用量徽章：模型 · 输入/输出 · 缓存占比 · 总耗时。 */
function UsageBadge({ usage }: { usage: NonNullable<Message['usage']> }) {
  const cachePct = usage.inputTokens && usage.cachedTokens != null && usage.cachedTokens > 0
    ? Math.round((usage.cachedTokens / usage.inputTokens) * 100)
    : null
  const duration = usage.durationMs != null && usage.durationMs > 0
    ? usage.durationMs >= 1000
      ? `${(usage.durationMs / 1000).toFixed(1)}s`
      : `${usage.durationMs}ms`
    : null
  return (
    <span
      className="message-usage"
      title={`输入 ${usage.inputTokens ?? '-'} · 输出 ${usage.outputTokens ?? '-'} · 缓存 ${usage.cachedTokens ?? '-'} tokens${duration ? ` · 总耗时 ${duration}` : ''}`}
    >
      <span className="message-usage__model">{usage.model}</span>
      <span className="message-usage__sep">·</span>
      <span className="message-usage__tokens">{fmtTokens(usage.inputTokens)}/{fmtTokens(usage.outputTokens)}</span>
      {cachePct != null && (
        <span className="message-usage__cache" title={`缓存命中 ${usage.cachedTokens} / 输入 ${usage.inputTokens} tokens`}>
          {cachePct}%
        </span>
      )}
      {duration && <span className="message-usage__duration">{duration}</span>}
    </span>
  )
}

/**
 * assistant 气泡头部行尾的 agent 轮次徽章：流式中显示实时"第 N 轮"，完成后
 * "N 轮 · M 工具"。轮数≤1（无工具的普通回复）不渲染，避免噪音；rounds≤0 时
 * 在流式态也不渲染（数值未知）。live 态圆点呼吸提示与侧栏 LiveIndicator 同语汇；
 * 数值变化时淡入上滑（key 置换触发）。
 */
function RoundsBadge({ rounds, toolCount, streaming }: { rounds: number; toolCount: number; streaming: boolean }) {
  if (rounds <= 1) return null
  const label = streaming
    ? `第 ${rounds} 轮`
    : (toolCount > 0 ? `${rounds} 轮 · ${toolCount} 工具` : `${rounds} 轮`)
  return (
    <span
      className={`message-rounds ${streaming ? 'message-rounds--live' : ''}`}
      title={streaming
        ? `agent 循环进行中：第 ${rounds} 轮模型调用`
        : `本次回复共 ${rounds} 轮模型调用${toolCount > 0 ? `、${toolCount} 次工具调用` : ''}`}
    >
      <span className="message-rounds__icon" aria-hidden>⟳</span>
      <span key={label} className="message-rounds__value">{label}</span>
    </span>
  )
}

/**
 * 实时活动行（仅流式态渲染）：优先显示正在执行的工具（人话摘要 + 已进行秒数），
 * 无运行中工具时显示"思考中"。进度预算（搜索/抓取）以 chips 并列。
 * 每秒重渲染刷新计时；结束（isStreaming=false）整体淡出。
 */
function ActivityRow({ message }: { message: Message }) {
  const [, setTick] = useState(0)
  const streaming = !!message.isStreaming
  useEffect(() => {
    if (!streaming) return
    const timer = setInterval(() => setTick((v) => v + 1), 1000)
    return () => clearInterval(timer)
  }, [streaming])
  if (!streaming) return null
  const running = [...(message.toolCalls ?? [])].reverse().find((t) => t.status === 'running')
  const seconds = Math.max(0, Math.round((Date.now() - message.timestamp) / 1000))
  const elapsed = seconds >= 90
    ? `${Math.floor(seconds / 60)}m${String(seconds % 60).padStart(2, '0')}s`
    : `${seconds}s`
  const text = running
    ? `${summarizeToolCall(running.name, running.input, 48)} · ${elapsed}`
    : `思考中 · ${elapsed}`
  return (
    <div className="message-activity" role="status">
      <span className="message-activity__dot" aria-hidden />
      <span className="message-activity__text">{text}</span>
      {message.progress?.searchUsed != null && message.progress.searchUsed >= 0 && message.progress.searchMax > 0 && (
        <span className="message-activity__progress">搜索 {message.progress.searchUsed}/{message.progress.searchMax}</span>
      )}
      {message.progress?.fetchUsed != null && message.progress.fetchUsed >= 0 && message.progress.fetchMax > 0 && (
        <span className="message-activity__progress">抓取 {message.progress.fetchUsed}/{message.progress.fetchMax}</span>
      )}
    </div>
  )
}

/** PPT 下载卡片 */
function PptCard({ fileUrl, fileName }: { fileUrl?: string; fileName?: string }) {
  return (
    <div className="message-ppt-card">
      <div className="message-ppt-card__icon"><Icon.Slides /></div>
      <div className="message-ppt-card__info">
        <div className="message-ppt-card__label">PPT 文件</div>
        <div className="message-ppt-card__name">{fileName || '演示文稿'}</div>
      </div>
      {fileUrl && (
        <a href={fileUrl} download={fileName} className="message-ppt-card__download">
          下载
        </a>
      )}
    </div>
  )
}

/** 错误码 → 用户可读的分级提示（SESSION_BUSY/UPSTREAM_* 可重试，其余建议稍后再试）。 */
const ERROR_HINTS: Record<string, string> = {
  SESSION_BUSY: '上一条还在处理中，稍候重新发送即可',
  BUDGET_EXHAUSTED: '本轮工具轮数预算用完了。进度都在，接着做即可——不要从头重来。',
  FILE_PARSE: '文件解析失败，请确认文件格式后重新上传',
  IMAGE_INVALID: '图片读取失败，请重新选择图片发送',
  UPSTREAM_PARAM_ERROR: '模型拒绝了本条请求的消息序列（服务端已自动修复重试）',
  UPSTREAM_FAIL: '上游模型服务异常，请稍后重试',
  INTERNAL: '服务内部错误，请稍后重试',
}

/** 可点击「重试」按钮的错误码（附件类消息由列表层不传 onRetry 来禁用）。 */
const RETRYABLE_CODES = new Set(['SESSION_BUSY', 'UPSTREAM_FAIL', 'UPSTREAM_PARAM_ERROR'])

/** 错误信息（按 errorCode 分级展示，含可操作提示与重试按钮；detail 折叠展示原始错误）。 */
function ErrorBlock({
  message,
  code,
  detail,
  onRetry,
}: {
  message: string
  code?: string
  detail?: string
  onRetry?: () => void
}) {
  const hint = (code && ERROR_HINTS[code]) || ERROR_HINTS.INTERNAL
  const retryable = !!code && RETRYABLE_CODES.has(code) && !!onRetry
  return (
    <div className={`message-item__error message-item__error--${code?.toLowerCase() ?? 'internal'}`}>
      <div className="message-item__error-title">⚠ {message}</div>
      <div className="message-item__error-hint">
        {hint}
        {retryable && (
          <button type="button" className="message-item__error-retry" onClick={onRetry}>
            重试
          </button>
        )}
        {code === 'BUDGET_EXHAUSTED' && (
          <button
            type="button"
            className="message-item__error-retry"
            title="在已有进度上接着做（进度已保留，不从头重来）"
            onClick={() => window.dispatchEvent(new CustomEvent('quick-send', { detail: '继续' }))}
          >
            继续
          </button>
        )}
      </div>
      {detail && (
        <details className="message-item__error-detail">
          <summary>原始错误</summary>
          <pre>{detail}</pre>
        </details>
      )}
    </div>
  )
}

/** 媒体渲染：图片（点击灯箱预览）+ 音频 */
function MessageMedia({ message, onPreview }: { message: Message; onPreview: (url: string) => void }) {
  return (
    <>
      {message.type === 'image' && message.fileUrl && (
        <img
          src={message.fileUrl}
          alt="生成图片"
          className="message-media message-media--image message-media--zoomable"
          onClick={() => onPreview(message.fileUrl!)}
        />
      )}
      {message.type === 'audio' && message.fileUrl && (
        <audio src={message.fileUrl} controls className="message-media" />
      )}
    </>
  )
}

/** 单条消息渲染，支持文本/图片/音频/PPT/文件，含 Markdown 渲染、代码高亮、时间戳、流式光标。 */
export default function MessageItem({ message, onRetry }: { message: Message; onRetry?: () => void }) {
  const isUser = message.role === 'user'
  const [preview, setPreview] = useState<string | null>(null)

  const markdownComponents = useMemo(() => ({
    // 块级代码：拦截 pre，提取内层 code 的 props 交给高亮器
    pre: ({ children }: { children?: React.ReactNode }) => {
      const child = React.Children.toArray(children)[0] as React.ReactElement<{
        className?: string
        children?: React.ReactNode
      }> | undefined
      if (!child || child.type !== 'code') {
        return <pre>{children}</pre>
      }
      return <CodeBlock className={child.props.className}>{child.props.children}</CodeBlock>
    },
    // 行内代码（块级已被 pre 拦截，不会到达这里）
    code: ({ children }: { children?: React.ReactNode }) => (
      <code className="inline-code">{children}</code>
    ),
  }), [])

  return (
    <div className={`message-item ${isUser ? 'message-item--user' : 'message-item--assistant'}`}>
      <div className="message-item__main">
        {/* 时间线 meta 行（picoclaw 风格）：头像 + 角色大写标签 + 时间戳 */}
        <div className="message-item__meta">
          <span className={`message-item__avatar ${isUser ? 'message-item__avatar--user' : 'message-item__avatar--ai'}`}>
            {isUser ? <img src={userAvatar} alt="我" /> : <img src={himateAvatar} alt="HiMate" />}
          </span>
          <span className={`message-item__role ${isUser ? 'message-item__role--user' : 'message-item__role--ai'}`}>
            {isUser ? '你' : 'HiMate'}
          </span>
          <Timestamp ts={message.timestamp} />
          {isUser && message.interjected && (
            <span className="message-item__meta-end">
              <span
                className={`message-item__interjected ${message.interjectionUndelivered ? 'message-item__interjected--undelivered' : message.interjectedConsumed ? 'message-item__interjected--consumed' : ''}`}
                title={message.interjectionUndelivered
                  ? '插话在回复收尾时注入，模型没有看到；文本已转正式消息自动补发（若当时正在生成则请手动重发）'
                  : message.interjectedConsumed
                  ? '插话已被模型看到（不打断原回复）'
                  : '生成中插话：排队等待注入，模型从下一轮起看到本条'}
              >
                {message.interjectionUndelivered
                  ? '插话未送达'
                  : message.interjectedConsumed
                  ? (message.interjectedRound != null && message.interjectedRound > 0 ? `已注入 · 第 ${message.interjectedRound} 轮` : '已注入')
                  : '已插话'}
              </span>
            </span>
          )}
          {isUser && message.autoResumeSegment != null && (
            <span className="message-item__meta-end">
              <span className="message-item__autoresume" title="长任务自动续跑：上一段预算耗尽，已自动接着做（进度都在）">
                自动续跑 · 第 {message.autoResumeSegment} 段
              </span>
            </span>
          )}
          {!isUser && (message.usage || (message.agentRounds != null && message.agentRounds > 1)) && (
            <span className="message-item__meta-end">
              <RoundsBadge
                rounds={message.agentRounds ?? 0}
                toolCount={message.toolCalls?.length ?? 0}
                streaming={!!message.isStreaming}
              />
              {message.usage && <UsageBadge usage={message.usage} />}
            </span>
          )}
        </div>

        {/* 实时活动行：正在执行的工具/思考中 + 轮次 + 已进行时长（"看起来在积极工作"的主视觉） */}
        {!isUser && <ActivityRow message={message} />}

        {message.fileName && (
          <div className="message-item__file"><Icon.Doc /> {message.fileName}</div>
        )}

        {/* 用户指定的技能（发送时选择；随消息持久化，历史/多窗口可见） */}
        {isUser && message.skills && message.skills.length > 0 && (
          <div className="message-item__skills" aria-label="指定技能">
            {message.skills.map((s) => (
              <span key={s} className="message-item__skill-tag" title="本轮指定技能，已强制注入">
                <span aria-hidden>⚡</span> {s}
              </span>
            ))}
          </div>
        )}

        {/* 技能加载卡（skill 事件与 loadSkill 工具调用写入；比工具轨迹更显眼） */}
        {!isUser && message.skillsLoaded && message.skillsLoaded.length > 0 && (
          <div className="message-item__skill-loads" aria-label="已加载技能">
            <span className="message-item__skill-loads-icon" aria-hidden>⚡</span>
            <span className="message-item__skill-loads-text">
              已加载技能：
              {message.skillsLoaded.map((s) => (
                <span key={s} className="message-item__skill-load-chip">{s}</span>
              ))}
            </span>
          </div>
        )}

        {/* 思考过程（前端从原始流剥离 think 标签内容，独立于工具轨迹） */}
        {!isUser && message.thinking && message.thinking.length > 0 && (
          <ThinkingBlock steps={message.thinking} streaming={message.isStreaming && !message.content} />
        )}

        {/* 工具调用追踪（仅 assistant 渲染一次；按轮分组 + 预算进度 + 轮小计） */}
        {!isUser && message.toolCalls && message.toolCalls.length > 0 && (
          <ToolTrace
            messageId={message.id}
            toolCalls={message.toolCalls}
            progress={message.progress}
            roundStats={message.roundStats}
          />
        )}

        {/* 场景卡（scene 信封事件写入，随消息持久化；PptCard 同位渲染） */}
        {!isUser && message.scene && (
          <SceneCard scene={message.scene} />
        )}

        {/* PPT 类型：大纲文本 + 下载卡片（如果有 fileUrl） */}
        {message.type === 'ppt' && message.fileUrl && (
          <PptCard fileUrl={message.fileUrl} fileName={message.fileName} />
        )}

        {/* 媒体内容：图片可点击灯箱预览 */}
        <MessageMedia message={message} onPreview={setPreview} />
        {preview && (
          <Lightbox src={preview} alt="生成图片" onClose={() => setPreview(null)} />
        )}

        {/* 文本气泡（text / file / ppt 均渲染，ppt 大纲也是文本；报错且无正文时不渲染空气泡壳——错误块自带全部信息） */}
        {(message.type === 'text' || message.type === 'file' || message.type === 'ppt')
          && !(message.error && !message.content) && (
          <div className={`message-bubble ${isUser ? 'message-bubble--user' : 'message-bubble--assistant'}`}>
            {isUser ? (
              /* 用户消息：纯文本 */
              <span className="message-text">{message.content}</span>
            ) : (
              /* Assistant 消息：Markdown 渲染；已结束但内容为空时显示占位（覆盖历史空消息/被取消的流） */
              <div className="message-text">
                {message.content ? (
                  <ReactMarkdown
                    remarkPlugins={[remarkGfm]}
                    components={markdownComponents}
                  >
                    {message.content}
                  </ReactMarkdown>
                ) : (
                  !message.isStreaming && !message.error && EMPTY_REPLY
                )}
              </div>
            )}
            {/* 流式光标 */}
            {message.isStreaming && <span className="streaming-cursor">▋</span>}
          </div>
        )}

        {/* 流式进行中且尚无内容时的占位 */}
        {message.isStreaming && !message.content && message.type === 'text' && (
          <span className="message-typing">
            <span /> <span /> <span />
          </span>
        )}

        {/* 错误信息（分级提示；可重试错误码且上一条为纯文本时提供重试按钮） */}
        {message.error && (
          <ErrorBlock
            message={message.error}
            code={message.errorCode}
            detail={message.errorDetail}
            onRetry={onRetry}
          />
        )}
      </div>
    </div>
  )
}
