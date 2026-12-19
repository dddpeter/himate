import { useEffect, useRef, useState } from 'react'
import type { ReactNode } from 'react'
import SyntaxHighlighter from 'react-syntax-highlighter'
import { atelierForestDark, atelierForestLight } from 'react-syntax-highlighter/dist/esm/styles/hljs'
import { useThemeStore, resolveTheme } from '../../stores/themeStore'
import { openFilePreview, usePreviewStore } from '../../stores/previewStore'
import MarkdownContent from './MarkdownContent'
import { sanitizeSvg } from '../../utils/svgSanitize'
import { Icon } from './Sidebar'
import { PdfView } from './PdfView'
import { XlsxView } from './XlsxView'
import { PptView } from './PptView'
import { DocView } from './DocView'
import './FilePreview.scss'

/**
 * 文件预览共享渲染件：md / html / svg / docx / pdf / xlsx / ppt / doc / 文本·代码 /
 * 图片 / 二进制下载卡。
 * 原居中模态已退役，现在由 FileDock（聊天右侧 dock 面板）挂这些渲染件。
 *
 * <p>内容来自后端预览端点（原始字节 + X-File-Kind 分类头，路径白名单与读类文件工具
 * 同一套安全口径）。前端不预判格式，kind 头是唯一分发依据。
 *
 * <p>HTML 安全三件套：sandbox 刻意不含 allow-same-origin（opaque origin 读不到
 * cookie/storage），srcdoc + base href=about:srcdoc 防未信任文件借预览打带会话的 API。
 * SVG 沿用 DiagramBlock 的正则消毒后内联渲染。
 */

/** 1MB 文本展示上限：超出截断（语法高亮大文件会卡） */
export const TEXT_DISPLAY_LIMIT = 1024 * 1024

export type Kind =
  | 'markdown'
  | 'html'
  | 'svg'
  | 'image'
  | 'docx'
  | 'pdf'
  | 'xlsx'
  | 'ppt'
  | 'doc'
  | 'text'
  | 'binary'
  | 'directory'

/** Excel 行窗口大小（与后端 EXCEL_ROWS_PER_WINDOW 对齐，翻页步进用） */
export const EXCEL_ROW_WINDOW = 2000

/** 目录清单条目（后端单层列举，目录在前文件在后） */
export interface DirEntry {
  name: string
  kind: 'file' | 'directory'
  size?: number
  /** 创建时间（epoch 毫秒）；文件系统不提供时后端省略 */
  createdAt?: number
  /** 修改时间（epoch 毫秒） */
  modifiedAt?: number
}

