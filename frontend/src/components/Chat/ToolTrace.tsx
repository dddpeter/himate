import { useEffect, useMemo, useState } from 'react'
import { useChatStore } from '../../stores/chatStore'
import { settleShellConfirm } from '../../api/client'
import { summarizeToolCall, formatToolDuration } from '../../utils/toolSummary'
import { openFilePreview } from '../../stores/previewStore'
import type { RoundStat, ToolCall, ToolProgress } from '../../types'
import './ToolTrace.css'

/** 可预览的文件类工具（与后端 FileTools 的 @Tool 方法名对齐） */
const PREVIEWABLE_TOOLS = new Set(['readFile', 'writeFile', 'editFile'])

/** 可预览扩展名（与后端 FilePreviewController.kindOf 对齐） */
const PREVIEWABLE_EXTS = new Set([
  'md', 'markdown', 'html', 'htm', 'svg', 'png', 'jpg', 'jpeg', 'gif', 'webp', 'bmp', 'ico',
  'docx', 'txt', 'log', 'json', 'xml', 'yml', 'yaml', 'csv', 'ini', 'conf',
  'java', 'kt', 'ts', 'tsx', 'js', 'jsx', 'py', 'go', 'rs', 'c', 'h', 'cpp',
  'cs', 'sh', 'bat', 'ps1', 'sql', 'css', 'toml', 'properties', 'gradle',
])

/** 从文件类工具的 input JSON 里取可预览的 path；不可预览返回 null */
function previewablePathOf(name: string, input?: string): string | null {
  if (!input || !PREVIEWABLE_TOOLS.has(name)) return null
  try {
    const parsed = JSON.parse(input) as { path?: unknown }
    if (typeof parsed.path !== 'string' || !parsed.path) return null
    const dot = parsed.path.lastIndexOf('.')
    const ext = dot < 0 ? '' : parsed.path.slice(dot + 1).toLowerCase()
    return PREVIEWABLE_EXTS.has(ext) ? parsed.path : null
  } catch {
    return null
  }
}

// ==================== edit 类工具的红绿 diff 视图（借鉴 pi：diff 只进 UI 不回模型） ====================

interface EditPair {
  oldText: string
  newText: string
}

/** 从 editFile（扁平 old_text/new_text）与 editFileBatch（edits_json 数组）的 input 里解析替换对 */
function editDiffPairsOf(name: string, input?: string): EditPair[] {
  if (!input) return []
  try {
    const parsed = JSON.parse(input) as { old_text?: unknown; new_text?: unknown; edits_json?: unknown }
    if (name === 'editFile' && typeof parsed.old_text === 'string') {
      return [{ oldText: parsed.old_text, newText: typeof parsed.new_text === 'string' ? parsed.new_text : '' }]
    }
    if (name === 'editFileBatch' && typeof parsed.edits_json === 'string') {
      const arr = JSON.parse(parsed.edits_json) as Array<{ old_text?: unknown; new_text?: unknown }>
      return arr
        .filter((e) => typeof e?.old_text === 'string')
        .map((e) => ({ oldText: e.old_text as string, newText: typeof e.new_text === 'string' ? e.new_text : '' }))
    }
    return []
  } catch {
    return []
  }
}

/** 逐行着色的 diff 块：旧内容红删、新内容绿加 */
function EditDiff({ input }: { input?: string }) {
  const pairs = editDiffPairsOf('', input)
  return (
    <div className="tool-trace__diff" aria-label="修改内容 diff">
      {pairs.map((pair, i) => (
        <div key={i} className="tool-trace__diff-pair">
          {pairs.length > 1 && <span className="tool-trace__diff-no">第 {i + 1} 处</span>}
          {pair.oldText.split('\n').map((line, j) => (
            <div key={`d${j}`} className="tool-trace__diff-line tool-trace__diff-line--del">{line || ' '}</div>
          ))}
          {pair.newText.split('\n').map((line, j) => (
            <div key={`a${j}`} className="tool-trace__diff-line tool-trace__diff-line--add">{line || ' '}</div>
          ))}
        </div>
      ))}
    </div>
  )
}

