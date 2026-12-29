import { memo, useMemo, useState } from 'react'
import type { Message } from '../../types'
import { openFilePreview } from '../../stores/previewStore'
import { useUiStore } from '../../stores/uiStore'
import { useChatStore } from '../../stores/chatStore'
import { copyText } from '../../utils/clipboard'
import { stripNarration } from '../../utils/narrationDedup'
import MarkdownContent, { CopyableHost } from './MarkdownContent'
import TurnProcess from './TurnProcess'
import Lightbox from './Lightbox'
import WorkingOrbs from './WorkingOrbs'
import SceneCard from '../../scenes/SceneCard'
import { Icon } from './Sidebar'
import ProviderBadge from '../ProviderBadge'
import userAvatar from '../../assets/user-avatar.jpg'
import himateAvatar from '../../assets/himate-avatar.png'
import dayjs from 'dayjs'
import './MessageItem.scss';

/** 空回复占位文案（历史空消息/被取消的流在渲染层兜底）。 */
const EMPTY_REPLY = '(回复为空)'

/** 用户叫停后的气泡文案（2026-12-18 师兄口径，精确文案）。
 *  此前 stopped 且无正文时整条气泡被外层条件排除 → 点了停止屏幕什么都不出，
 *  用户不知道是「已停止」还是「卡住了」；此处显式给出终止语义。
 *  TODO(持久化)：本提示是前端渲染，后端 stop 分支不写正文、不落 stopped 标记，
 *  刷新或换设备后历史消息仍回到「(回复为空)」占位；要跨刷新保留需改后端 stop 分支。 */
const STOPPED_NOTICE = '用户已经终止操作'

// ==================== 快捷提示词推荐条（回合结束后挂在气泡下方） ====================

/** 推荐条：点击任一条 → 填入输入框待编辑（不直接发送）；点右侧按钮关掉本条的推荐。 */
function PromptSuggestions({ messageId }: { messageId: string }) {
  const items = useChatStore((s) => s.suggestionsByMessage[messageId])
  if (!items?.length) return null
  const pick = (text: string) => {
    useUiStore.getState().requestComposerEdit(text, true)
    useChatStore.getState().clearSuggestionsForMessage(messageId)
  }
  return (
    <div className="message-item__suggestions" aria-label="快捷提示词推荐">
      {items.map((s) => (
        <button
          key={s}
          type="button"
          className="message-item__suggestion"
          data-tip="填入输入框待编辑"
          onClick={() => pick(s)}
        >
          {s}
        </button>
      ))}
      <button
        type="button"
        className="message-item__suggestion-close"
        aria-label="关闭推荐"
        data-tip="不看了"
        onClick={() => useChatStore.getState().clearSuggestionsForMessage(messageId)}
      >
        <Icon.X />
      </button>
    </div>
  )
}

// ==================== 文档产物卡（写文档后气泡下的可点卡片） ====================

/** 可预览扩展名（与后端 FilePreviewController.kindOf 对齐，复用 ToolCallParts 口径） */
const DOC_EXTS = new Set([
  'md', 'markdown', 'html', 'htm', 'docx', 'txt', 'pdf',
  'json', 'xml', 'yml', 'yaml', 'csv', 'ts', 'tsx', 'js', 'jsx', 'py', 'java', 'css',
])

/** 卡片展示用文件名（取路径末段） */
function docNameOf(path: string): string {
  const i = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'))
  return i >= 0 ? path.slice(i + 1) : path
}

/**
 * 从本轮工具调用里收集「写出的文档产物」：write_file/edit_file/edit_file_batch
 * 成功执行且目标为可预览文档。去重保序，最新写的排在最前。
 * 路径优先取工具输出里的真实落盘路径（后端 resolveForWrite 解析后的绝对路径）——
 * input.path 是模型传的原始参数，可能是 ~/ 或相对路径，拿去预览会打不开
 * （2026-12-09 卡片路径事故）。老消息输出无匹配时回退 input.path。
 * （toolCalls 含 input/output 随消息持久化 → 历史消息、多窗口同步均可派生，零后端改动）
 */
