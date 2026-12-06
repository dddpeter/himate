import { create } from 'zustand'

/**
 * 文件预览全局态：任何事件处理器都能 `openFilePreview(path, filename)` 直开预览模态
 * （工具卡 👁 按钮、聊天附件行等），不依赖 React 上下文。无 persist——预览是瞬时视图。
 */
interface PreviewState {
  open: boolean
  /** 文件绝对路径（后端预览端点按它解析 + 白名单校验） */
  path: string
  /** 展示用文件名（缺省取 path 尾段） */
  filename: string
  openFilePreview: (path: string, filename?: string) => void
  closePreview: () => void
}

export const usePreviewStore = create<PreviewState>((set) => ({
  open: false,
  path: '',
  filename: '',
  openFilePreview: (path, filename) =>
    set({
      open: true,
      path,
      filename: filename || path.split(/[\\/]/).pop() || path,
    }),
  closePreview: () => set({ open: false }),
}))

/** 全局入口：事件处理器/工具卡直接调用，不经过 hook。 */
export function openFilePreview(path: string, filename?: string): void {
  usePreviewStore.getState().openFilePreview(path, filename)
}
