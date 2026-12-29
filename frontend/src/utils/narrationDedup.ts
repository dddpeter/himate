import type { TurnSegment } from '../types'

/**
 * 从正文里剥掉已进时间线的旁白（PLAN-CHAT-PROCESS-UI §4.1）。
 *
 * 背景：useSSE 在工具调用到达时把「上一工具到本工具之间」的正文切成 text 段落进
 * 时间线，但正文 content 保留全文——同一段话在过程区旁白行和气泡正文各显示一次。
 * 这里在渲染层把旁白从正文里去掉，旁白只在过程区显示一次。
 *
 * 口径（2026-12-25 修正，回归：气泡又显示旁白）：
 * - 早期实现是「前缀推进」：每段旁白必须正好接在上一段之后，任一段对不上就整段放弃。
 *   多轮/续跑场景下正文里各轮的文本会与时间线段**错位**（时间线按到达顺序，正文按
 *   实际写入顺序，两者不再一一对应），前缀法在第一处错位就 break，结果整条正文原样
 *   落进气泡——旁白又显示出来了（真实回归：一条 8.3k 正文的气泡里回满旁白）。
 * - 现在改为「按位置定点删除」：每段旁白在正文里就地找到并删除，位置无关。
 * - 长段先删（短段常是长段的子串，先删短的会把长段拆成两半再也匹配不上）。
 * - 保守口径（宁可重复不丢内容）：
 *   - 每段只删**第一次**出现：正文重复了旁白句时，正文里的那份保留
 *   - 某段在正文里找不到 → 跳过（该轮正文已被丢弃/改写），不牵连其它段
 *   - timeline 为空或一段都没剥掉 → 原样返回（老消息/换浏览器后 timeline 丢失时行为不变）
 *   - 剥完只剩空白 → 返回 ''（上层据此判定「无最终正文」）
 */
export function stripNarration(content: string, timeline?: TurnSegment[]): string {
  if (!content || !timeline?.length) return content ?? ''
  const narrations = dedupeById(timeline)
    .filter((seg) => seg.kind === 'text')
    .map((seg) => seg.text?.trim() ?? '')
    .filter((text) => text.length > 0)
    .sort((a, b) => b.length - a.length)
  if (!narrations.length) return content ?? ''
  // 记录要删的区间，最后一次拼接重建（2026-12-29）：原实现在循环里逐段 slice 拼接，
  // 每段都复制一遍整串 → O(段数×正文长)。流式期间按 delta 调用，长回复旁白多时是热点。
  // 行为完全等价：仍按长度降序、每段只删第一次出现、找不到就跳过。
  const cuts: { start: number; end: number }[] = []
  for (const narration of narrations) {
    const at = findFreeSlot(content, cuts, narration)
    if (at < 0) continue
    cuts.push({ start: at, end: at + narration.length })
  }
  if (!cuts.length) return content
  cuts.sort((a, b) => a.start - b.start)
  let out = ''
  let cursor = 0
  for (const cut of cuts) {
    out += content.slice(cursor, cut.start)
    cursor = cut.end
  }
  return (out + content.slice(cursor)).trim()
}

/** 在 content 里找一段尚未被其它删除区间占用的匹配位置；无可用位置返回 -1。
 *  重叠判定保证「同一段文本不会被两段旁白各删一次」。 */
function findFreeSlot(content: string, cuts: { start: number; end: number }[], narration: string): number {
  let from = 0
  while (from <= content.length - narration.length) {
    const at = content.indexOf(narration, from)
    if (at < 0) return -1
    const end = at + narration.length
    const overlaps = cuts.some((cut) => at < cut.end && end > cut.start)
    if (!overlaps) return at
    from = at + 1
  }
  return -1
}

/** 同一 id 的段只留一条（时间线写入侧已按 id 幂等，这里兜住库内历史脏数据） */
function dedupeById(timeline: TurnSegment[]): TurnSegment[] {
  const seen = new Set<string>()
  return timeline.filter((seg) => {
    if (seen.has(seg.id)) return false
    seen.add(seg.id)
    return true
  })
}
