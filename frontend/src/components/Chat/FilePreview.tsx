import { useEffect, useRef, useState } from 'react'
import type { ReactNode } from 'react'
import { createPortal } from 'react-dom'
import SyntaxHighlighter from 'react-syntax-highlighter'
import { atelierForestDark, atelierForestLight } from 'react-syntax-highlighter/dist/esm/styles/hljs'
import { useThemeStore, resolveTheme } from '../../stores/themeStore'
import { usePreviewStore } from '../../stores/previewStore'
import MarkdownContent from './MarkdownContent'
import { sanitizeSvg } from '../../utils/svgSanitize'
import './FilePreview.css'

/**
 * 通用文件预览模态：md / html / svg / docx / 文本·代码 / 图片 / 二进制下载卡。
 *
 * <p>内容来自后端预览端点（原始字节 + X-File-Kind 分类头，路径白名单与读类文件工具
 * 同一套安全口径）。前端不预判格式，kind 头是唯一分发依据。
 *
 * <p>HTML 安全三件套：sandbox 刻意不含 allow-same-origin（opaque origin 读不到
 * cookie/storage），srcdoc + base href=about:srcdoc 防未信任文件借预览打带会话的 API。
 * SVG 沿用 DiagramBlock 的正则消毒后内联渲染。
 */

/** 1MB 文本展示上限：超出截断（语法高亮大文件会卡） */
const TEXT_DISPLAY_LIMIT = 1024 * 1024

type Kind = 'markdown' | 'html' | 'svg' | 'image' | 'docx' | 'text' | 'binary'

interface PreviewFetch {
  kind: Kind
  filename: string
  /** text/markdown/html/svg 的文本内容（超限已截断） */
  text?: string
  truncated?: boolean
  /** 图片/binary 的本地对象 URL（图片展示与下载复用；卸载时释放） */
  objectUrl?: string
  error?: string
}

/** html 预览沙箱：刻意无 allow-same-origin → opaque origin，读不到 cookie/JWT/DOM/storage */
const HTML_PREVIEW_SANDBOX = 'allow-scripts allow-popups allow-forms'

/** 往 html 里注入 base+锚点 guard（借 picoclaw isolateHtmlPreview 思路）：
 *  base 指向 about:srcdoc 使相对 URL 不落到 app origin；锚点脚本让沙箱内页内跳转可用。 */
function isolateHtmlPreview(content: string): string {
  const guard =
    '<base href="about:srcdoc">' +
    '<script data-himate-preview-guard>document.addEventListener("click",function(e){' +
    'var a=e.target.closest&&e.target.closest("a[href^=#]");if(a){var el=document.getElementById' +
    '(decodeURIComponent(a.getAttribute("href").slice(1)));if(el)el.scrollIntoView();}},false);</script>'
  if (/<head[^>]*>/i.test(content)) {
    return content.replace(/<head[^>]*>/i, (m) => m + guard)
  }
  if (/<html[^>]*>/i.test(content)) {
    return content.replace(/<html[^>]*>/i, (m) => m + '<head>' + guard + '</head>')
  }
  return '<!DOCTYPE html><html><head>' + guard + '</head><body>' + content + '</body></html>'
}

async function fetchPreview(path: string, filename: string): Promise<PreviewFetch> {
  const res = await fetch(`/api/v1/himate/files/preview?path=${encodeURIComponent(path)}`)
  if (!res.ok) {
    let detail = `HTTP ${res.status}`
    try {
      const j = (await res.json()) as { error?: string }
      if (j?.error) detail = j.error
    } catch { /* 非 JSON 错误体 */ }
    return { kind: 'binary', filename, error: detail }
  }
  const kindHeader = res.headers.get('X-File-Kind') ?? 'binary'
  const kind: Kind = (['markdown', 'html', 'svg', 'image', 'docx', 'text', 'binary'] as const).includes(
    kindHeader as Kind,
  )
    ? (kindHeader as Kind)
    : 'binary'
  if (kind === 'docx' || kind === 'image' || kind === 'binary') {
    const blob = await res.blob()
    return { kind, filename, objectUrl: URL.createObjectURL(blob) }
  }
  const body = await res.text()
  const truncated = body.length > TEXT_DISPLAY_LIMIT
  return { kind, filename, text: truncated ? body.slice(0, TEXT_DISPLAY_LIMIT) : body, truncated }
}

