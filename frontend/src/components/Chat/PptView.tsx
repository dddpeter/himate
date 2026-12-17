import { useEffect, useState } from 'react'
import { fetchPreview } from './FilePreview'
import './PptView.scss'

/**
 * PPT/PPTX 渲染器：解析后端结构化 JSON（slides/shapes/runs）。
 *
 * <p>降级路线（soffice 缺席或转换失败）下的保底：文本按锚点坐标布局成幻灯片，
 * 字号按 shape 高度相对页高缩放，保留粗体/斜体/颜色/对齐。图片/图表不在降级路线内，
 * 文件可下载后看完整效果。
 */

interface PptRun {
  text: string
  size: number | null
  bold: boolean
  italic: boolean
  color: string | null
  align: string
}

interface PptShape {
  x: number
  y: number
  w: number
  h: number
  runs: PptRun[]
}

interface PptSlide {
  index: number
  shapes: PptShape[]
}

interface PptDoc {
  width: number
  height: number
  slides: PptSlide[]
  truncated: boolean
}

/** 相对页高基准字号：shape 高度映射到 pt，缩到 7pt-36pt 合理区间 */
function shapeFontPt(h: number, pageH: number): number {
  const ratio = h / pageH
  return Math.max(7, Math.min(36, Math.round(ratio * 540)))
}

export function PptView({ path, filename }: { path: string; filename: string }) {
  const [doc, setDoc] = useState<PptDoc | null>(null)
  const [error, setError] = useState('')
  const [active, setActive] = useState(0)
  const [fallbackReason, setFallbackReason] = useState<string | undefined>(undefined)

  useEffect(() => {
    let cancelled = false
    setDoc(null)
    setError('')
    fetchPreview(path, filename)
      .then((d) => {
        if (cancelled) return
        const j = JSON.parse(d.text ?? '{}') as PptDoc
        setFallbackReason(d.fallbackReason)
        if (!j.slides || !j.width || !j.height) {
          setError('演示文稿数据异常，可下载后本地打开')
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
        <p>演示文稿预览失败：{error}</p>
      </div>
    )
  }
  if (!doc) return <div className="file-preview__loading">加载演示文稿…</div>
  if (!doc.slides.length) return <div className="file-preview__empty">演示文稿没有可预览的文本内容</div>

  const slide = doc.slides[Math.min(active, doc.slides.length - 1)]
  // POI 坐标单位是 1/914400 英寸（EMU），转 CSS 百分比定位（相对页框）
  const toPercent = (v: number, total: number) => `${(v / total * 100).toFixed(2)}%`

  return (
    <div className="ppt-view">
      {fallbackReason === 'no-libreoffice' && (
        <div className="ppt-view__fallback">未检测到 LibreOffice，当前为降级预览，下载查看完整版式</div>
      )}
      {fallbackReason === 'convert-failed' && (
        <div className="ppt-view__fallback">LibreOffice 转换失败，当前为降级预览，下载查看完整版式</div>
      )}
      <div className="ppt-view__nav">
        <button
          type="button"
          className="ppt-view__navbtn"
          disabled={active <= 0}
          onClick={() => setActive(Math.max(0, active - 1))}
        >
          ‹ 上一页
        </button>
        <span className="ppt-view__counter">
          {active + 1} / {doc.slides.length}
        </span>
        <button
          type="button"
          className="ppt-view__navbtn"
          disabled={active >= doc.slides.length - 1}
          onClick={() => setActive(Math.min(doc.slides.length - 1, active + 1))}
        >
          下一页 ›
        </button>
      </div>
      <div
        className="ppt-view__stage"
        style={{ aspectRatio: `${doc.width} / ${doc.height}` }}
        data-page-index={slide.index}
      >
        {slide.shapes.map((shape, i) => (
          <div
            key={i}
            className="ppt-view__shape"
            style={{
              left: toPercent(shape.x, doc.width),
              top: toPercent(shape.y, doc.height),
              width: toPercent(shape.w, doc.width),
              height: toPercent(shape.h, doc.height),
              fontSize: `${shapeFontPt(shape.h, doc.height)}px`,
            }}
          >
            {shape.runs.map((run, j) => (
              <span
                key={j}
                className={`ppt-view__run ${run.bold ? 'ppt-view__run--bold' : ''}`}
                style={{
                  color: run.color ? `#${run.color}` : undefined,
                  fontStyle: run.italic ? 'italic' : undefined,
                  textAlign: run.align as 'left' | 'center' | 'right',
                }}
              >
                {run.text}
              </span>
            ))}
          </div>
        ))}
      </div>
      {doc.truncated && <div className="ppt-view__truncated">幻灯片页数较多，仅显示可读取的页面</div>}
    </div>
  )
}