export interface PreviewFetch {
  kind: Kind
  filename: string
  /** 预览目标的绝对路径（目录条目点击拼子路径导航用） */
  path?: string
  /** text/markdown/html/svg 的文本内容（超限已截断） */
  text?: string
  truncated?: boolean
  /** kind=directory：目录条目清单 */
  entries?: DirEntry[]
  /** 图片/binary 的本地对象 URL（图片展示与下载复用；卸载时释放） */
  objectUrl?: string
  error?: string
  /** ppt/doc 走结构化降级路线的原因（X-Preview-Fallback 头），undefined 表示非降级 */
  fallbackReason?: string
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

export async function fetchPreview(path: string, filename: string, from = 0): Promise<PreviewFetch> {
  const token = localStorage.getItem('himate.auth.token')
  const res = await fetch(`/api/v1/himate/files/preview?path=${encodeURIComponent(path)}&from=${from}`, {
    headers: token ? { Authorization: `Bearer ${token}` } : {},
  })
  if (res.status === 401) {
    localStorage.removeItem('himate.auth.token')
    window.dispatchEvent(new CustomEvent('himate:unauthorized'))
  }
  if (!res.ok) {
    let detail = `HTTP ${res.status}`
    try {
      const j = (await res.json()) as { error?: string }
      if (j?.error) detail = j.error
    } catch { /* 非 JSON 错误体 */ }
    return { kind: 'binary', path, filename, error: detail }
  }
  const kindHeader = res.headers.get('X-File-Kind') ?? 'binary'
  const fallbackHeader = res.headers.get('X-Preview-Fallback') ?? undefined
  // 服务端文本截断标（后端只读头部 1MB），前端 1MB 兜底切片逻辑保留
  const serverTruncated = res.headers.get('X-File-Truncated') === 'true'
  const kind: Kind = ([
    'markdown', 'html', 'svg', 'image', 'docx', 'pdf', 'xlsx', 'ppt', 'doc',
    'text', 'binary', 'directory',
  ] as const).includes(kindHeader as Kind)
    ? (kindHeader as Kind)
    : 'binary'
  if (kind === 'docx' || kind === 'image' || kind === 'binary' || kind === 'pdf') {
    // pdf：字节直接喂 pdf.js；docx/image/binary：本地对象 URL
    const blob = await res.blob()
    return { kind, path, filename, objectUrl: URL.createObjectURL(blob), fallbackReason: fallbackHeader }
  }
  const body = await res.text()
  if (kind === 'directory') {
    // 目录清单 JSON：path/entries/truncated（解析失败退空清单，不弹错误）
    let entries: DirEntry[] = []
    let truncated = false
    try {
      const j = JSON.parse(body) as { path?: string; entries?: DirEntry[]; truncated?: boolean }
      entries = j.entries ?? []
      truncated = j.truncated ?? false
      if (j.path) path = j.path
    } catch { /* 非 JSON 体退空清单 */ }
    return { kind, path, filename, entries, truncated }
  }
  const truncated = serverTruncated || body.length > TEXT_DISPLAY_LIMIT
  return { kind, path, filename, text: truncated ? body.slice(0, TEXT_DISPLAY_LIMIT) : body, truncated, fallbackReason: fallbackHeader }
}

/** 源码高亮的跳过阈值：react-syntax-highlighter 全量 AST 同步解析，64KB 以上明显卡顿——
 *  超限退纯文本 pre（滚动/复制照常，只丢配色），大文件预览不再阻塞主线程 */
const HIGHLIGHT_SKIP_LIMIT = 64 * 1024

/** 源码视图（渲染/源码切换的源码侧、text 类文件主体）：hljs 高亮随主题，行号常开、换行随全局偏好 */
function CodeSource({ code, ext, wrap }: { code: string; ext: string; wrap: boolean }) {
  const themePref = useThemeStore((s) => s.themePref)
  const systemDark = useThemeStore((s) => s.systemDark)
  const lightMode = resolveTheme(themePref, systemDark).startsWith('light')
  if (code.length > HIGHLIGHT_SKIP_LIMIT) {
    // 大文本降级：无高亮纯文本（Ponytail: 上限 64KB，虚拟滚动等真虚拟化方案等有卡顿投诉再加）
    return (
      <pre className="file-preview__plain-code" style={{ whiteSpace: wrap ? 'pre-wrap' : 'pre' }}>
        {code}
      </pre>
    )
  }
  return (
    <SyntaxHighlighter
      style={lightMode ? atelierForestLight : atelierForestDark}
      language={ext || 'text'}
      PreTag="div"
      showLineNumbers
      wrapLongLines={wrap}
      // 行号槽左右 padding/居中走库 prop（行内样式），类选择器只管字号与颜色，无需 !important
      lineNumberStyle={{ paddingRight: '6px', textAlign: 'center' }}
      customStyle={{
        margin: 0,
        minHeight: '100%',
        borderRadius: 0,
        fontSize: 'var(--preview-code-font-size, 13px)',
        fontFamily: 'var(--font-mono)',
        lineHeight: 1.7,
        background: 'var(--preview-code-bg, transparent)',
        border: 'none',
      }}
      codeTagProps={{ style: { textShadow: 'none' } }}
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
  // 分层修复（同 PdfView）：容器常驻挂载——若 loading 态条件返回，ref 永不挂载，
  // 渲染循环 await 后 ref.current 为 null 静默退出，状态永久死锁在「渲染中…」
  return (
    <div className="file-preview__docx-shell">
      {state === 'loading' && <div className="file-preview__loading">渲染中…</div>}
      {state === 'error' && <div className="file-preview__empty">Word 渲染失败，可下载后本地打开。</div>}
      <div ref={ref} className="file-preview__docx" />
    </div>
  )
}

/** 字节大小人话化（目录清单的文件列） */
function humanSize(n: number): string {
  if (n < 1024) return `${n} B`
  const units = ['KB', 'MB', 'GB', 'TB']
  let v = n
  let i = -1
  do {
    v /= 1024
    i++
  } while (v >= 1024 && i < units.length - 1)
  return `${v >= 100 ? Math.round(v) : Math.round(v * 10) / 10} ${units[i]}`
}

/** 时间戳人话化：目录清单的时间列（本地时区，分钟精度） */
function humanTime(ms?: number): string {
  if (typeof ms !== 'number' || !Number.isFinite(ms) || ms <= 0) return ''
  const d = new Date(ms)
  const p = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`
}

/** 目录清单渲染：条目可点击——子目录进下一层清单，文件进常规预览 */
function DirectoryListing({ data }: { data: PreviewFetch }) {
  const entries = data.entries ?? []
  const base = data.path ?? ''
  // 子项拼接跟随 base 的分隔符风格（Windows 反斜杠 / POSIX 斜杠），避免混用分隔符的路径在
  // 展示与后续按路径判重时形态漂移；Java 后端虽能容忍混用，但用户可见路径保持原生风格
  const join = (name: string) => {
    const sep = base.includes('\\') ? '\\' : '/'
    return base.endsWith('/') || base.endsWith('\\') ? base + name : base + sep + name
  }
  if (!entries.length) return <div className="file-preview__empty">（空目录）</div>
  return (
    <div className="file-preview__dir">
      {entries.map((e) => (
        <div
          key={`${e.kind}:${e.name}`}
          className={`file-preview__dir-row ${e.kind === 'directory' ? 'file-preview__dir-row--dir' : ''}`}
          data-tip={e.kind === 'directory' ? '打开目录' : '点击预览'}
          role="button"
          tabIndex={0}
          onClick={() => openFilePreview(join(e.name), e.name)}
          onKeyDown={(ev) => {
            if (ev.key === 'Enter' || ev.key === ' ') {
              ev.preventDefault()
              openFilePreview(join(e.name), e.name)
            }
          }}
        >
          <span className="file-preview__dir-icon" aria-hidden="true">{e.kind === 'directory' ? <Icon.Folder /> : <Icon.FileText />}</span>
          <span className="file-preview__dir-name">{e.name}</span>
          <span className="file-preview__dir-size">{e.kind === 'file' && typeof e.size === 'number' ? humanSize(e.size) : ''}</span>
          <span className="file-preview__dir-time" title="创建时间">{humanTime(e.createdAt)}</span>
          <span className="file-preview__dir-time" title="修改时间">{humanTime(e.modifiedAt)}</span>
          {e.kind === 'file' && (
            <span
              className="file-preview__dir-dl"
              role="button"
              tabIndex={-1}
              title="下载"
              aria-label={`下载 ${e.name}`}
              onClick={(ev) => {
                // 行本身是「打开预览」，下载图标独立：阻止冒泡避免误开预览
                ev.stopPropagation()
                void downloadEntry(join(e.name), e.name)
              }}
            >
              <Icon.Download />
            </span>
          )}
        </div>
      ))}
      {data.truncated && <div className="file-preview__truncated">条目过多，仅显示前 500 项</div>}
    </div>
  )
}

/** 目录清单里的文件下载：桌面壳=系统另存为对话框；网页=浏览器下载（复用预览字节链路） */
async function downloadEntry(path: string, filename: string): Promise<void> {
  try {
    if (isDesktopShell()) await saveAsViaDesktop(path, filename)
    else await downloadViaBrowser(path, filename)
  } catch {
    // 静默失败：清单行是快捷操作，失败不打断浏览（用户可点开文件再从工具条另存为）
  }
}

/** 剪贴板：clipboard API 优先，execCommand 兑底（WebView2 权限拒绝/老路径） */
async function copyText(text: string): Promise<boolean> {
  try {
    await navigator.clipboard.writeText(text)
    return true
  } catch {
    try {
      const ta = document.createElement('textarea')
      ta.value = text
      ta.style.position = 'fixed'
      ta.style.opacity = '0'
      document.body.appendChild(ta)
      ta.select()
      const ok = document.execCommand('copy')
      ta.remove()
      return ok
    } catch {
      return false
    }
  }
}

/** 预览主体（FileDock 各 tab 复用）：错误态 / 右下浮动工具簇（渲染·源码分段 + 复制/换行）/ 按格式分发 */
export function PreviewBody({ data, downloadUrl }: { data: PreviewFetch; downloadUrl: string }) {
  const [showSource, setShowSource] = useState(false)
  const [copied, setCopied] = useState(false)
  const copiedTimer = useRef<number | null>(null)
  const sourceWrap = usePreviewStore((s) => s.sourceWrap)
  const setSourceWrap = usePreviewStore((s) => s.setSourceWrap)

  // 卸载时清「已复制」回落定时器，避免对已卸载组件 setState
  useEffect(
    () => () => {
      if (copiedTimer.current !== null) window.clearTimeout(copiedTimer.current)
    },
    [],
  )

  if (data.error) {
    return (
      <div className="file-preview__empty">
        <p>{data.error}</p>
        <DownloadButton path={data.path} filename={data.filename} />
      </div>
    )
  }

  // 渲染/源码双模式的三类：markdown / html / svg；text 类常驻源码形态（只有复制/换行）
  const toggleable = data.kind === 'markdown' || data.kind === 'html' || data.kind === 'svg'
  const onCopy = () => {
    void copyText(data.text ?? '').then((ok) => {
      if (!ok) return
      setCopied(true)
      if (copiedTimer.current !== null) window.clearTimeout(copiedTimer.current)
      copiedTimer.current = window.setTimeout(() => setCopied(false), 1500)
    })
  }

  let body: ReactNode
  switch (data.kind) {
    case 'markdown':
      body = showSource
        ? <CodeSource code={data.text ?? ''} ext="markdown" wrap={sourceWrap} />
        : (
          <div className="file-preview__md">
            {data.truncated && <div className="file-preview__truncated">文件过大，仅渲染开头 1MB</div>}
            <MarkdownContent text={data.text ?? ''} className="message-text" />
          </div>
        )
      break
    case 'svg':
      body = showSource
        ? <CodeSource code={data.text ?? ''} ext="svg" wrap={sourceWrap} />
        : (
          <div className="file-preview__svg">
            {data.truncated && <div className="file-preview__truncated">文件过大，仅渲染开头 1MB（SVG 可能显示不完整）</div>}
            <div dangerouslySetInnerHTML={{ __html: sanitizeSvg(data.text ?? '') }} />
          </div>
        )
      break
    case 'html':
      body = showSource
        ? <CodeSource code={data.text ?? ''} ext="html" wrap={sourceWrap} />
        : (
          <>
            {data.truncated && <div className="file-preview__truncated">文件过大，仅渲染开头 1MB（HTML 可能显示不完整）</div>}
            <iframe
              title={data.filename}
              className="file-preview__html"
              srcDoc={isolateHtmlPreview(data.text ?? '')}
              sandbox={HTML_PREVIEW_SANDBOX}
            />
          </>
        )
      break
    case 'docx':
      body = <DocxView url={downloadUrl} />
      break
    case 'pdf':
      body = <PdfView url={downloadUrl} />
      break
    case 'xlsx':
      body = <XlsxView path={data.path ?? ''} filename={data.filename} />
      break
    case 'ppt':
      body = <PptView path={data.path ?? ''} filename={data.filename} />
      break
    case 'doc':
      body = <DocView path={data.path ?? ''} filename={data.filename} />
      break
    case 'directory':
      body = <DirectoryListing data={data} />
      break
    case 'image':
      body = <div className="file-preview__image"><img src={downloadUrl} alt={data.filename} /></div>
      break
    case 'text':
      body = (
        <div className="file-preview__text">
          {data.truncated && <div className="file-preview__truncated">文件过大，仅展示前 1MB</div>}
          <CodeSource code={data.text ?? ''} ext={extOf(data.filename)} wrap={sourceWrap} />
        </div>
      )
      break
    default:
      body = (
        <div className="file-preview__empty">
          <p>该格式暂不支持在线预览。</p>
          <DownloadButton path={data.path} filename={data.filename} />
        </div>
      )
  }

  return (
    <div className="file-preview__root">
      <div className="file-preview__body">{body}</div>
      {/* 工具条常驻：任何可预览文件都能另存为/下载（目录除外，无字节可存）；
          文本类叠加复制/换行，双模式类叠加渲染/源码切换 */}
      <div className="file-preview__bar">
        {(data.kind === 'text' || showSource) && (
            <>
              <button
                type="button"
                className="file-preview__bar-btn"
                data-tip="复制预览内容"
                onClick={onCopy}
              >
                {copied ? '已复制' : '复制'}
              </button>
              <button
                type="button"
                className={`file-preview__bar-btn ${sourceWrap ? 'file-preview__bar-btn--on' : ''}`}
                data-tip="自动换行"
                aria-pressed={sourceWrap}
                onClick={() => setSourceWrap(!sourceWrap)}
              >
                换行
              </button>
            </>
          )}
          {toggleable && (
            <div className="file-preview__seg" role="group" aria-label="渲染/源码切换">
              <button
                type="button"
                className={`file-preview__seg-btn ${!showSource ? 'file-preview__seg-btn--active' : ''}`}
                onClick={() => setShowSource(false)}
              >
                渲染
              </button>
              <button
                type="button"
                className={`file-preview__seg-btn ${showSource ? 'file-preview__seg-btn--active' : ''}`}
                onClick={() => setShowSource(true)}
              >
                源码
              </button>
            </div>
          )}
          <div className="file-preview__bar-save">
            <DownloadButton path={data.kind === 'directory' ? undefined : data.path} filename={data.filename} />
          </div>
      </div>
    </div>
  )
}

export function extOf(filename: string): string {
  const dot = filename.lastIndexOf('.')
  return dot < 0 || dot === filename.length - 1 ? '' : filename.slice(dot + 1).toLowerCase()
}

/** Tauri 壳注入的全局 API（withGlobalTauri，仅桌面壳有；只声明用到的 invoke） */
declare global {
  interface Window {
    /** 仅桌面壳注入（capabilities 对后端伺服来源放行 IPC）；普通浏览器无此字段 */
    __TAURI__?: {
      core: {
        invoke: <T = unknown>(cmd: string, args?: Record<string, unknown>) => Promise<T>
      }
    }
  }
}

/** 桌面壳检测：页面由后端伺服（http://127.0.0.1:18089 起），壳侧 capabilities 对这些来源
 *  放行 IPC 后 __TAURI__ 才会被注入——普通浏览器（网页入口）没有，据此分流下载行为。 */
export function isDesktopShell(): boolean {
  return typeof window.__TAURI__?.core.invoke === 'function'
}

/** 预览文件的完整字节（带鉴权；HTTP 错误抛人话信息）。与预览展示分开取：
 *  文本类展示只有头部 1MB，下载/另存为要完整字节（上限 32MB，服务端把关）。 */
async function fetchPreviewBlob(path: string): Promise<Blob> {
  const token = localStorage.getItem('himate.auth.token')
  const res = await fetch(`/api/v1/himate/files/preview?path=${encodeURIComponent(path)}`, {
    headers: token ? { Authorization: `Bearer ${token}` } : {},
  })
  if (res.status === 401) {
    localStorage.removeItem('himate.auth.token')
    window.dispatchEvent(new CustomEvent('himate:unauthorized'))
  }
  if (!res.ok) {
    let detail = `HTTP ${res.status}`
    try {
      const j = (await res.json()) as { error?: string }
      if (j?.error) detail = j.error
    } catch { /* 非 JSON 错误体 */ }
    throw new Error(detail)
  }
  return res.blob()
}

/** 网页端下载：带鉴权取字节 → blob 对象 URL → a[download] 触发浏览器保存。
 *  不再直挂端点 URL：锚点导航带不上 Authorization 头，AuthFilter 必 401，
 *  落盘的是错误 JSON 而不是文件（2026-12-09 用户报障「保证真实可以下载」）。 */
async function downloadViaBrowser(path: string, filename: string): Promise<void> {
  const blob = await fetchPreviewBlob(path)
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = filename
  a.click()
  // 延迟释放：下载从点击起异步读 blob，立即 revoke 会截断大文件
  window.setTimeout(() => URL.revokeObjectURL(url), 30_000)
}

/** 桌面端另存为：字节 base64 过 IPC → 壳弹系统「另存为」对话框 → 写入选定路径。
 *  见 desktop/src-tauri/src/main.rs 的 save_file_as；resolve null = 用户取消。 */
async function saveAsViaDesktop(path: string, filename: string): Promise<string | null> {
  const buf = new Uint8Array(await (await fetchPreviewBlob(path)).arrayBuffer())
  // btoa 分块编码：一次性 String.fromCharCode(...buf) 大文件会栈溢出
  let binary = ''
  for (let i = 0; i < buf.length; i += 0x8000) {
    binary += String.fromCharCode(...buf.subarray(i, i + 0x8000))
  }
  const tauri = window.__TAURI__
  if (!tauri) {
    throw new Error('未检测到桌面壳环境')
  }
  const saved = await tauri.core.invoke<string | null>('save_file_as', {
    fileBase64: btoa(binary),
    fileName: filename,
  })
  return saved ?? null
}

/** 预览下载按钮（入口分流）：桌面壳=系统另存为对话框；网页=浏览器下载。
 *  字节一律从预览端点带鉴权现取，保证拿到的是真实文件而非 401 错误体。 */
function DownloadButton({ path, filename }: { path?: string; filename: string }) {
  const [state, setState] = useState<'idle' | 'busy' | 'error'>('idle')
  const [errMsg, setErrMsg] = useState('')
  const desktop = isDesktopShell()
  if (!path) return null
  const onClick = () => {
    setState('busy')
    setErrMsg('')
    const job = desktop ? saveAsViaDesktop(path, filename) : downloadViaBrowser(path, filename)
    job
      .then(() => setState('idle'))
      .catch((e: unknown) => {
        setState('error')
        setErrMsg(e instanceof Error ? e.message : String(e))
      })
  }
  return (
    <div className="file-preview__download">
      <button
        type="button"
        className="file-preview__download-btn"
        disabled={state === 'busy'}
        onClick={onClick}
      >
        {desktop
          ? state === 'busy' ? '保存中…' : '另存为…'
          : state === 'busy' ? '下载中…' : '下载'}
      </button>
      {state === 'error' && <p className="file-preview__download-error">{errMsg}</p>}
    </div>
  )
}