/** 单条待确认操作：说明 + 允许/拒绝。回执后按钮变灰，等服务端继续。 */
function ConfirmBox({ messageId, toolId, confirm }: {
  messageId: string
  toolId: string
  confirm: NonNullable<ToolCall['confirm']>
}) {
  const sessionId = useChatStore((s) => s.sessionId)
  const updateToolCall = useChatStore((s) => s.updateToolCall)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const disabled = busy || confirm.settled

  const settle = async (approve: boolean) => {
    setBusy(true)
    setError(null)
    const res = await settleShellConfirm(confirm.confirmId, approve)
    setBusy(false)
    if (!res.ok) {
      // 多半是超时/已被别处回执：提示一下，工具那边会自己收尾
      setError(res.error ?? '回执失败')
      return
    }
    updateToolCall(messageId, toolId, { confirm: { ...confirm, settled: true } }, sessionId)
  }

  return (
    <div className="tool-trace__confirm" role="alertdialog" aria-label="确认敏感操作">
      <div className="tool-trace__confirm-text">
        <span className="tool-trace__confirm-badge">需要确认</span>
        {/* 服务端的 description 已带动词（如「修改敏感文件：xxx」），这里不再重复造句 */}
        <code className="tool-trace__confirm-target">{confirm.description}</code>
      </div>
      <div className="tool-trace__confirm-actions">
        <button
          type="button"
          className="tool-trace__btn tool-trace__btn--allow"
          disabled={disabled}
          onClick={() => settle(true)}
        >
          {busy ? '提交中…' : confirm.settled ? '已允许' : '允许'}
        </button>
        <button
          type="button"
          className="tool-trace__btn tool-trace__btn--deny"
          disabled={disabled}
          onClick={() => settle(false)}
        >
          {confirm.settled ? '已拒绝' : '拒绝'}
        </button>
      </div>
      {error && <div className="tool-trace__confirm-error">{error}</div>}
    </div>
  )
}

/** 原始输入/输出折叠块：短文本直接展开，长文本默认收起（点按展开），排障时看全量。 */
function CollapsibleIO({ kind, text }: { kind: 'in' | 'out'; text: string }) {
  const [expanded, setExpanded] = useState(text.length <= 400)
  if (!expanded) {
    return (
      <button
        type="button"
        className={`tool-trace__io-toggle tool-trace__io-toggle--${kind}`}
        onClick={() => setExpanded(true)}
      >
        {kind === 'in' ? '展开原始输入' : '展开原始输出'}（{text.length} 字符）
      </button>
    )
  }
  return (
    <>
      <pre className={`tool-trace__io tool-trace__io--${kind}`}>{text}</pre>
      {text.length > 400 && (
        <button type="button" className="tool-trace__io-toggle" onClick={() => setExpanded(false)}>
          收起
        </button>
      )}
    </>
  )
}

/** 按轮分组：无轮次标注的旧消息归入第 1 组（不渲染组头）。 */
function groupByRound(toolCalls: ToolCall[]): { round: number | null; items: { tc: ToolCall; idx: number }[] }[] {
  const groups: { round: number | null; items: { tc: ToolCall; idx: number }[] }[] = []
  toolCalls.forEach((tc, idx) => {
    const round = tc.round ?? null
    const tail = groups[groups.length - 1]
    if (tail && tail.round === round) {
      tail.items.push({ tc, idx })
      return
    }
    groups.push({ round, items: [{ tc, idx }] })
  })
  return groups
}

/** 轮小计（round_stat）：「12.4k→3.2k tok · 8.2s」；token 缺省时只显示耗时。 */
function formatRoundStat(stat: RoundStat | undefined): string | null {
  if (!stat) return null
  const parts: string[] = []
  if (stat.inputTokens != null || stat.outputTokens != null) {
    const fmt = (n?: number) => (n == null ? '-' : n >= 1000 ? `${(n / 1000).toFixed(1)}k` : String(n))
    parts.push(`${fmt(stat.inputTokens)}→${fmt(stat.outputTokens)} tok`)
  }
  const dur = formatToolDuration(stat.durationMs)
  if (dur) parts.push(dur)
  return parts.length ? parts.join(' · ') : null
}

