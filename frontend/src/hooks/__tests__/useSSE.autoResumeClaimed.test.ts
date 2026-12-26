/** AUTO_RESUME_CLAIMED 收尾语义单测（PLAN-SUBAGENT-MVP P2-1 阶段 B 修复）。
 *  回归的 bug：该错误码原先复用了 busy 的重发回调（onBusyStopped → enqueueBusyMessage），
 *  把「已被后端兜底接管、本次请求作废」当成「会话忙、排队重发」——重发会再撞同一回合的
 *  抢占、再失败、再入箱，最终 60s 超时弹一张假的「排队超时」错误卡。
 *  期望：该码走独立收尾路径——撤掉空占位气泡、不入发件箱、不给气泡打错误。 */
import { act, cleanup, renderHook } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

import { useChatStore } from '../../stores/chatStore'
import type { CompactionNotice } from '../../types'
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

/** 完成闸门（PLAN-AUTO-PLAN-EXECUTE T4）：执行阶段收尾时任务清单仍有未完成项。
 *  带 autoResume 的是正常流转——不打错误卡，按服务端给的续跑文案（带未完成项明细）自动续跑；
 *  不带的是停手提示（无进展/达续跑上限）——留提示卡，不自动续跑。 */
describe('useSSE：TODOS_PENDING（完成闸门）', () => {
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
      autoResumeCounts: {},
    })
  })

  afterEach(() => {
    cleanup()
    vi.unstubAllGlobals()
    vi.restoreAllMocks()
  })

  /** 跑完一条流，等自动续跑定时器到点（首段延时 1s），返回其间派发的 auto-resume 事件 */
  async function streamAndCollectResumeEvents(data: Record<string, unknown>) {
    fetchMock.mockResolvedValue({
      ok: true,
      body: sseBody([{ event: 'error', data }]),
    })
    const spy = vi.spyOn(window, 'dispatchEvent')
    const { result } = renderHook(() => useSSE())
    await act(async () => {
      await result.current.streamChat({ content: '重构登录模块' } as never, 's1')
    })
    await act(() => new Promise<void>((resolve) => setTimeout(resolve, 1300)))
    return spy.mock.calls.map((call) => call[0])
      .filter((ev): ev is CustomEvent => ev instanceof CustomEvent && ev.type === 'auto-resume')
  }

  it('带 autoResume：不打错误卡，按服务端给的续跑文案派发 auto-resume', async () => {
    const resumeMessage = '继续当前任务。任务清单还有 2 项未完成：补单元测试；更新文档。'
    const events = await streamAndCollectResumeEvents({
      code: 'TODOS_PENDING',
      message: '任务清单还有 2 项未完成，正在自动继续。',
      autoResume: true,
      resumeGoal: '重构登录模块',
      resumeTurnId: 't1',
      resumeMessage,
    })
    for (const m of useChatStore.getState().messages) {
      expect(m.error).toBeUndefined()
      expect(m.errorCode).toBeUndefined()
    }
    expect(events).toHaveLength(1)
    expect(events[0].detail).toMatchObject({
      seg: 1,
      goal: '重构登录模块',
      sid: 's1',
      turnId: 't1',
      message: resumeMessage,
    })
  })

  it('不带 autoResume：留提示卡，不自动续跑', async () => {
    const events = await streamAndCollectResumeEvents({
      code: 'TODOS_PENDING',
      message: '任务清单还有 2 项未完成，已停止自动继续：清单连续两段无进展，停手交人工',
    })
    // 气泡在 store 的 messages 里（按会话分组是视图层的事）
    const msgs = useChatStore.getState().messages
    expect(msgs.some((m) => m.errorCode === 'TODOS_PENDING')).toBe(true)
    expect(events).toHaveLength(0)
  })

  it('上游重试提示：退避期间显示，流结束后清掉', async () => {
    // 流在测试里是同步读完的，「进行中」那一刻只能在写入提示时抓：包一层 setCompaction
    // 记下非空写入，再转给原实现
    const shown: Omit<CompactionNotice, 'receivedAt'>[] = []
    const realSet = useChatStore.getState().setCompaction
    useChatStore.setState({
      setCompaction: (sid, notice) => {
        if (notice) shown.push(notice)
        realSet(sid, notice)
      },
    })
    fetchMock.mockResolvedValue({
      ok: true,
      body: sseBody([
        { event: 'notice', data: { type: 'llm_retry', attempt: 2, attemptsMax: 4, backoffMs: 1000, code: 'RATE_LIMIT' } },
      ]),
    })
    const { result } = renderHook(() => useSSE())
    await act(async () => {
      await result.current.streamChat({ content: '重构登录模块' } as never, 's1')
    })

    // 先证明提示确实显示过，再证明流结束后不残留——只断言后者的话，事件没被处理也能通过
    expect(shown).toHaveLength(1)
    expect(shown[0]).toMatchObject({ type: 'llm_retry', attempt: 2, attemptsMax: 4, backoffMs: 1000, errorCode: 'RATE_LIMIT' })
    expect(useChatStore.getState().compactions['s1']).toBeUndefined()
  })
})