/** 源码视图（渲染/源码切换的源码侧、text 类文件主体）：hljs 高亮随主题 */
function CodeSource({ code, ext }: { code: string; ext: string }) {
  const themePref = useThemeStore((s) => s.themePref)
  const systemDark = useThemeStore((s) => s.systemDark)
  const lightMode = resolveTheme(themePref, systemDark).startsWith('light')
  return (
    <SyntaxHighlighter
      style={lightMode ? atelierForestLight : atelierForestDark}
      language={ext || 'text'}
      PreTag="div"
      customStyle={{
        margin: 0,
        minHeight: '100%',
        borderRadius: 0,
        fontSize: '13px',
        background: 'transparent',
        border: 'none',
      }}
      codeTagProps={{ style: { textShadow: 'none' } }}
      wrapLongLines
    >
      {code}
    </SyntaxHighlighter>
  )
}

/** docx 渲染器：docx-preview 动态 import（照 DiagramBlock 的 mermaid 懒加载模式，不进主包） */
function DocxView({ url }: { url: string }) {
  const ref = useRef<HTMLDivElement>(null)
  const [state, setState] = useState<'loading' | 'ok' | 'error'>('loading')
  useEffect(() => {
    let cancelled = false
    ;(async () => {
      try {
        const res = await fetch(url)
        const buffer = await res.arrayBuffer()
        const { renderAsync } = await import('docx-preview')
        if (cancelled || !ref.current) return
        ref.current.replaceChildren()
        await renderAsync(buffer, ref.current, undefined, {
          className: 'docx',
          inWrapper: true,
          ignoreWidth: false,
        })
        if (!cancelled) setState('ok')
      } catch {
        if (!cancelled) setState('error')
      }
    })()
    return () => {
      cancelled = true
    }
  }, [url])
  if (state === 'loading') return <div className="file-preview__loading">渲染中…</div>
  if (state === 'error') return <div className="file-preview__empty">Word 渲染失败，可下载后本地打开。</div>
  return <div ref={ref} className="file-preview__docx" />
}

function PreviewBody({ data, downloadUrl }: { data: PreviewFetch; downloadUrl: string }) {
  const [showSource, setShowSource] = useState(false)

  if (data.error) {
    return (
      <div className="file-preview__empty">
        <p>{data.error}</p>
        <a href={downloadUrl} download={data.filename} className="file-preview__download-btn">下载文件</a>
      </div>
    )
  }

  // 渲染/源码双模式的三类：markdown / html / svg
  const toggleable = data.kind === 'markdown' || data.kind === 'html' || data.kind === 'svg'
  let body: ReactNode
  switch (data.kind) {
    case 'markdown':
      body = showSource
        ? <CodeSource code={data.text ?? ''} ext="markdown" />
        : <div className="file-preview__md"><MarkdownContent text={data.text ?? ''} className="message-text" /></div>
      break
    case 'svg':
      body = showSource
        ? <CodeSource code={data.text ?? ''} ext="svg" />
        : <div className="file-preview__svg" dangerouslySetInnerHTML={{ __html: sanitizeSvg(data.text ?? '') }} />
      break
    case 'html':
      body = showSource
        ? <CodeSource code={data.text ?? ''} ext="html" />
        : <iframe
            title={data.filename}
            className="file-preview__html"
            srcDoc={isolateHtmlPreview(data.text ?? '')}
            sandbox={HTML_PREVIEW_SANDBOX}
          />
      break
    case 'docx':
      body = <DocxView url={downloadUrl} />
      break
    case 'image':
      body = <div className="file-preview__image"><img src={downloadUrl} alt={data.filename} /></div>
      break
    case 'text':
      body = (
        <div className="file-preview__text">
          {data.truncated && <div className="file-preview__truncated">文件过大，仅展示前 1MB</div>}
          <CodeSource code={data.text ?? ''} ext={extOf(data.filename)} />
        </div>
      )
      break
    default:
      body = (
        <div className="file-preview__empty">
          <p>该格式暂不支持在线预览。</p>
          <a href={downloadUrl} download={data.filename} className="file-preview__download-btn">下载文件</a>
        </div>
      )
  }

  return (
    <>
      {toggleable && (
        <div className="file-preview__modes">
          <button type="button" className="file-preview__mode-btn" onClick={() => setShowSource((v) => !v)}>
            {showSource ? '渲染' : '源码'}
          </button>
        </div>
      )}
      <div className="file-preview__body">{body}</div>
    </>
  )
}