export default function ToolTrace({ messageId, toolCalls, progress, roundStats }: {
  messageId: string
  toolCalls: ToolCall[]
  progress?: ToolProgress
  roundStats?: RoundStat[]
}) {
  // 默认折叠只留概要（工具名序列），点开展开全部细节；有待确认的敏感操作时自动弹出
  const [open, setOpen] = useState(false)
  const groups = groupByRound(toolCalls)
  const multiRound = groups.some((g) => g.round != null)
  // 折叠态概要：工具名顿号连接，超长截断（全文在 title 提示里）
  const namesSummary = useMemo(() => toolCalls.map((tc) => tc.name).join('、'), [toolCalls])
  useEffect(() => {
    // 确认卡（允许/拒绝按钮）在展开区里：折叠时收不到用户回执，必须自动弹出
    if (toolCalls.some((tc) => tc.confirm && tc.status === 'running')) {
      setOpen(true)
    }
  }, [toolCalls])

  return (
    <div className="tool-trace">
      <button
        type="button"
        className="tool-trace__header"
        onClick={() => setOpen((v) => !v)}
      >
        <span className="tool-trace__icon">
          <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
            <path d="M14.7 6.3a1 1 0 0 0 0 1.4l1.6 1.6a1 1 0 0 0 1.4 0l3.77-3.77a6 6 0 0 1-7.94 7.94l-6.91 6.91a2.12 2.12 0 0 1-3-3l6.91-6.91a6 6 0 0 1 7.94-7.94l-3.76 3.76z" />
          </svg>
        </span>
        <span>工具调用 ({toolCalls.length})</span>
        {!open && namesSummary && (
          <span className="tool-trace__names" title={namesSummary}>
            {namesSummary.length > 60 ? `${namesSummary.slice(0, 60)}…` : namesSummary}
          </span>
        )}
        {progress?.searchUsed != null && progress.searchUsed >= 0 && progress.searchMax > 0 && (
          <span
            className="tool-trace__progress"
            title={`本会话搜索预算 ${progress.searchUsed}/${progress.searchMax}`}
          >
            搜索 {progress.searchUsed}/{progress.searchMax}
          </span>
        )}
        {progress?.fetchUsed != null && progress.fetchUsed >= 0 && progress.fetchMax > 0 && (
          <span
            className="tool-trace__progress"
            title={`本会话网页抓取预算 ${progress.fetchUsed}/${progress.fetchMax}`}
          >
            抓取 {progress.fetchUsed}/{progress.fetchMax}
          </span>
        )}
        {progress?.roundsUsed != null && progress.roundsUsed >= 0 && progress.roundsMax > 0 && (
          <span
            className={`tool-trace__progress ${progress.roundsUsed >= progress.roundsMax ? 'tool-trace__progress--hit' : ''}`}
            title={`工具轮数预算 ${progress.roundsUsed}/${progress.roundsMax}——耗尽后可发「继续」接着做，进度不会丢`}
          >
            轮 {progress.roundsUsed}/{progress.roundsMax}
          </span>
        )}
        <span className={`tool-trace__arrow ${open ? 'open' : ''}`}>▾</span>
      </button>

      {open && (
        <ol className="tool-trace__list">
          {groups.map(({ round, items }) => (
            <li key={round ?? 'head'} className="tool-trace__group">
              {multiRound && round != null && (
                <div className="tool-trace__round">
                  <span>第 {round} 轮</span>
                  {(() => {
                    const statText = formatRoundStat(roundStats?.find((s) => s.round === round))
                    return statText && <span className="tool-trace__round-stat">{statText}</span>
                  })()}
                </div>
              )}
              <ol className="tool-trace__list">
                {items.map(({ tc, idx }) => {
                  const duration = formatToolDuration(tc.durationMs)
                  const previewPath = previewablePathOf(tc.name, tc.input)
                  return (
                    <li
                      key={tc.id}
                      className={`tool-trace__item ${tc.status === 'running' ? 'tool-trace__item--running' : ''}`}
                    >
                      <div className="tool-trace__item-head">
                        <span className="tool-trace__step">{idx + 1}</span>
                        <code className="tool-trace__name">{tc.name}</code>
                        {previewPath && (
                          <button
                            type="button"
                            className="tool-trace__eye"
                            title="预览文件"
                            aria-label={`预览 ${previewPath}`}
                            onClick={() => openFilePreview(previewPath)}
                          >
                            <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
                              <path d="M1 12s4-8 11-8 11 8 11 8-4 8-11 8-11-8-11-8z" />
                              <circle cx="12" cy="12" r="3" />
                            </svg>
                          </button>
                        )}
                        {duration && <span className="tool-trace__duration">{duration}</span>}
                        <span className={`tool-trace__status tool-trace__status--${tc.status}`}>
                          {tc.status === 'running'
                            ? (tc.confirm ? '等待确认' : '执行中')
                            : tc.status === 'completed' ? '完成' : '错误'}
                        </span>
                      </div>
                      <div className="tool-trace__summary">{summarizeToolCall(tc.name, tc.input)}</div>
                      {editDiffPairsOf(tc.name, tc.input).length > 0 ? (
                        /* editFile/editFileBatch：替换对以红绿 diff 展示（diff 只进 UI，回喂模型的是精简回执） */
                        <>
                          <EditDiff input={tc.input} />
                          {tc.confirm && tc.status === 'running' && (
                            <ConfirmBox messageId={messageId} toolId={tc.id} confirm={tc.confirm} />
                          )}
                          {tc.output && <CollapsibleIO kind="out" text={tc.output} />}
                        </>
                      ) : (
                        <>
                          {tc.input && <CollapsibleIO kind="in" text={tc.input} />}
                          {tc.confirm && tc.status === 'running' && (
                            <ConfirmBox messageId={messageId} toolId={tc.id} confirm={tc.confirm} />
                          )}
                          {tc.output && <CollapsibleIO kind="out" text={tc.output} />}
                        </>
                      )}
                    </li>
                  )
                })}
              </ol>
            </li>
          ))}
        </ol>
      )}
    </div>
  )
}