function docArtifactsOf(message: Message): string[] {
  const seen = new Set<string>()
  const out: string[] = []
  for (const tc of message.toolCalls ?? []) {
    if (tc.status !== 'completed') continue
    if (!['writeFile', 'editFile', 'editFileBatch'].includes(tc.name)) continue
    if (!tc.output || !/已(创建|覆盖|修改)/.test(tc.output)) continue
    // 真实路径来自输出首行：已创建文件 X（N 字节）/ 已修改 X（N 行变化 / N 处替换）
    const m = /已(?:创建|覆盖|修改)(?:文件)? (.+?)（(?:\d+ 字节|\d+ 行变化|\d+ 处替换)/.exec(tc.output)
    let p = m?.[1]
    if (!p) {
      try {
        const parsed = JSON.parse(tc.input ?? '{}') as { path?: unknown }
        if (typeof parsed.path === 'string') p = parsed.path
      } catch {
        // input 非 JSON 时忽略
      }
    }
    if (!p) continue
    const dot = p.lastIndexOf('.')
    const ext = dot < 0 ? '' : p.slice(dot + 1).toLowerCase()
    if (!DOC_EXTS.has(ext) || seen.has(p)) continue
    seen.add(p)
    out.unshift(p)
  }
  return out
}

/** 文档产物卡：点击打开预览侧边栏（FileDock）。
 *  memo 隔离（2026-12-09 KNOWN-ISSUE）：流式期间别的消息逐 token 重渲染时，
 *  本组件 props（message 引用未变）不变即跳过——docArtifactsOf 的逐卡 JSON.parse
 *  不再随每次渲染重跑，多文件会话不再被连带拖慢。 */
