/**
 * 应用级快捷键绑定（2026-12-25）。
 *
 * 与 InputArea 的分工：
 * - 输入框内的编辑类快捷键（撤销/重做/清空/Tab 补全/Esc）由 InputArea 自己处理，
 *   它需要 textarea 元素与光标信息，放全局层反而绕。
 * - 这里只放「作用于整个应用」的动作：切会话、新会话、切视图、切侧栏、停止生成等。
 *
 * 所有绑定的 allowInInput 语义：在输入框里打字时不该被抢的键一律不开（例如 Ctrl+N
 * 开了会在打字时误触发新会话）。确实需要输入框内也生效的（如 Ctrl+Enter 发送）由
 * InputArea 自行处理。
 */

import { useEffect } from 'react'
import { useChatStore, visibleActiveStreams } from '../stores/chatStore'
import { useUiStore } from '../stores/uiStore'
import { registerShortcuts, type ShortcutDef } from '../utils/shortcuts'

/** 快捷键触发的「滚动到最新」事件名：MessageList 监听后跳到底部 */
export const SCROLL_TO_BOTTOM_EVENT = 'himate:scroll-to-bottom'

export function useAppShortcuts(): void {
  useEffect(() => {
    const defs: ShortcutDef[] = [
      // ===== 会话 =====
      {
        id: 'session.new',
        combo: 'mod+n',
        label: '新建会话',
        group: '会话',
        run: () => {
          useChatStore.getState().newSession()
          useUiStore.getState().setView('chat')
        },
      },
      {
        id: 'session.prev',
        combo: 'mod+[',
        label: '上一个会话',
        group: '会话',
        run: () => stepSession(-1),
      },
      {
        id: 'session.next',
        combo: 'mod+]',
        label: '下一个会话',
        group: '会话',
        run: () => stepSession(1),
      },
      {
        id: 'session.search',
        combo: 'mod+k',
        label: '搜索会话',
        group: '会话',
        run: () => window.dispatchEvent(new CustomEvent('himate:focus-session-search')),
      },

      // ===== 消息区 =====
      {
        id: 'chat.bottom',
        combo: 'mod+arrowdown',
        label: '跳到底部（最新消息）',
        group: '消息区',
        allowInInput: true,
        run: () => window.dispatchEvent(new CustomEvent(SCROLL_TO_BOTTOM_EVENT)),
      },
      {
        id: 'chat.stop',
        combo: 'mod+.',
        label: '停止生成',
        group: '消息区',
        // 输出中且当前会话在跑才响应；不在跑时什么都不做，交还浏览器
        when: () => {
          const s = useChatStore.getState()
          // 用 visibleActiveStreams 而非裸 activeStreams：用户已叫停的旧流仍在服务端列着，
          // 不加过滤会让快捷键在「看起来没在跑」时仍抢走浏览器原生 Ctrl+.
          return visibleActiveStreams(s).some((a) => a.sessionId === s.sessionId)
        },
        run: () => window.dispatchEvent(new CustomEvent('himate:stop-stream')),
      },

      // ===== 视图 =====
      {
        id: 'view.chat',
        combo: 'mod+1',
        label: '切到聊天',
        group: '视图',
        run: () => useUiStore.getState().setView('chat'),
      },
      {
        id: 'view.git',
        combo: 'mod+2',
        label: '打开 Git 面板',
        group: '视图',
        run: () => useUiStore.getState().setView('git'),
      },
      {
        id: 'view.scenes',
        combo: 'mod+3',
        label: '打开场景',
        group: '视图',
        run: () => useUiStore.getState().setView('scenes'),
      },
      {
        id: 'view.settings',
        combo: 'mod+,',
        label: '打开设置',
        group: '视图',
        run: () => useUiStore.getState().setView('settings'),
      },

      // ===== 界面 =====
      {
        id: 'ui.sidebar',
        combo: 'mod+b',
        label: '收起 / 展开侧栏',
        group: '界面',
        run: () => {
          const ui = useUiStore.getState()
          ui.setSidebarMode(ui.sidebarMode === 'wide' ? 'rail' : 'wide')
        },
      },
      {
        id: 'ui.help',
        combo: 'mod+/',
        label: '快捷键一览',
        group: '界面',
        run: () => window.dispatchEvent(new CustomEvent('himate:toggle-shortcuts-help')),
      },
    ]

    return registerShortcuts(defs)
  }, [])
}

/**
 * 在会话列表里前后跳（跳过归档）。顺序口径与侧栏展示一致：置顶在前、其余按最近活动。
 * 这里只做「按 sessions 数组顺序循环」，与侧栏是否折叠无关——快捷键不该受折叠态影响。
 */
function stepSession(delta: number): void {
  const s = useChatStore.getState()
  const list = (s.sessions || []).filter((x) => !x.archived)
  if (list.length < 2) return
  const idx = list.findIndex((x) => x.id === s.sessionId)
  if (idx < 0) return
  const next = (idx + delta + list.length) % list.length
  s.switchSession(list[next].id)
  useUiStore.getState().setView('chat')
}
