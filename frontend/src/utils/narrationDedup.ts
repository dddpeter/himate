import type { TurnSegment } from '../types'

/**
 * 从正文里剥掉已进时间线的旁白前缀（PLAN-CHAT-PROCESS-UI §4.1）。
 *
 * 背景：useSSE.flushNarration 在工具调用到达时把「上一工具到本工具之间」的正文切成
 * text 段落进时间线，但正文 content 保留全文——同一段话在过程区旁白行和气泡正文各
 * 显示一次。这里在渲染层按时间线顺序把旁白从正文**开头**逐段剥掉。
 *
 * 保守口径（宁可重复不丢内容）：
 * - 只做前缀匹配，不做全局替换；某段匹配不上立即停止，返回剩余部分
 * - timeline 为空或一段都没剥掉 → 原样返回（老消息/换浏览器后 timeline 丢失时行为不变）
 * - 剥完只剩空白 → 返回 ''（上层据此判定「无最终正文」）
 */
export function stripNarration(content: string, timeline?: TurnSegment[]): string {
  if (!content || !timeline?.length) return content ?? ''
  let rest = content
  let stripped = false
  for (const seg of timeline) {
    if (seg.kind !== 'text') continue
    const narration = seg.text?.trim()
    if (!narration) continue
    const head = rest.trimStart()
    if (!head.startsWith(narration)) break
    rest = head.slice(narration.length)
    stripped = true
  }
  return stripped ? rest.trim() : content
}
