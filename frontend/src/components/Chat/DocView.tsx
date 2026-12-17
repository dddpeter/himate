import { useEffect, useState } from 'react'
import { fetchPreview } from './FilePreview'
import './DocView.scss'

/**
 * DOC（legacy）渲染器：解析后端结构化 JSON（paragraphs/runs）。
 *
 * <p>soffice 缺席/转换失败时的保底：段落级文本渲染，保留粗体/斜体/字号/对齐。
 * 注意这是文本降级，不是完整版式（表格/图片不在此路线），文件可下载后用 Word 查看。
 */

interface DocRun {
  text: string
  bold: boolean
  italic: boolean
  size: number
  color: string | null
}

interface DocParagraph {
  align: string
  runs: DocRun[]
}

interface DocDoc {
  paragraphs: DocParagraph[]
  truncated: boolean
}

export function DocView({ path, filename }: { path: string; filename: string }) {
  const [doc, setDoc] = useState<DocDoc | null>(null)
  const [error, setError] = useState('')
  const [fallbackReason, setFallbackReason] = useState<string | undefined>(undefined)

  useEffect(() => {
    let cancelled = false
    setDoc(null)
    setError('')
    fetchPreview(path, filename)
      .then((d) => {
        if (cancelled) return
        const j = JSON.parse(d.text ?? '{}') as DocDoc
        setFallbackReason(d.fallbackReason)
        if (!Array.isArray(j.paragraphs)) {
          setError('Word 文档数据异常，可下载后本地打开')
          return
        }
        setDoc(j)
      })
      .catch((e: unknown) => {
        if (!cancelled) setError(e instanceof Error ? e.message : String(e))
      })
    return () => {
      cancelled = true
    }
  }, [path, filename])

  if (error) {
    return (
      <div className="file-preview__empty">
        <p>Word 文档预览失败：{error}</p>
      </div>
    )
  }
  if (!doc) return <div className="file-preview__loading">加载文档…</div>

  return (
    <div className="doc-view">
      {fallbackReason === 'no-libreoffice' && (
        <div className="doc-view__fallback">未检测到 LibreOffice，当前为降级预览，下载查看完整版式</div>
      )}
      {fallbackReason === 'convert-failed' && (
        <div className="doc-view__fallback">LibreOffice 转换失败，当前为降级预览，下载查看完整版式</div>
      )}
      <div className="doc-view__page">
        {doc.paragraphs.map((p, i) => (
          <p
            key={i}
            className="doc-view__para"
            style={{ textAlign: p.align as 'left' | 'center' | 'right' }}
          >
            {p.runs.map((run, j) => (
              <span
                key={j}
                className={`doc-view__run ${run.bold ? 'doc-view__run--bold' : ''}`}
                style={{
                  fontStyle: run.italic ? 'italic' : undefined,
                  fontSize: run.size ? `${run.size}pt` : undefined,
                  color: run.color ? `#${run.color}` : undefined,
                }}
              >
                {run.text}
              </span>
            ))}
          </p>
        ))}
      </div>
      {doc.truncated && (
        <div className="doc-view__truncated">文档内容较长，仅显示前一部分，可下载后查看全文</div>
      )}
    </div>
  )
}