const DocArtifactCards = memo(function DocArtifactCards({ message }: { message: Message }) {
  const docs = docArtifactsOf(message)
  if (!docs.length) return null
  return (
    <div className="doc-artifacts" aria-label="本次写出的文档">
      {docs.map((p) => (
        <CopyableHost key={p} className="doc-artifacts__host" text={p} label="复制路径">
          <button
            type="button"
            className="doc-artifacts__card"
            data-tip={`点击预览 ${p}`}
            onClick={() => openFilePreview(p, docNameOf(p))}
          >
            <span className="doc-artifacts__icon"><Icon.Doc /></span>
            <span className="doc-artifacts__info">
              <span className="doc-artifacts__name">{docNameOf(p)}</span>
              <span className="doc-artifacts__hint">点击预览</span>
            </span>
            <svg className="doc-artifacts__arrow" width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
              <path d="M9 18l6-6-6-6" />
            </svg>
          </button>
        </CopyableHost>
      ))}
    </div>
  )
})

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
      data-tip={`输入 ${usage.inputTokens ?? '-'} · 输出 ${usage.outputTokens ?? '-'} · 缓存 ${usage.cachedTokens ?? '-'} tokens${duration ? ` · 总耗时 ${duration}` : ''}`}
    >
      {usage.provider && <ProviderBadge name={usage.provider} color={usage.providerColor} size="sm" />}
      <span className="message-usage__model">{usage.model}</span>
      <span className="message-usage__sep">·</span>
      <span className="message-usage__tokens">{fmtTokens(usage.inputTokens)}/{fmtTokens(usage.outputTokens)}</span>
      {cachePct != null && (
        <span className="message-usage__cache" data-tip={`缓存命中 ${usage.cachedTokens} / 输入 ${usage.inputTokens} tokens`}>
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
      data-tip={streaming
        ? `agent 循环进行中：第 ${rounds} 轮模型调用`
        : `本次回复共 ${rounds} 轮模型调用${toolCount > 0 ? `、${toolCount} 次工具调用` : ''}`}
    >
      <span className="message-rounds__icon" aria-hidden>⟳</span>
      <span key={label} className="message-rounds__value">{label}</span>
    </span>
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
  BUDGET_EXHAUSTED: '本轮工具轮数预算用完了。进度都在，接着做即可，不要从头重来。',
  OUTPUT_TRUNCATED: '回复触及模型输出上限被截断。已生成内容已保留，正在自动续写。',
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
      <div className="message-item__error-title"><Icon.AlertTriangle /> {message}</div>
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
            data-tip="在已有进度上接着做（进度已保留，不从头重来）"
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

/** 媒体渲染：图片（点击灯箱预览）+ 音频。
 *  图片分支带 files 互斥守卫：发送端单附件会同时写 files 数组与旧字段 fileUrl
 *  （观看端旧版兼容），files 已内联渲染全部附件，旧字段再渲染就重复两张（2026-12-12）；
 *  assistant 生成的媒体（media 事件）无 files 数组，不受影响 */
function MessageMedia({ message, onPreview }: { message: Message; onPreview: (url: string) => void }) {
  const hasFiles = !!message.files?.length
  return (
    <>
      {message.type === 'image' && message.fileUrl && !hasFiles && (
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

/** 单条消息渲染，支持文本/图片/音频/PPT/文件，含 Markdown 渲染、代码高亮、时间戳、流式光标。
 *  memo：流式 delta 只重建目标消息对象（chatStore.updateMessage map+spread，其余消息引用不变），
 *  历史气泡 props 不变即整树跳过——会话气泡多时这是流式卡顿的主隔离层。
 *  子组件自带 store 订阅（ConfirmBox）不受影响：订阅变化仍会穿透 memo 触发其自身重渲染。 */
const MessageItem = memo(function MessageItem({ message, onRetry, onRetryStoppedAssistant }: { message: Message; onRetry?: () => void; onRetryStoppedAssistant?: () => void }) {
  const isUser = message.role === 'user'
  const [preview, setPreview] = useState<string | null>(null)
  const [copied, setCopied] = useState(false)
  // assistant 正文 = 原文剥掉已进时间线的旁白前缀（旁白只在过程区显示一次；timeline 缺失时原样返回）。
  // useMemo：stripNarration 对每段旁白都做一次 indexOf+整串重建（O(段数×正文长)），
  // 流式期间每个 delta 都换新 message 对象、content 又持续增长，不缓存则每个 token 全量重算一遍。
  const body = useMemo(
    () => (isUser ? message.content : stripNarration(message.content ?? '', message.timeline)),
    [isUser, message.content, message.timeline],
  )

  /** 复制气泡正文（旁白已剥离，只复制最终回答）：成功后短暂显示「已复制」反馈 */
  const copyBubble = async () => {
    if (await copyText(body)) {
      setCopied(true)
      setTimeout(() => setCopied(false), 1500)
    }
  }

  return (
    <div
      className={`message-item ${isUser ? 'message-item--user' : 'message-item--assistant'}`}
      data-msg-id={message.id}
    >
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
                data-tip={message.interjectionUndelivered
                  ? '生成已收尾，插话未被模型看到：文本已自动转为正式消息排队发出（若自动排队被中止可手动重发）'
                  : message.interjectedConsumed
                  ? '插话已被模型看到（不打断原回复）'
                  : '生成中插话：排队等待注入，模型从下一轮起看到本条'}
              >
                {message.interjectionUndelivered
                  ? '收尾插话 · 已排队'
                  : message.interjectedConsumed
                  ? (message.interjectedRound != null && message.interjectedRound > 0 ? `已注入 · 第 ${message.interjectedRound} 轮` : '已注入')
                  : '已插话'}
              </span>
            </span>
          )}
          {isUser && message.autoResumeSegment != null && (
            <span className="message-item__meta-end">
              <span className="message-item__autoresume" data-tip="长任务自动续跑：上一段预算耗尽，已自动接着做（进度都在）">
                自动续跑 · 第 {message.autoResumeSegment} 段
              </span>
            </span>
          )}
          {isUser && message.queued && (
            <span className="message-item__meta-end">
              <span className="message-item__queued" data-tip="当前会话正在生成（另一窗口生成中 / 本轮收尾中 / 媒体生成占锁），本条排队等待自动发出">
                排队中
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

        {/* 回复过程折叠组：思考/工具/技能按发生顺序交替，最下面是最终文本（时序化气泡） */}
        {!isUser && <TurnProcess message={message} />}

        {/* 多附件（files 数组）：图片内联预览（缺地址兑底成卡），其余文件一律卡片；
            未知/脏数据也有默认兑底（2026-12-12 口径：图片预览，其他变卡，无法渲染给兑底卡） */}
        {message.files && message.files.length > 0 && (
          <div className="message-item__attachments">
            {message.files.map((f) => {
              const key = f.path || f.name
              if (f.kind === 'image' && f.url) {
                return (
                  <img
                    key={key}
                    src={f.url}
                    alt={f.name}
                    className="message-media message-media--image message-media--zoomable"
                    onClick={() => setPreview(f.url!)}
                  />
                )
              }
              return f.path ? (
                <CopyableHost key={key} text={f.path} label="复制路径">
                  <button
                    type="button"
                    className="message-item__file message-item__file--link"
                    data-tip="点击预览 · 右键可复制路径"
                    onClick={() => openFilePreview(f.path, f.name)}
                  >
                    <Icon.Doc /> {f.name}
                  </button>
                </CopyableHost>
              ) : (
                <div key={key} className="message-item__file"><Icon.Doc /> {f.name}</div>
              )
            })}
          </div>
        )}

        {/* 旧单附件字段兜底：仅在无 files 数组时渲染（files 存在时附件已全部渲染，
            否则图片消息会多出文档图标 chip、doc 消息双卡片；历史旧数据已由 loadMessages 迁移） */}
        {!message.files?.length && message.fileName && (
          message.filePath ? (
            <CopyableHost text={message.filePath} label="复制路径">
              <button
                type="button"
                className="message-item__file message-item__file--link"
                data-tip="点击预览 · 右键可复制路径"
                onClick={() => openFilePreview(message.filePath!, message.fileName)}
              >
                <Icon.Doc /> {message.fileName}
              </button>
            </CopyableHost>
          ) : (
            <div className="message-item__file"><Icon.Doc /> {message.fileName}</div>
          )
        )}

        {/* 用户指定的技能（发送时选择；随消息持久化，历史/多窗口可见） */}
        {isUser && message.skills && message.skills.length > 0 && (
          <div className="message-item__skills" aria-label="指定技能">
            {message.skills.map((s) => (
              <span key={s} className="message-item__skill-tag" data-tip="本轮指定技能，已强制注入">
                <span className="message-item__skill-tag-icon" aria-hidden><Icon.Zap /></span> {s}
              </span>
            ))}
          </div>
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

        {/* 文本气泡（text / file / image / ppt 均渲染，ppt 大纲也是文本；image 型正文是用户随图/随文件输入的文字，
            2026-12-12 修复：此前 image 型只渲染附件不渲染正文；报错/停止/重试后无正文不渲染壳——语义由错误块/组头徽标承载；
            流式中 text 型无可见正文：不渲染气泡壳，改为独占一行的 loading 占位（无边框透明容器，PLAN-CHAT-PROCESS-UI §4.2）；
            file/image/ppt 无正文仍不渲染壳（生成图片、纯图发送等，内容走附件/场景卡区） */}
        {(message.type === 'text' || message.type === 'file' || message.type === 'ppt' || message.type === 'image')
          && !(message.error && !message.content)
          && !(message.retried && !message.content)
          && !(message.type === 'image' && !message.content?.trim())
          && !(!isUser && message.isStreaming && !body.trim()) && (
          <div className={`message-bubble ${isUser ? 'message-bubble--user' : 'message-bubble--assistant'}`}>
            {isUser ? (
              /* 用户消息：纯文本 */
              <span className="message-text">{message.content}</span>
            ) : (
              /* Assistant 消息：Markdown 渲染（共享管线，mermaid/svg 代码块内联成图）
               * stopped 分支统一收口终止语义：有残留正文先显正文，再补终止提示；
               * 无正文时只显提示（不落 (回复为空) 占位——空占位会让「已停止」
               * 看起来像「空回复」，两者语义不同） */
              <>
                {body.trim() && <MarkdownContent text={body} className="message-text" />}
                {message.stopped && (
                  <div className="message-text message-text--stopped">{STOPPED_NOTICE}</div>
                )}
                {!body.trim() && !message.stopped && (
                  /* 已结束但内容为空时显示占位（覆盖历史空消息；清错重试后的气泡
                   * （retried 且无正文）不显占位——过程都在，正文缺失是本次失败的语义 */
                  <div className="message-text">
                    {!message.isStreaming && !message.error && !message.retried && EMPTY_REPLY}
                  </div>
                )}
              </>
            )}
            {/* 气泡悬浮动作：复制（两种气泡都有）+ 从此处编辑（仅用户气泡）；
                停止回合的重试（仅用户气泡）：紧随其后的 assistant 回合被叫停时入口在此，
                点击按这条用户消息原样重发——与错误气泡重试共用 requestRetry 管线 */}
            {!message.isStreaming && !!body && (
              <div className="message-bubble__actions">
                <button
                  type="button"
                  className="message-bubble__action"
                  data-tip="复制全文"
                  onClick={() => void copyBubble()}
                >
                  {copied ? '已复制' : (
                    <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
                      <rect x="9" y="9" width="13" height="13" rx="2" />
                      <path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1" />
                    </svg>
                  )}
                </button>
                {isUser && onRetryStoppedAssistant && (
                  <button
                    type="button"
                    className="message-bubble__action"
                    data-tip="重新发送：上一轮回复已被停止"
                    onClick={onRetryStoppedAssistant}
                  >
                    {/* lucide rotate-ccw（逆时针重试箭头），与既有 13px 线性图标一致 */}
                    <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
                      <path d="M3 12a9 9 0 1 0 9-9 9.75 9.75 0 0 0-6.74 2.74L3 8" />
                      <path d="M3 3v5h5" />
                    </svg>
                  </button>
                )}
                {isUser && (
                  <button
                    type="button"
                    className="message-bubble__action"
                    data-tip="从此处编辑：把这条消息放回输入框修改"
                    onClick={() => useUiStore.getState().requestComposerEdit(message.content)}
                  >
                    <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
                      <path d="M17 3a2.85 2.85 0 1 1 4 4L7.5 20.5 2 22l1.5-5.5Z" />
                    </svg>
                  </button>
                )}
              </div>
            )}
          </div>
        )}

        {/* 流式占位：最终回复气泡未出现前一直显示，不因产物卡/文档卡提前消失——
            卡片是产出、不是「回复已出」，此时缺一条明确的「还在处理」指示会显得卡死。
            正文到达时气泡出现、此占位让位（两者互斥，不叠加） */}
        {!isUser && message.isStreaming && !body.trim() && message.type === 'text' && (
          <div className="message-typing-line" role="status">
            <span className="message-typing-line__icon" aria-hidden>
              <WorkingOrbs />
            </span>
            <span className="working-shimmer">工作中</span>
          </div>
        )}

        {/* 文档产物卡：本轮 write_file/edit_file 写出的文档（原挂气泡内，PLAN-CHAT-PROCESS-UI §4.2 外移——
            气泡不显示时卡片不丢），点击打开预览侧边栏 */}
        {!isUser && <DocArtifactCards message={message} />}

        {/* 快捷提示词推荐：助理气泡封卡后（非流式、有正文、正常收尾）挂在气泡下方。
            stopped 排除：用户叫停的残回合不该被追问（且 done/abort 竞态窗里推荐请求也可能已发出） */}
        {!isUser && !message.isStreaming && !!message.content?.trim() && !message.error && !message.stopped && (
          <PromptSuggestions messageId={message.id} />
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

        {/* 已重试标记：点重试后清错保留的气泡尾部小图标，hover 出说明（data-tip） */}
        {!isUser && message.retried && (
          <span
            className="message-item__retried"
            data-tip="此气泡曾失败，已重试——失败过程保留在此，重试回复见下方新气泡"
            aria-label="已重试"
          >
            <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
              <path d="M3 12a9 9 0 1 0 3-6.7L3 8" />
              <path d="M3 3v5h5" />
            </svg>
            已重试
          </span>
        )}
      </div>
    </div>
  )
})

/** MessageList 引用（保持默认导出语义） */
export default MessageItem
