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

/** 选区格坐标（含行列号表头格：-1 = 行号列/列号行，Excel 同款） */
interface CellPos {
  row: number
  col: number
}

/** 列号：0→A、25→Z、26→AA（Excel 同款 1 基列号转字母）。65='A'，先前误写 64+n+65=129 落控制区渲染成豆腐块 */
function colLabel(index: number): string {
  let n = index + 1
  let s = ''
  do {
    s = String.fromCharCode(65 + ((n - 1) % 26)) + s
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

  // ===== Excel 式选区（只读不编辑）：anchor=单击锚点，focus=当前格，Shift 点选区域 =====
  const [sel, setSel] = useState<{ anchor: CellPos; focus: CellPos } | null>(null)
  const [copied, setCopied] = useState('') // 提示文案（空串=不显示浮条）
  const copyTimerRef = useRef<number | null>(null)

  /** 浮出复制提示，2 秒自动消失（连续复制重置计时器，防旧计时提前收走新提示） */
  const flashCopied = (msg: string) => {
    if (copyTimerRef.current !== null) window.clearTimeout(copyTimerRef.current)
    setCopied(msg)
    copyTimerRef.current = window.setTimeout(() => setCopied(''), 2000)
  }

  /** 点行号选整行 / 点列号选整列（表头格以 -1 参与区间，Excel 同款） */
  const selectCell = (row: number, col: number, shift: boolean) => {
    setCopied('')
    if (shift && sel) {
      setSel({ anchor: sel.anchor, focus: { row, col } }) // Shift：锚点不动，扩到当前格
    } else {
      setSel({ anchor: { row, col }, focus: { row, col } })
    }
  }

  // 切换工作表清选区（sheet 索引变化即清，避免跨表残留高亮）
  useEffect(() => {
    setSel(null)
    setCopied('')
  }, [active])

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

  // ===== Ctrl+C 复制选区（TSV：行换行、列制表符，贴回 Excel/Numbers/表格即还原）=====
  /** 选区覆盖的行列区间（表头格 -1 参与后整行/整列，钳到实际数据范围） */
  const selRange = (s: { anchor: CellPos; focus: CellPos }, rows: string[][]) => {
    const r0 = Math.max(0, Math.min(s.anchor.row, s.focus.row))
    const r1 = Math.min(rows.length - 1, Math.max(s.anchor.row, s.focus.row))
    const maxCol = rows.reduce((m, r) => Math.max(m, r.length), 0)
    const c0 = Math.max(0, Math.min(s.anchor.col, s.focus.col))
    const c1 = Math.min(maxCol - 1, Math.max(s.anchor.col, s.focus.col))
    return r0 <= r1 && c0 <= c1 ? { r0, r1, c0, c1 } : null
  }

  const copySelection = (rows: string[][]) => {
    if (!sel) return
    const rg = selRange(sel, rows)
    if (!rg) return
    const lines: string[] = []
    for (let r = rg.r0; r <= rg.r1; r++) {
      const cells: string[] = []
      for (let c = rg.c0; c <= rg.c1; c++) cells.push(rows[r]?.[c] ?? '')
      lines.push(cells.join('\t'))
    }
    navigator.clipboard
      .writeText(lines.join('\n'))
      .then(() => flashCopied(`已复制 ${rg.r1 - rg.r0 + 1}行×${rg.c1 - rg.c0 + 1}列，可粘贴到 Excel`))
      .catch(() => { /* 剪贴板权限被拒：忽略，用户可手动框选文本 */ })
  }

  // keydown 闭包需要最新 sel/sheet：把 sheet 数据挂 ref，避免每选一格重挂监听
  const sheetsRef = useRef(sheets)
  sheetsRef.current = sheets
  const selRef = useRef(sel)
  selRef.current = sel

  /** 选中即复制：数据格单击 = 选格 + 复制该格内容（TSV 单值）；Shift 扩选不复制（Excel 手感） */
  const clickCopyCell = (r: number, c: number, shift: boolean) => {
    selectCell(r, c, shift)
    if (shift) return
    const sheet = sheetsRef.current[Math.min(active, sheetsRef.current.length - 1)]
    const text = sheet?.rows[r]?.[c] ?? ''
    navigator.clipboard
      .writeText(text)
      .then(() => flashCopied(text ? `已复制：${text.length > 24 ? `${text.slice(0, 24)}…` : text}` : '空单元格'))
      .catch(() => { /* 剪贴板权限被拒：忽略 */ })
  }

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if ((e.ctrlKey || e.metaKey) && (e.key === 'c' || e.key === 'C')) {
        const s = selRef.current
        const sheet = sheetsRef.current[Math.min(active, sheetsRef.current.length - 1)]
        if (s && sheet) {
          e.preventDefault()
          copySelection(sheet.rows)
        }
      }
    }
    document.addEventListener('keydown', onKey)
    return () => document.removeEventListener('keydown', onKey)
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
  /** 列头数量：取已加载行的最大列数（空表 0；行数组各行等宽，Math.max 兜不同步的尾行） */
  const colCount = sheet.rows.reduce((m, r) => Math.max(m, r.length), 0)

  // ===== 选区派生：高亮判定（渲染期计算，Shift 点选即时重算）=====
  /** 数据格 (r,c) 是否在选区内（表头 -1 的轴视为全选该轴） */
  const inSel = (r: number, c: number) => {
    if (!sel) return false
    const rA = sel.anchor.row, rF = sel.focus.row
    const cA = sel.anchor.col, cF = sel.focus.col
    const rowHit = rA === -1 || rF === -1 ? true : r >= Math.min(rA, rF) && r <= Math.max(rA, rF)
    const colHit = cA === -1 || cF === -1 ? true : c >= Math.min(cA, cF) && c <= Math.max(cA, cF)
    return rowHit && colHit
  }
  const isFullColSel = !!sel && (sel.anchor.col === -1 || sel.focus.col === -1) && sel.anchor.row === -1 && sel.focus.row === -1
  /** 行列号表头格高亮：整行/整列选中（对应轴被选满） */
  const rowHeadSel = (r: number) => !!sel && inSel(r, -2) && (sel.anchor.col === -1 || sel.focus.col === -1)
  const colHeadSel = (c: number) => !!sel && inSel(-2, c) && (sel.anchor.row === -1 || sel.focus.row === -1)

  /** 行高拖拽已移除（师兄 2026-12-17 定案）：行高回归内容自适应 */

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
          <colgroup>
            <col className="xlsx-view__rowcol" />
            {Array.from({ length: colCount }, (_, i) => (
              <col key={i} />
            ))}
          </colgroup>
          <thead>
            <tr>
              <th
                className={`xlsx-view__corner ${isFullColSel ? 'xlsx-view__head--sel' : ''}`}
                aria-label="全选"
                onClick={() => selectCell(-1, -1, false)}
              />
              {Array.from({ length: colCount }, (_, i) => (
                <th
                  key={i}
                  className={`xlsx-view__colhead ${colHeadSel(i) ? 'xlsx-view__head--sel' : ''}`}
                  onClick={(e) => selectCell(-1, i, e.shiftKey)}
                >
                  {colLabel(i)}
                </th>
              ))}
            </tr>
          </thead>
          <tbody>
            {sheet.rows.map((row, r) => (
              <tr key={r}>
                <td
                  className={`xlsx-view__rownum ${rowHeadSel(r) ? 'xlsx-view__head--sel' : ''}`}
                  onClick={(e) => selectCell(r, -1, e.shiftKey)}
                >
                  {sheet.from + r + 1}
                </td>
                {row.map((cell, c) => (
                  <td
                    key={c}
                    className={[
                      'xlsx-view__cell',
                      cell === '' ? 'xlsx-view__cell--empty' : '',
                      inSel(r, c) ? 'xlsx-view__cell--sel' : '',
                      sel && sel.focus.row === r && sel.focus.col === c ? 'xlsx-view__cell--focus' : '',
                    ].filter(Boolean).join(' ')}
                    onClick={(e) => clickCopyCell(r, c, e.shiftKey)}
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
      {copied && <div className="xlsx-view__copied" role="status">{copied}</div>}
    </div>
  )
}
