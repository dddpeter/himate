import { useEffect, useMemo, useState } from 'react'
import type { SceneBadge, SceneDef } from '../../scenes/registry'
import { DEFAULT_CATEGORY, SCENES } from '../../scenes/registry'
import '../Settings/Settings.css'
import '../../scenes/scenes.css'

/**
 * 场景中心抽屉（v1.5 规模化重设计）：personal agent 场景化功能的聚合面。
 *
 * <p>两级视图承载几十到几百个场景：
 * <ul>
 *   <li><b>首页</b>：搜索框（名称/描述命中）+ 分类 chips 筛选 + 自适应卡片网格，
 *       每卡带异步徽章（如「今日已领」）；</li>
 *   <li><b>详情</b>：返回 + 场景标题 + Panel（面板自管理数据）。</li>
 * </ul>
 * 由 ChatWindow 监听 open-scenes 事件打开（与 open-settings 同一套解耦模式）。
 * 新场景在 scenes/registry.ts 注册即自动出现在网格，本组件零改动。
 */
export default function SceneCenterDrawer({ onClose }: { onClose: () => void }) {
  const [activeId, setActiveId] = useState<string | null>(null)
  const [query, setQuery] = useState('')
  const [category, setCategory] = useState<string>('全部')
  const [badges, setBadges] = useState<Record<string, SceneBadge | null>>({})

  // 徽章并行拉取（各场景 status 缺省则跳过；失败静默为无徽章）
  useEffect(() => {
    let alive = true
    for (const def of SCENES) {
      if (!def.status) continue
      def.status()
        .then((b) => {
          if (alive) setBadges((prev) => ({ ...prev, [def.id]: b ?? null }))
        })
        .catch(() => {
          if (alive) setBadges((prev) => ({ ...prev, [def.id]: null }))
        })
    }
    return () => {
      alive = false
    }
  }, [activeId]) // 从详情返回首页时刷新徽章

  const categories = useMemo(
    () => ['全部', ...Array.from(new Set(SCENES.map((s) => s.category || DEFAULT_CATEGORY)))],
    [],
  )

  const filtered = useMemo(() => {
    const q = query.trim().toLowerCase()
    return SCENES.filter((s) => {
      const cat = s.category || DEFAULT_CATEGORY
      if (category !== '全部' && cat !== category) return false
      if (!q) return true
      return (
        s.name.toLowerCase().includes(q)
        || s.description.toLowerCase().includes(q)
        || cat.toLowerCase().includes(q)
        || s.id.toLowerCase().includes(q)
      )
    })
  }, [query, category])

  const active = activeId ? SCENES.find((s) => s.id === activeId) ?? null : null

  return (
    <>
      <div className="settings-backdrop" onClick={onClose} />
      <aside className="settings-drawer scene-center" role="dialog" aria-label="场景中心">
        <header className="settings-drawer__header">
          <h2>场景中心{SCENES.length > 0 && <span className="scene-center__count">{SCENES.length}</span>}</h2>
          <button type="button" className="settings-drawer__close" onClick={onClose} aria-label="关闭场景中心">✕</button>
        </header>

        {active ? (
          <>
            <div className="scene-center__toolbar">
              <button
                type="button"
                className="scene-center__back"
                onClick={() => setActiveId(null)}
              >
                ‹ 返回
              </button>
            </div>
            <div className="settings-drawer__body">
              <div className="scene-detail">
                <div className="scene-detail__head">
                  <span className="scene-tile__icon scene-detail__icon"><active.icon /></span>
                  <div>
                    <div className="scene-detail__name">{active.name}</div>
                    <div className="scene-detail__desc">{active.description}</div>
                    <span className={`scene-card__badge scene-card__badge--${badges[active.id]?.tone ?? 'muted'}`}>
                      {badges[active.id]?.label ?? (active.category || DEFAULT_CATEGORY)}
                    </span>
                  </div>
                </div>
                {/* 面板自管理数据；key 保证切换场景时重新挂载刷新 */}
                <active.Panel key={active.id} />
              </div>
            </div>
          </>
        ) : (
          <>
            <div className="scene-center__toolbar">
              <input
                type="text"
                className="scene-center__search"
                placeholder={SCENES.length > 12 ? `在 ${SCENES.length} 个场景中搜索…` : '搜索场景…'}
                value={query}
                onChange={(e) => setQuery(e.target.value)}
              />
              {categories.length > 2 && (
                <div className="scene-center__chips">
                  {categories.map((c) => (
                    <button
                      key={c}
                      type="button"
                      className={`scene-chip ${category === c ? 'active' : ''}`}
                      onClick={() => setCategory(c)}
                    >
                      {c}
                    </button>
                  ))}
                </div>
              )}
            </div>
            <div className="settings-drawer__body">
              {filtered.length === 0 ? (
                <div className="scene-panel__empty">没有匹配「{query}」的场景</div>
              ) : (
                <div className="scene-grid">
                  {filtered.map((s) => {
                    const badge = badges[s.id]
                    return (
                      <button
                        key={s.id}
                        type="button"
                        className="scene-tile"
                        onClick={() => setActiveId(s.id)}
                      >
                        <span className="scene-tile__icon"><s.icon /></span>
                        <span className="scene-tile__name">{s.name}</span>
                        <span className="scene-tile__desc">{s.description}</span>
                        {badge && (
                          <span className={`scene-card__badge scene-card__badge--${badge.tone} scene-tile__badge`}>
                            {badge.label}
                          </span>
                        )}
                      </button>
                    )
                  })}
                </div>
              )}
            </div>
          </>
        )}
      </aside>
    </>
  )
}

export type { SceneDef }
