import { create } from 'zustand'

/** 主区视图：chat=聊天 / scenes=场景中心页面。
 *  放 store 而非 ChatWindow 本地 state：Sidebar 要据它点亮导航项 active 态
 *  （原先靠单向 window 事件中转，Sidebar 永远不知道当前视图，rail 态没 active 效果）。 */
export type MainView = 'chat' | 'scenes'

interface UiState {
  view: MainView
  setView: (view: MainView) => void
}

export const useUiStore = create<UiState>((set) => ({
  view: 'chat',
  setView: (view) => set({ view }),
}))
