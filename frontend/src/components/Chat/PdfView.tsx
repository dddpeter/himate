import { useEffect, useRef, useState } from 'react'
import './PdfView.scss'

/**
 * PDF 渲染器：pdf.js 动态 import（照 DiagramBlock 的 mermaid 懒加载模式，不进主包）。
 * worker / cmaps / standard_fonts 走 vite 静态拷贝的 /pdf-js/**（见 vite.config.ts），
 * 桌面壳内嵌 jar 静态路由直接伺服，开发态 vite dev 中间件同样可取。
 *
 * <p>逐页 canvas 渲染 + TextLayer 文本层覆盖（文本层可选择复制，容器 pointer-events
 * 不拦截子元素）。卸载/换文件时取消进行中的渲染任务，避免脏画到已卸载 canvas。
 */

/** 资源基础路径（BASE_URL 恒以 / 结尾，桌面壳与 dev 都对） */
function pdfAssetBase(): string {
  const base = import.meta.env.BASE_URL || '/'
  return base.endsWith('/') ? base : base + '/'
}

export function PdfView({ url }: { url: string }) {
  const wrapRef = useRef<HTMLDivElement>(null)
  const [state, setState] = useState<'loading' | 'ok' | 'error'>('loading')
  const [errMsg, setErrMsg] = useState('')

  useEffect(() => {
    let cancelled = false
    const pdfTasks: Array<{ cancel: () => void }> = []

    ;(async () => {
      try {
        const pdfjs = await import('pdfjs-dist')
        const base = pdfAssetBase()
        pdfjs.GlobalWorkerOptions.workerSrc = base + 'pdf-js/pdf.worker.min.mjs'
        const doc = await pdfjs.getDocument({
          url,
          cMapUrl: base + 'pdf-js/cmaps/',
          cMapPacked: true,
          standardFontDataUrl: base + 'pdf-js/standard_fonts/',
        }).promise
        if (cancelled || !wrapRef.current) return
        const container = wrapRef.current
        container.replaceChildren()
        const dpr = Math.max(1, Math.min(window.devicePixelRatio || 1, 2.5))
        for (let i = 1; i <= doc.numPages; i++) {
          if (cancelled || !wrapRef.current) return
          const page = await doc.getPage(i)
          const baseVp = page.getViewport({ scale: 1 })
          // 页面按容器宽度缩放，但限制单页最大渲染宽度（超宽表/图纸不无限拉伸）
          const containerWidth = wrapRef.current.clientWidth || 600
          const scale = Math.min(containerWidth / baseVp.width, 2.5)
          const viewport = page.getViewport({ scale })

          const pageDiv = document.createElement('div')
          pageDiv.className = 'pdf-view__page'
          pageDiv.style.width = `${viewport.width}px`

          const canvas = document.createElement('canvas')
          canvas.className = 'pdf-view__canvas'
          canvas.width = Math.floor(viewport.width * dpr)
          canvas.height = Math.floor(viewport.height * dpr)
          canvas.style.width = `${viewport.width}px`
          canvas.style.height = `${viewport.height}px`
          const ctx = canvas.getContext('2d')
          if (ctx) {
            ctx.scale(dpr, dpr)
            const task = page.render({ canvasContext: ctx, viewport })
            pdfTasks.push(task)
            await task.promise
          }

          // 文本层：覆盖 canvas，字号按 viewport 缩放映射；容器不拦截，文字可选可复制
          const textDiv = document.createElement('div')
          textDiv.className = 'pdf-view__text-layer'
          textDiv.style.width = `${viewport.width}px`
          textDiv.style.height = `${viewport.height}px`
          const textContent = await page.getTextContent()
          const textLayer = new pdfjs.TextLayer({
            textContentSource: textContent,
            container: textDiv,
            viewport,
          })
          pdfTasks.push(textLayer)
          await textLayer.render()

          pageDiv.append(canvas, textDiv)
          container.appendChild(pageDiv)
        }
        if (!cancelled) setState('ok')
      } catch (e) {
        if (!cancelled) {
          setErrMsg(e instanceof Error ? e.message : String(e))
          setState('error')
        }
      }
    })()

    return () => {
      cancelled = true
      pdfTasks.forEach((t) => {
        try {
          t.cancel()
        } catch { /* 已结束的任务取消抛错可忽略 */ }
      })
      pdfTasks.length = 0
    }
  }, [url])

  // 渲染容器与 React 状态解耦：canvas 由渲染循环命令式追加，React 只管 loading/error
  // 提示层。提示若放进 ref 容器，replaceChildren 会清掉 React 管理的节点，
  // 后续 setState 卸载时 removeChild 抛 NotFoundError 崩掉整个组件树。
  return (
    <div className="pdf-view">
      {state === 'loading' && <div className="file-preview__loading">渲染中…</div>}
      {state === 'error' && (
        <div className="file-preview__empty">
          <p>PDF 渲染失败：{errMsg || '文件可能已损坏或加密'}</p>
          <p className="pdf-view__hint">可下载后用本地阅读器打开。</p>
        </div>
      )}
      <div ref={wrapRef} className="pdf-view__pages" />
    </div>
  )
}
