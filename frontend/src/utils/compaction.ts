/**
 * 压缩触发口径的展示工具：把「为什么压缩」讲完整（水位/窗口/原因），横幅与顶栏共用。
 * 口径对齐后端 CompactionEvent：触发只吃模型返回的真实用量锚点（token-line=真实水位达线），
 * 本地不做估算——estTokens 仅为展示水位，别当成触发线之外的推算口径。
 */

/** 短 token 展示：79824 → 79.8k；整千去掉 .0（20000 → 20k）；缺省 '?'。 */
export function fmtTokensShort(n?: number): string {
  if (n == null) return '?'
  if (n < 1000) return String(n)
  return `${(n / 1000).toFixed(1).replace(/\.0$/, '')}k`
}

/** 触发原因 → 中文（后端 reason：token-line/count-line/context-overflow/manual；growth-gate 已废弃，兜底空串）。 */
function reasonText(
  reason?: 'growth-gate' | 'token-line' | 'count-line' | 'context-overflow' | 'manual',
): string {
  switch (reason) {
    case 'token-line':
      return '真实用量达触发线'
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

/** 触发口径前缀（原因 + 窗口），如「真实用量达触发线，窗口 128k」；无可展示项返回 ''。 */
export function compactionScopeText(notice: {
  reason?: 'growth-gate' | 'token-line' | 'count-line' | 'context-overflow' | 'manual'
  contextWindow?: number
}): string {
  return [reasonText(notice.reason), windowText(notice.contextWindow)]
    .filter(Boolean)
    .join('，')
}
