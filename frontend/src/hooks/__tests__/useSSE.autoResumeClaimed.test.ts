/** AUTO_RESUME_CLAIMED 收尾语义单测（PLAN-SUBAGENT-MVP P2-1 阶段 B 修复）。
 *  回归的 bug：该错误码原先复用了 busy 的重发回调（onBusyStopped → enqueueBusyMessage），
 *  把「已被后端兜底接管、本次请求作废」当成「会话忙、排队重发」——重发会再撞同一回合的
 *  抢占、再失败、再入箱，最终 60s 超时弹一张假的「排队超时」错误卡。
 *  期望：该码走独立收尾路径——撤掉空占位气泡、不入发件箱、不给气泡打错误。 */
import { act, cleanup, renderHook } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

import { useChatStore } from '../../stores/chatStore'
import { useSSE } from '../useSSE'

const encoder = new TextEncoder()

/** 造一条只推指定 SSE 事件、随即结束的假响应体（consumeSSE 只依赖 getReader().read()）。 */
function sseBody(events: { event: string; data: unknown }[]) {
  let i = 0
  return {
    getReader: () => ({
      read: async () => {
        if (i >= events.length) return { done: true, value: undefined }
        const e = events[i++]
        const chunk = `event: ${e.event}\ndata: ${JSON.stringify(e.data)}\n\n`
        return { done: false, value: encoder.encode(chunk) }
      },
    }),
  }
}

describe('useSSE：AUTO_RESUME_CLAIMED', () => {
  const fetchMock = vi.fn()

  beforeEach(() => {
    fetchMock.mockReset()
    vi.stubGlobal('fetch', fetchMock)
    useChatStore.setState({
      sessionId: 's1',
      messages: [],
      messagesBySession: {},
      pendingOutbox: {},
      activeStreams: [],
      dismissedStreams: {},
      busySessions: {},
    })
  })

  afterEach(() => {
    cleanup()
    vi.unstubAllGlobals()
  })

  it('不入发件箱、不打错误卡，撤掉空占位气泡', async () => {
    fetchMock.mockResolvedValue({
      ok: true,
      body: sseBody([
        { event: 'error', data: { code: 'AUTO_RESUME_CLAIMED', message: '该回合已由后台自动续跑接管。' } },
      ]),
    })

    const { result } = renderHook(() => useSSE())
    await act(async () => {
      await result.current.streamChat({ content: '继续当前任务：修 bug' } as never, 's1')
    })

    const state = useChatStore.getState()
    // 不入发件箱（核心回归点）
    expect((state.pendingOutbox['s1'] ?? []).length).toBe(0)
    // 气泡不带错误（不弹假的排队超时/接管错误卡）
    const msgs = state.messagesBySession['s1'] ?? []
    for (const m of msgs) {
      expect(m.error).toBeUndefined()
      expect(m.errorCode).toBeUndefined()
    }
    // 空占位气泡被撤掉（不留永远「生成中」的空气泡）
    expect(msgs.find((m) => m.role === 'assistant')).toBeUndefined()
  })

  it('SESSION_BUSY 仍走排队重发路径（未被本次修复波及）', async () => {
    fetchMock.mockResolvedValue({
      ok: true,
      body: sseBody([
        { event: 'error', data: { code: 'SESSION_BUSY', message: '会话忙' } },
      ]),
    })

    const { result } = renderHook(() => useSSE())
    await act(async () => {
      await result.current.streamChat({ content: 'hello' } as never, 's1')
    })

    const state = useChatStore.getState()
    expect((state.pendingOutbox['s1'] ?? []).length).toBe(1)
  })
})
