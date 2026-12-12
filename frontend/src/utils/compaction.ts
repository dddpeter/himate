/**
 * 压缩触发口径的展示工具：把「为什么压缩」讲完整（增量/增长门/窗口/原因），横幅与顶栏共用。
 * 口径对齐后端 CompactionEvent：触发看未折叠增量对增长门，不是总量对窗口——总量只是折叠前的
 * 全上下文估算，别当成触发线展示（2026-12-11，治「才 47k 怎么就压缩了」的误读）。
 */

/** 短 token 展示：79824 → 79.8k；整千去掉 .0（20000 → 20k）；缺省 '?'。 */
export function fmtTokensShort(n?: number): string {
  if (n == null) return '?'
  if (n < 1000) return String(n)
  return `${(n / 1000).toFixed(1).replace(/\.0$/, '')}k`
}

/** 触发原因 → 中文（后端 reason：growth-gate/token-line/count-line/context-overflow/manual；其余为空）。 */
function reasonText(
  reason?: 'growth-gate' | 'token-line' | 'count-line' | 'context-overflow' | 'manual',
  incrementTokens?: number,
  gateTokens?: number,
): string {
  switch (reason) {
    case 'growth-gate':
      return `未折叠增量 ${fmtTokensShort(incrementTokens)} ≥ 增长门 ${fmtTokensShort(gateTokens)}`
    case 'token-line':
      return '总量达 token 触发线'
    case 'count-line':
      return '消息条数越线'
    case 'context-overflow':
      return '模型报上下文超窗（强制压缩）'
    case 'manual':
      return '手动触发'
    default:
      return ''
  }
}

/** 窗口口径：模型档案窗口 token（0=未配窗口）→「窗口 128k」；未配返回 ''。 */
function windowText(contextWindow?: number): string {
  return contextWindow && contextWindow > 0 ? `窗口 ${fmtTokensShort(contextWindow)}` : ''
}

/** 触发口径前缀（原因 + 窗口），如「未折叠增量 47.7k ≥ 增长门 20k，窗口 128k」；无可展示项返回 ''。 */
export function compactionScopeText(notice: {
  reason?: 'growth-gate' | 'token-line' | 'count-line' | 'context-overflow' | 'manual'
  incrementTokens?: number
  gateTokens?: number
  contextWindow?: number
}): string {
  return [reasonText(notice.reason, notice.incrementTokens, notice.gateTokens), windowText(notice.contextWindow)]
    .filter(Boolean)
    .join('，')
}
