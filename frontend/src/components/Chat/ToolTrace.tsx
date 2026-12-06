import { useState } from 'react'
import { useChatStore } from '../../stores/chatStore'
import { settleShellConfirm } from '../../api/client'
import { summarizeToolCall, formatToolDuration } from '../../utils/toolSummary'
import type { RoundStat, ToolCall, ToolProgress } from '../../types'
import './ToolTrace.css'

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
  const [open, setOpen] = useState(true)
  const groups = groupByRound(toolCalls)
  const multiRound = groups.some((g) => g.round != null)

  return (
    <div className="tool-trace">
      <button
        type="button"
        className="tool-trace__header"
        onClick={() => setOpen((v) => !v)}
      >
        <span className="tool-trace__icon">
          <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
            <path d="M12 4a4 4 0 0 0-4 4 4 4 0 0 0-2 7 4 4 0 0 0 3 5h6a4 4 0 0 0 3-5 4 4 0 0 0-2-7 4 4 0 0 0-4-4z" />
            <path d="M9 14h.01M15 14h.01M10 17.5h4" />
          </svg>
        </span>
        <span>思考过程 ({toolCalls.length})</span>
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
                  return (
                    <li
                      key={tc.id}
                      className={`tool-trace__item ${tc.status === 'running' ? 'tool-trace__item--running' : ''}`}
                    >
                      <div className="tool-trace__item-head">
                        <span className="tool-trace__step">{idx + 1}</span>
                        <code className="tool-trace__name">{tc.name}</code>
                        {duration && <span className="tool-trace__duration">{duration}</span>}
                        <span className={`tool-trace__status tool-trace__status--${tc.status}`}>
                          {tc.status === 'running'
                            ? (tc.confirm ? '等待确认' : '执行中')
                            : tc.status === 'completed' ? '完成' : '错误'}
                        </span>
                      </div>
                      <div className="tool-trace__summary">{summarizeToolCall(tc.name, tc.input)}</div>
                      {tc.input && <CollapsibleIO kind="in" text={tc.input} />}
                      {tc.confirm && tc.status === 'running' && (
                        <ConfirmBox messageId={messageId} toolId={tc.id} confirm={tc.confirm} />
                      )}
                      {tc.output && <CollapsibleIO kind="out" text={tc.output} />}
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
