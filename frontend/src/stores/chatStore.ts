import { create } from 'zustand'
import type { Message, ToolCall } from '../types'
import { splitThink } from '../utils/splitThink'

/** 生成简单唯一 ID */
const uid = () => `${Date.now()}-${Math.random().toString(36).slice(2, 8)}`

const SESSIONS_KEY = 'chat-demo-sessions'
const MSGS_KEY_PREFIX = 'chat-demo-msgs-'

export interface SessionMeta {
  id: string
  title: string
  updatedAt: number
}

/** localStorage 安全读写（隐私模式降级为内存态） */
function lsGet<T>(key: string, fallback: T): T {
  try {
    const raw = localStorage.getItem(key)
    return raw ? (JSON.parse(raw) as T) : fallback
  } catch {
    return fallback
  }
}
function lsSet(key: string, value: unknown) {
  try { localStorage.setItem(key, JSON.stringify(value)) } catch { /* ignore */ }
}
function lsDel(key: string) {
  try { localStorage.removeItem(key) } catch { /* ignore */ }
}

/** 初始化会话列表；无历史则建首个会话 */
function initSessions(): { list: SessionMeta[]; activeId: string } {
  const saved = lsGet<{ list: SessionMeta[]; activeId: string }>(SESSIONS_KEY, {
    list: [],
    activeId: '',
  })
  if (saved.list.length > 0 && saved.activeId) return saved
  const first: SessionMeta = { id: uid(), title: '新会话', updatedAt: Date.now() }
  const state = { list: [first], activeId: first.id }
  lsSet(SESSIONS_KEY, state)
  return state
}

/** 从 localStorage 恢复当前会话消息；旧数据把 think 原文存在 content 里，加载时拆分迁移 */
function loadMessages(sessionId: string): Message[] {
  const msgs = lsGet<Message[]>(MSGS_KEY_PREFIX + sessionId, [])
  let changed = false
  const migrated = msgs.map((m) => {
    if (m.role !== 'assistant' || !m.content?.includes('<' + 'think>')) return m
    const { thinking, content } = splitThink(m.content, true)
    changed = true
    return { ...m, content, thinking: thinking ? [{ id: `${m.id}-think`, text: thinking }] : [] }
  })
  if (changed) lsSet(MSGS_KEY_PREFIX + sessionId, migrated)
  return migrated
}

interface ChatState {
  messages: Message[]
  isProcessing: boolean
  sessionId: string
  sessions: SessionMeta[]

  addMessage: (msg: Partial<Message> & { role: Message['role'] }) => string
  updateMessage: (id: string, patch: Partial<Message>) => void
  appendToMessage: (id: string, text: string) => void
  addToolCall: (messageId: string, tool: ToolCall) => void
  updateToolCall: (messageId: string, toolId: string, patch: Partial<ToolCall>) => void
  setProcessing: (v: boolean) => void
  /** 用首条用户消息更新会话标题 */
  touchSession: (userText: string) => void
  newSession: () => void
  switchSession: (id: string) => void
  removeSession: (id: string) => void
  clearMessages: () => void
}

/** 持久化当前消息到所属会话 */
function persistMessages(sessionId: string, messages: Message[]) {
  lsSet(MSGS_KEY_PREFIX + sessionId, messages)
}

