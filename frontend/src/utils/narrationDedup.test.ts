import { describe, expect, it } from 'vitest'
import { stripNarration } from './narrationDedup'
import type { TurnSegment } from '../types'

const text = (t: string, id: string): TurnSegment => ({ kind: 'text', id, text: t })

describe('stripNarration', () => {
  it('剥离正文前缀里的旁白，保留最终回答', () => {
    const content = '先看一下文件。\n\n改完了，构建通过。'
    const out = stripNarration(content, [text('先看一下文件。', 'a')])
    expect(out).toBe('改完了，构建通过。')
  })

  it('多段旁白按序全部剥离', () => {
    const content = 'A。\n\nB。\n\n最终回答。'
    const out = stripNarration(content, [text('A。', 'a'), text('B。', 'b')])
    expect(out).toBe('最终回答。')
  })

  it('timeline 为空时原样返回（老消息无时间线）', () => {
    expect(stripNarration('原文', [])).toBe('原文')
    expect(stripNarration('原文', undefined)).toBe('原文')
  })

  it('旁白与正文不匹配时原样返回，不误伤正文', () => {
    const content = '正文与旁白无关。'
    expect(stripNarration(content, [text('完全不同的旁白。', 'a')])).toBe(content)
  })

  it('续跑/多轮场景：正文顺序与时间线段顺序不一致时仍能剥离', () => {
    // 真实回归样本：续跑后正文里第一轮的旁白丢失，时间线段仍按到达顺序排列
    const content = [
      '第一轮的旁白。',
      '第二轮的旁白。',
      '最终回答。',
    ].join('\n\n')
    const timeline = [
      text('第一轮的旁白。', 'a'),
      text('第二轮的旁白。', 'b'),
    ]
    const out = stripNarration(content, timeline)
    expect(out).toBe('最终回答。')
  })

  it('旁白段文本在正文中被改写/截断时，保留剩余正文而不整段丢弃', () => {
    const content = '旧旁白。\n\n新旁白。\n\n最终回答。'
    const timeline = [text('旧旁白。', 'a'), text('新旁白被截断的版本', 'b')]
    const out = stripNarration(content, timeline)
    expect(out).toContain('最终回答。')
  })

  it('时间线含 tool/thinking 段时跳过它们，只处理 text 段', () => {
    const content = '旁白。\n\n最终回答。'
    const timeline: TurnSegment[] = [
      { kind: 'tool', id: 't1', name: 'read_file' },
      text('旁白。', 'a'),
      { kind: 'thinking', id: 'th1', text: '想一下' },
    ]
    expect(stripNarration(content, timeline)).toBe('最终回答。')
  })

  it('剥完只剩空白时返回空串', () => {
    expect(stripNarration('只有旁白。', [text('只有旁白。', 'a')])).toBe('')
  })

  it('长段先删：短段是长段子串时也能整体剥掉', () => {
    // 时间线里同时存在「汇总旁白段」与它内部的短旁白段：先删长的，短段随后失配被跳过
    const content = '第一段。\n\n第二段。\n\n最终回答。'
    const out = stripNarration(content, [text('第一段。\n\n第二段。', 'full'), text('第一段。', 'a')])
    expect(out).toBe('最终回答。')
  })

  it('正文重复了旁白句时只删一次，正文里的那份保留', () => {
    const content = '旁白。\n\n旁白。\n\n最终回答。'
    const out = stripNarration(content, [text('旁白。', 'a')])
    expect(out).toBe('旁白。\n\n最终回答。')
  })

  it('正文与时间线完全错位（续跑场景）仍能剥掉旁白', () => {
    // 时间线第一段是第二轮的旁白，正文第一段是第一轮的旁白
    const content = '第一轮旁白。\n\n第二轮旁白。\n\n最终回答。'
    const out = stripNarration(content, [text('第二轮旁白。', 'b'), text('第一轮旁白。', 'a')])
    expect(out).toBe('最终回答。')
  })
})
