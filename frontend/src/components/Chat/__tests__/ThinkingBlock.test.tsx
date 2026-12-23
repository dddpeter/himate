/** ThinkingBlock 流式节流单测（2026-12-23）：fake timers 驱动 120ms 时间窗。
 *  口径：lastRenderAtRef 初始为 0，挂载后第一个 delta 更新走「立即渲染」分支，
 *  节流窗口从第二个 delta 才开始合并。覆盖首 delta 立即渲染、窗口内合并、
 *  live 转 false 立即刷终态（收起重展开可见全文）、收起态预览不受节流影响。 */
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ThinkingBlock } from '../TurnProcess'
import type { TurnSegment } from '../../../types'

function thinkSeg(text: string): TurnSegment {
  return { kind: 'thinking', id: 'seg-1', text }
}

/** 直播体（.turn-process__thinking）当前渲染的文本 */
function preText(): string {
  return document.querySelector('.turn-process__thinking')?.textContent ?? ''
}

describe('ThinkingBlock 流式节流', () => {
  beforeEach(() => {
    vi.useFakeTimers()
  })
  afterEach(() => {
    vi.useRealTimers()
    cleanup()
  })

  it('live 直播态初始文本随挂载立即渲染（不进节流窗口）', () => {
    render(<ThinkingBlock seg={thinkSeg('第一段')} live />)
    expect(preText()).toContain('第一段')
  })

  it('节流窗口内的 delta 合并，到点一次性渲染最新文本', async () => {
    const { rerender } = render(<ThinkingBlock seg={thinkSeg('a')} live />)
    // 第一个 delta 更新：lastRenderAtRef 仍为 0 → 立即渲染
    rerender(<ThinkingBlock seg={thinkSeg('ab')} live />)
    expect(preText()).toContain('ab')
    // 第二个 delta：距上次渲染 <120ms → 进窗口合并
    rerender(<ThinkingBlock seg={thinkSeg('abc')} live />)
    expect(preText()).not.toContain('c')
    // 到点：渲染窗口内最新合并值
    await act(async () => {
      vi.advanceTimersByTime(120)
    })
    expect(preText()).toContain('abc')
  })

  it('live 转 false 立即刷终态（不等节流定时器），自动收起后重展开可见全文', () => {
    const { rerender } = render(<ThinkingBlock seg={thinkSeg('a')} live />)
    // 第一个 delta 立即渲染；第二个 delta 进窗口挂起（此时若直接结束，旧值会残留）
    rerender(<ThinkingBlock seg={thinkSeg('ab')} live />)
    rerender(<ThinkingBlock seg={thinkSeg('ab最终结论')} live />)
    // 结束：live→false，终态立即落进 renderText，同时自动收起
    rerender(<ThinkingBlock seg={thinkSeg('ab最终结论')} live={false} />)
    // 自动收起：直播体消失
    expect(document.querySelector('.turn-process__thinking')).toBeNull()
    // 重展开：不推进定时器即可见终态全文（若未刷终态，这里只会看到「ab」旧值）
    fireEvent.click(screen.getByText('已思考'))
    expect(preText()).toContain('最终结论')
  })

  it('收起态头行预览始终显示真实最新文本（不受节流影响）', () => {
    const { rerender } = render(<ThinkingBlock seg={thinkSeg('旧预览')} live={false} />)
    rerender(<ThinkingBlock seg={thinkSeg('新预览也到了')} live={false} />)
    const preview = document.querySelector('.turn-process__row-preview')
    expect(preview?.textContent).toContain('新预览也到了')
  })
})
