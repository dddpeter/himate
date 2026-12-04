const THINK_OPEN = '<' + 'think>'
const THINK_CLOSE = '<' + '/think>'

/** raw 末尾可能是 tag 前缀的最大长度（跨 chunk 标签切割时先扣住不上屏） */
function partialTagLen(text: string, tag: string): number {
  const max = Math.min(tag.length - 1, text.length)
  for (let len = max; len > 0; len--) {
    if (text.endsWith(tag.slice(0, len))) return len
  }
  return 0
}

/** 把原始流拆成思考与正文；流未结束时，末尾可能是标签前缀的部分先不上屏 */
export function splitThink(raw: string, done: boolean): { thinking: string; content: string } {
  let thinking = ''
  let content = ''
  let rest = raw
  let inside = false
  for (;;) {
    if (inside) {
      const idx = rest.indexOf(THINK_CLOSE)
      if (idx >= 0) {
        thinking += rest.slice(0, idx)
        rest = rest.slice(idx + THINK_CLOSE.length)
        inside = false
        continue
      }
      const hold = done ? 0 : partialTagLen(rest, THINK_CLOSE)
      thinking += rest.slice(0, rest.length - hold)
      break
    }
    const idx = rest.indexOf(THINK_OPEN)
    if (idx >= 0) {
      content += rest.slice(0, idx)
      rest = rest.slice(idx + THINK_OPEN.length)
      inside = true
      continue
    }
    const hold = done ? 0 : partialTagLen(rest, THINK_OPEN)
    content += rest.slice(0, rest.length - hold)
    break
  }
  return { thinking, content }
}
