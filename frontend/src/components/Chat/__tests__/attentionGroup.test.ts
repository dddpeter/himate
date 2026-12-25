import { describe, expect, it } from 'vitest'
import { hidesAttentionFromGroups, attentionSessionIds } from '../attentionGroup'
import type { SessionMeta } from '../../../stores/chatStore'

const s = (id: string, extra: Partial<SessionMeta> = {}): SessionMeta => ({
  id,
  title: id,
  updatedAt: 1,
  ...extra,
})

const ids = (r: string[]) => r.join(',')

describe('attentionSessionIds', () => {
  it('运行中的会话必在组内', () => {
    const r = attentionSessionIds({
      liveIds: ['a'],
      doneIds: [],
      leftIds: new Set(),
      sessions: [s('a'), s('b')],
    })
    expect(ids(r)).toBe('a')
  })

  it('完成未读的会话在组内，看过后离开才移出', () => {
    const sessions = [s('a'), s('b')]
    // 未看过：在组内
    expect(ids(attentionSessionIds({
      liveIds: [], doneIds: ['a'], leftIds: new Set(), sessions,
    }))).toBe('a')
    // 看过并离开：移出
    expect(ids(attentionSessionIds({
      liveIds: [], doneIds: ['a'], leftIds: new Set(['a']), sessions,
    }))).toBe('')
  })

  it('点进会话但尚未离开时仍在组内（用户口径：离开才移出）', () => {
    // 点进去的那一刻 dismissedDone 会消掉「完成勾」，但分区成员只认 leftIds——
    // 这里模拟「勾已消、还没离开」，成员必须还在
    const r = attentionSessionIds({
      liveIds: [],
      doneIds: ['a'],
      leftIds: new Set(),
      sessions: [s('a')],
    })
    expect(ids(r)).toBe('a')
    // 离开后才没有
    expect(ids(attentionSessionIds({
      liveIds: [], doneIds: ['a'], leftIds: new Set(['a']), sessions: [s('a')],
    }))).toBe('')
  })

  it('运行中的会话不受「看过并离开」影响（重新跑起来就该在组里）', () => {
    const r = attentionSessionIds({
      liveIds: ['a'],
      doneIds: [],
      leftIds: new Set(['a']),
      sessions: [s('a')],
    })
    expect(ids(r)).toBe('a')
  })

  it('已归档的会话不进组；不在列表里的（已删除）也不进组', () => {
    const r = attentionSessionIds({
      liveIds: ['gone', 'arch'],
      doneIds: ['arch'],
      leftIds: new Set(),
      sessions: [s('arch', { archived: true }), s('ok')],
    })
    // gone 不在 sessions 里（已删除）、arch 已归档 → 都不进组
    expect(ids(r)).toBe('')
  })

  it('置顶会话不进组（置顶区已常驻可见）', () => {
    const r = attentionSessionIds({
      liveIds: ['pin', 'run'],
      doneIds: [],
      leftIds: new Set(),
      sessions: [s('pin', { pinned: true }), s('run')],
      pinnedOnly: true,
    })
    expect(ids(r)).toBe('run')
  })

  it('顺序按 sessions 原序，不因运行/完成为先后', () => {
    const r = attentionSessionIds({
      liveIds: ['c'],
      doneIds: ['a', 'b'],
      leftIds: new Set(),
      sessions: [s('a'), s('b'), s('c')],
    })
    expect(ids(r)).toBe('a,b,c')
  })

  it('同一会话同时 live 与 done 时只出现一次', () => {
    const r = attentionSessionIds({
      liveIds: ['a'],
      doneIds: ['a'],
      leftIds: new Set(),
      sessions: [s('a')],
    })
    expect(ids(r)).toBe('a')
  })
})

describe('hidesAttentionFromGroups', () => {
  it('未折叠且有成员时，从原分组隐去（只出现一处）', () => {
    expect(hidesAttentionFromGroups(2, false)).toBe(true)
  })

  it('折叠时回落原分组——折叠不该让会话从列表消失', () => {
    expect(hidesAttentionFromGroups(2, true)).toBe(false)
  })

  it('无成员时不影响原分组', () => {
    expect(hidesAttentionFromGroups(0, false)).toBe(false)
  })
})
