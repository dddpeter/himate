import { useEffect, useMemo, useState } from 'react'
import type { SceneBadge } from '../../scenes/registry'
import { DEFAULT_CATEGORY, SCENES } from '../../scenes/registry'
import { Icon } from '../Chat/Sidebar'
import '../../scenes/scenes.scss';

/**
 * 场景中心页面（v2：原右侧抽屉升级为独立页面，占满侧栏以外的整个主区；
 * 内容左对齐铺满，不做居中限宽）。
 *
 * <p>卡片网格：搜索框（名称/描述命中）+ 分类 chips 筛选 + 自适应卡片网格，
 * 每卡带异步徽章（如「今日已领」）。点击卡片以弹窗展示场景面板——
 * 面板自管理数据，不再跳详情子页面。
 * 由 ChatWindow 监听 open-scenes 事件切换到本页面。
 * 新场景在 scenes/registry.ts 注册即自动出现在网格，本组件零改动。
 * 顶栏同款汉堡键（onToggleSidebar/sidebarToggleLabel 由 ChatWindow 注入）：
 * 窄屏开关覆盖层，桌面切换宽窄侧栏——与聊天顶栏行为一致。
 */
export default function SceneCenterPage({
  onToggleSidebar,
  sidebarToggleLabel,
}: {
  onToggleSidebar: () => void
  sidebarToggleLabel: string
}) {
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
  }, [activeId]) // 弹窗关闭时刷新徽章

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
    <section className="scene-page" aria-label="场景中心">
      <header className="scene-page__header">
        <button
          type="button"
          className="scene-page__menu"
          onClick={onToggleSidebar}
          data-tip={sidebarToggleLabel}
          aria-label={sidebarToggleLabel}
        >
          <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round">
            <line x1="3" y1="6" x2="21" y2="6" /><line x1="3" y1="12" x2="21" y2="12" /><line x1="3" y1="18" x2="21" y2="18" />
          </svg>
        </button>
        <h2>场景中心{SCENES.length > 0 && <span className="scene-center__count">{SCENES.length}</span>}</h2>
      </header>

      <div className="scene-page__body">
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

      {/* 场景面板弹窗：点卡片就地看着操作，不跳详情子页面 */}
      {active && (
        <div className="scene-modal-backdrop">
          <div
            className={`scene-modal scene-modal--${active.id}`}
            role="dialog"
            aria-label={active.name}
            onClick={(e) => e.stopPropagation()}
          >
            <header className="scene-modal__head">
              <span className="scene-tile__icon scene-detail__icon"><active.icon /></span>
              <div className="scene-modal__title">
                <div className="scene-detail__name">{active.name}</div>
                <div className="scene-detail__desc">{active.description}</div>
                <span className={`scene-card__badge scene-card__badge--${badges[active.id]?.tone ?? 'muted'}`}>
                  {badges[active.id]?.label ?? (active.category || DEFAULT_CATEGORY)}
                </span>
              </div>
              <button type="button" className="scene-modal__close" onClick={() => setActiveId(null)} aria-label="关闭">
                <Icon.X />
              </button>
            </header>
            <div className="scene-modal__body">
              {/* 面板自管理数据；key 保证切换场景时重新挂载刷新 */}
              <active.Panel key={active.id} />
            </div>
          </div>
        </div>
      )}
    </section>
  )
}