export const useChatStore = create<ChatState>((set, get) => {
  const init = initSessions()
  return {
    messages: loadMessages(init.activeId),
    isProcessing: false,
    sessionId: init.activeId,
    sessions: init.list,

    addMessage: (msg) => {
      const id = msg.id ?? uid()
      const full: Message = {
        id,
        role: msg.role,
        type: msg.type ?? 'text',
        content: msg.content ?? '',
        fileName: msg.fileName,
        fileUrl: msg.fileUrl,
        timestamp: Date.now(),
        toolCalls: msg.toolCalls,
        isStreaming: msg.isStreaming,
        error: msg.error,
      }
      const next = [...get().messages, full]
      set({ messages: next })
      persistMessages(get().sessionId, next)
      return id
    },

    updateMessage: (id, patch) => {
      const next = get().messages.map((m) => (m.id === id ? { ...m, ...patch } : m))
      set({ messages: next })
      persistMessages(get().sessionId, next)
    },

    appendToMessage: (id, text) => {
      const next = get().messages.map((m) =>
        m.id === id ? { ...m, content: m.content + text } : m,
      )
      set({ messages: next })
      persistMessages(get().sessionId, next)
    },

    addToolCall: (messageId, tool) => {
      const next = get().messages.map((m) =>
        m.id === messageId
          ? { ...m, toolCalls: [...(m.toolCalls ?? []), tool] }
          : m,
      )
      set({ messages: next })
      persistMessages(get().sessionId, next)
    },

    updateToolCall: (messageId, toolId, patch) => {
      const next = get().messages.map((m) =>
        m.id === messageId
          ? {
              ...m,
              toolCalls: (m.toolCalls ?? []).map((t) =>
                t.id === toolId ? { ...t, ...patch } : t,
              ),
            }
          : m,
      )
      set({ messages: next })
      persistMessages(get().sessionId, next)
    },

    setProcessing: (v) => set({ isProcessing: v }),

    touchSession: (userText) => {
      const { sessionId, sessions } = get()
      const title = userText?.trim()
      if (!title) return
      const list = sessions.map((s) =>
        s.id === sessionId
          ? { ...s, title: s.title === '新会话' ? title.slice(0, 20) : s.title, updatedAt: Date.now() }
          : s,
      )
      set({ sessions: list })
      lsSet(SESSIONS_KEY, { list, activeId: sessionId })
    },

    newSession: () => {
      const { sessionId, sessions, messages } = get()
      persistMessages(sessionId, messages)
      const fresh: SessionMeta = { id: uid(), title: '新会话', updatedAt: Date.now() }
      const list = [fresh, ...sessions]
      set({ sessions: list, sessionId: fresh.id, messages: [] })
      lsSet(SESSIONS_KEY, { list, activeId: fresh.id })
    },

    switchSession: (id) => {
      if (id === get().sessionId) return
      const { sessionId, messages, sessions } = get()
      persistMessages(sessionId, messages)
      set({ sessionId: id, messages: loadMessages(id) })
      const list = sessions.map((s) => (s.id === id ? { ...s, updatedAt: Date.now() } : s))
      set({ sessions: list })
      lsSet(SESSIONS_KEY, { list, activeId: id })
    },

    removeSession: (id) => {
      const { sessions, sessionId, messages } = get()
      const list = sessions.filter((s) => s.id !== id)
      lsDel(MSGS_KEY_PREFIX + id)
      if (list.length === 0) {
        // 删空后重建首个会话；当前消息属于被删会话，不落盘
        const fresh: SessionMeta = { id: uid(), title: '新会话', updatedAt: Date.now() }
        set({ sessions: [fresh], sessionId: fresh.id, messages: [] })
        lsSet(SESSIONS_KEY, { list: [fresh], activeId: fresh.id })
        return
      }
      if (id === sessionId) {
        // 修复：切换前先把被删会话的当前消息落盘过（此处 id 已被删除，无需再 persist）
        const target = list[0]
        set({ sessions: list, sessionId: target.id, messages: loadMessages(target.id) })
        lsSet(SESSIONS_KEY, { list, activeId: target.id })
      } else {
        // 修复：删除非当前会话时，当前会话消息可能在上次切换后有新增，先落盘
        persistMessages(sessionId, messages)
        set({ sessions: list })
        lsSet(SESSIONS_KEY, { list, activeId: sessionId })
      }
    },

    clearMessages: () => {
      persistMessages(get().sessionId, [])
      set({ messages: [] })
    },
  }
})

export { uid }
