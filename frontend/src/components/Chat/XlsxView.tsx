import { useEffect, useRef, useState } from 'react'
import { fetchPreview, EXCEL_ROW_WINDOW } from './FilePreview'
import './XlsxView.scss'

/**
 * XLSX 渲染器：解析后端结构化 JSON（sheets/rows），工作表切换 + 行窗口翻页。
 *
 * <p>翻页自管理：首屏拉 from=0，表格底部哨兵进入视口且 hasMore 时自动拉下一页，
 * 按同名 sheet 合并 rows（窗口从 0 起每次步进 EXCEL_ROW_WINDOW，纯追加即可）。
 * 取数走共享 fetchPreview（带鉴权），与 dock 首拉同口径。
 */

interface XlsxSheet {
  name: string
  from: number
  rows: string[][]
  totalRows: number
  hasMore: boolean
  nextFrom: number
  colsTruncated: boolean
}

/** 列号：0→A、25→Z、26→AA（Excel 同款 1 基列号转字母） */
function colLabel(index: number): string {
  let n = index + 1
  let s = ''
  do {
    s = String.fromCharCode(64 + ((n - 1) % 26) + 65) + s
    n = Math.floor((n - 1) / 26)
  } while (n > 0)
  return s
}

export function XlsxView({ path, filename }: { path: string; filename: string }) {
  const [sheets, setSheets] = useState<XlsxSheet[]>([])
  const [active, setActive] = useState(0)
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState('')
  const [loadingMore, setLoadingMore] = useState(false)
  const fromRef = useRef(0)
  const sentinelRef = useRef<HTMLDivElement>(null)
  const busyRef = useRef(false)

  useEffect(() => {
    let cancelled = false
    setLoading(true)
    setError('')
    fromRef.current = 0
    fetchPreview(path, filename, 0)
      .then((d) => {
        if (cancelled) return
        const j = JSON.parse(d.text ?? '{"sheets":[]}') as { sheets?: XlsxSheet[] }
        setSheets(j.sheets ?? [])
        setLoading(false)
      })
      .catch((e: unknown) => {
        if (!cancelled) {
          setError(e instanceof Error ? e.message : String(e))
          setLoading(false)
        }
      })
    return () => {
      cancelled = true
    }
  }, [path, filename])

  /** 合并下一页：同名 sheet 的 rows 追加（窗口步进保证不重叠），其余按新页顺序 */
  const loadMore = () => {
    if (busyRef.current) return
    const next = fromRef.current + EXCEL_ROW_WINDOW
    busyRef.current = true
    setLoadingMore(true)
    fetchPreview(path, filename, next)
      .then((d) => {
        const incoming = (JSON.parse(d.text ?? '{"sheets":[]}') as { sheets?: XlsxSheet[] }).sheets ?? []
        fromRef.current = next
        setSheets((old) =>
          incoming.map((ns) => {
            const prev = old.find((o) => o.name === ns.name)
            return prev ? { ...ns, rows: [...prev.rows, ...ns.rows] } : ns
          }),
        )
      })
      .catch(() => { /* 翻页失败保留已加载内容，下次滚动再试 */ })
      .finally(() => {
        busyRef.current = false
        setLoadingMore(false)
      })
  }

  // 底部哨兵：进入视口且还有更多行时自动续拉（挂载后观察，切换工作表不重置）
  useEffect(() => {
    const el = sentinelRef.current
    if (!el) return
    const io = new IntersectionObserver((entries) => {
      if (entries[0].isIntersecting) loadMore()
    }, { rootMargin: '200px' })
    io.observe(el)
    return () => io.disconnect()
  })

  if (loading) return <div className="file-preview__loading">加载表格…</div>
  if (error) {
    return (
      <div className="file-preview__empty">
        <p>表格加载失败：{error}</p>
      </div>
    )
  }
  if (!sheets.length) return <div className="file-preview__empty">该文件没有可预览的工作表</div>

  const sheet = sheets[Math.min(active, sheets.length - 1)]
  const hasMore = sheet.hasMore && fromRef.current < sheet.totalRows

  return (
    <div className="xlsx-view">
      <div className="xlsx-view__sheetbar" role="tablist">
        {sheets.map((s, i) => (
          <button
            key={s.name}
            type="button"
            role="tab"
            aria-selected={i === active}
            className={`xlsx-view__sheetbtn ${i === active ? 'xlsx-view__sheetbtn--active' : ''}`}
            onClick={() => setActive(i)}
          >
            {s.name}
          </button>
        ))}
      </div>
      <div className="xlsx-view__scroll">
        <table className="xlsx-view__table">
          <thead>
            <tr>
              <th className="xlsx-view__corner" aria-label="行号列" />
              <th className="xlsx-view__colhead" aria-label="列号">{colLabel(0)}</th>
            </tr>
          </thead>
          <tbody>
            {sheet.rows.map((row, r) => (
              <tr key={r}>
                <td className="xlsx-view__rownum">{sheet.from + r + 1}</td>
                {row.map((cell, c) => (
                  <td
                    key={c}
                    className={`xlsx-view__cell ${cell === '' ? 'xlsx-view__cell--empty' : ''}`}
                  >
                    {cell}
                  </td>
                ))}
              </tr>
            ))}
          </tbody>
        </table>
        {sheet.colsTruncated && <div className="xlsx-view__truncated">列数过多，仅显示前 64 列</div>}
        {hasMore && <div ref={sentinelRef} className="xlsx-view__more">{loadingMore ? '加载更多行…' : '滚动到底部加载更多'}</div>}
        {!hasMore && sheet.rows.length > 0 && <div className="xlsx-view__end">共 {sheet.totalRows} 行，已全部加载</div>}
      </div>
    </div>
  )
}