function extOf(filename: string): string {
  const dot = filename.lastIndexOf('.')
  return dot < 0 || dot === filename.length - 1 ? '' : filename.slice(dot + 1).toLowerCase()
}

/** 通用文件预览模态（居中大模态，骨架沿用 Lightbox：ESC/遮罩关闭 + 锁滚动） */
export default function FilePreview() {
  const open = usePreviewStore((s) => s.open)
  const path = usePreviewStore((s) => s.path)
  const filename = usePreviewStore((s) => s.filename)
  const closePreview = usePreviewStore((s) => s.closePreview)
  const [data, setData] = useState<PreviewFetch | null>(null)
  const [downloadUrl, setDownloadUrl] = useState('')
  const blobUrlRef = useRef<string | null>(null)

  useEffect(() => {
    if (!open) return
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') closePreview()
    }
    document.addEventListener('keydown', onKey)
    document.body.style.overflow = 'hidden'
    return () => {
      document.removeEventListener('keydown', onKey)
      document.body.style.overflow = ''
    }
  }, [open, closePreview])

  useEffect(() => {
    if (!open || !path) return
    let cancelled = false
    setData(null)
    setDownloadUrl('')
    fetchPreview(path, filename).then((d) => {
      if (cancelled) {
        if (d.objectUrl) URL.revokeObjectURL(d.objectUrl)
        return
      }
      if (d.objectUrl) blobUrlRef.current = d.objectUrl
      // 下载与 docx/image 取字节统一走对象 URL（有），否则直连预览端点（文本类下载用）
      setDownloadUrl(d.objectUrl ?? `/api/v1/himate/files/preview?path=${encodeURIComponent(path)}`)
      setData(d)
    })
    return () => {
      cancelled = true
      if (blobUrlRef.current) {
        URL.revokeObjectURL(blobUrlRef.current)
        blobUrlRef.current = null
      }
    }
  }, [open, path, filename])

  if (!open) return null
  const displayName = data?.filename || filename

  return createPortal(
    <div className="file-preview" role="dialog" aria-modal="true" onClick={closePreview}>
      <div className="file-preview__panel" onClick={(e) => e.stopPropagation()}>
        <div className="file-preview__head">
          <span className="file-preview__name" title={path}>{displayName}</span>
          <div className="file-preview__actions">
            <a href={downloadUrl} download={displayName} className="file-preview__icon-btn" title="下载" aria-label="下载文件">
              ⤓
            </a>
            <button type="button" className="file-preview__icon-btn" onClick={closePreview} aria-label="关闭预览">✕</button>
          </div>
        </div>
        {data ? (
          <PreviewBody data={data} downloadUrl={downloadUrl} />
        ) : (
          <div className="file-preview__loading">加载中…</div>
        )}
      </div>
    </div>,
    document.body,
  )
}
