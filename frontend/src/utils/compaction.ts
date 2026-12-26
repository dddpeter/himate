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

/** 上游错误分类（后端 StreamErrorClassifier.Code）→ 中文；未识别归为「上游服务波动」。 */
function retryReasonText(code?: string): string {
  switch (code) {
    case 'RATE_LIMIT':
      return '上游限流'
    case 'SERVER':
      return '上游服务出错'
    case 'TRANSPORT':
      return '网络连接不稳定'
    case 'EMPTY_RESPONSE':
      return '模型返回了空响应'
    default:
      return '上游服务波动'
  }
}

/** 重试等待的秒数展示：500ms → 0.5 秒；4000ms → 4 秒；缺省不带秒数。 */
function retryDelayText(backoffMs?: number): string {
  if (backoffMs == null || backoffMs <= 0) return ''
  const seconds = backoffMs / 1000
  return `，${Number.isInteger(seconds) ? seconds : seconds.toFixed(1)} 秒后自动重试`
}

/** 重试进度：如「第 2/4 次」；缺上限时只报序号。 */
function retryAttemptText(attempt?: number, attemptsMax?: number): string {
  if (attempt == null) return ''
  return attemptsMax != null ? `（第 ${attempt}/${attemptsMax} 次）` : `（第 ${attempt} 次）`
}

/**
 * 上游瞬态重试的提示文案（notice(llm_retry)，横幅与顶栏共用）：
 * 如「上游限流，2 秒后自动重试（第 2/4 次）。已生成的内容不受影响」。
 */
export function llmRetryText(notice: { attempt?: number; attemptsMax?: number; backoffMs?: number; errorCode?: string }, short = false): string {
  const head = retryReasonText(notice.errorCode) + retryDelayText(notice.backoffMs) + retryAttemptText(notice.attempt, notice.attemptsMax)
  return short ? head : `${head}。已生成的内容不受影响`
}
