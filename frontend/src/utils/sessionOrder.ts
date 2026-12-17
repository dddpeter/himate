/**
 * 侧栏会话排序（纯函数，便于自检）。
 *
 * 规则：正在运行（live）的会话恒排本分区最前，其余按 updatedAt 倒序。
 * 点开任意会话会 bump updatedAt 使其上浮到首位，但上浮不得越过正在运行的会话——
 * 否则用户点一下别的会话，正在跑的那条就被挤到分区中部，跑完还得翻回去找。
 */
export interface SortableSession {
  id: string
  updatedAt: number
}

export function sortSessionsByRecency<T extends SortableSession>(sessions: T[], liveIds: Set<string>): T[] {
  return [...sessions].sort((a, b) => {
    const aLive = liveIds.has(a.id)
    const bLive = liveIds.has(b.id)
    if (aLive !== bLive) return aLive ? -1 : 1
    return b.updatedAt - a.updatedAt
  })
}
