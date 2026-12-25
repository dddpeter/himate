import type { SessionMeta } from '../../stores/chatStore'

/**
 * 侧栏「进行中」分区的成员推导（2026-12-25）。
 *
 * 口径（用户原话）：显示正在运行、或完成后没有点击的会话；完成的会话后来被点进去了，
 * 要等 active 离开该会话（`leftIds`）才移出分组——点进那一刻不移出，否则正在看的那行
 * 会当场从组里消失，像会话丢了。
 *
 * @param liveIds      正在运行的会话（本浏览器标记 ∪ 服务端活跃流，已过滤用户叫停的旧流）
 * @param doneIds      已完成且未读的会话（调用方按各自「完成勾」语义算好）
 * @param leftIds      已完成后被看过并离开的会话——排除出组；会话重新 live 时应由调用方清掉
 * @param sessions     当前会话列表（用于剔除已删除/已归档的）
 * @param pinnedIds    置顶会话：不在本组出现（置顶区已常驻可见，重复占两处反而分不清主入口）
 * @returns 有序的成员 id：先运行中、后完成未读，各自保持 sessions 原顺序
 */
export function attentionSessionIds(input: {
  liveIds: Iterable<string>
  doneIds: Iterable<string>
  leftIds: Set<string>
  sessions: SessionMeta[]
  pinnedOnly?: boolean
}): string[] {
  const { liveIds, doneIds, leftIds, sessions } = input
  const excluded = input.pinnedOnly ? new Set(sessions.filter((s) => s.pinned).map((s) => s.id)) : new Set<string>()
  const liveSet = new Set(liveIds)
  const doneSet = new Set(doneIds)
  const out: string[] = []
  const seen = new Set<string>()
  for (const s of sessions) {
    if (s.archived) continue
    if (excluded.has(s.id)) continue
    const live = liveSet.has(s.id)
    const done = !live && doneSet.has(s.id) && !leftIds.has(s.id)
    if (!live && !done) continue
    if (seen.has(s.id)) continue
    seen.add(s.id)
    out.push(s.id)
  }
  return out
}

/**
 * 分区折叠时是否仍把成员从下方项目/未分组分组里隐去。
 *
 * 折叠 = 用户主动收起这个分区，此刻成员必须回落到原分组——否则一折叠会话就从整个
 * 列表消失，等于把东西藏了。未折叠才隐去，保证同一会话只出现在一处。
 */
export function hidesAttentionFromGroups(memberCount: number, collapsed: boolean): boolean {
  return memberCount > 0 && !collapsed
}
