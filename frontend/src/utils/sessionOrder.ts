/**
 * 侧栏会话排序（纯函数，便于自检）。
 *
 * 规则只有一条：按创建日期倒序（最新创建在前）。
 * 排序键稳定——点开/发消息/流式更新都不动顺序，列表不再因交互跳动；
 * 调用方 useMemo 按 sessions 引用缓存即可，不必每次渲染重排。
 */
export interface SortableSession {
  id: string
  createdAt?: number
  updatedAt: number
}

export function sortSessionsByCreated<T extends SortableSession>(sessions: T[]): T[] {
  return [...sessions].sort((a, b) => (b.createdAt ?? b.updatedAt) - (a.createdAt ?? a.updatedAt))
}
