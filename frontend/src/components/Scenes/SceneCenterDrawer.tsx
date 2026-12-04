import { useState } from 'react'
import { SCENES } from '../../scenes/registry'
import '../Settings/Settings.css'

/**
 * 场景中心抽屉（PLAN-MEITUAN-COUPON 场景化前端框架）：
 * personal agent 场景化功能的聚合面——左侧场景导航（注册表驱动），右侧选中场景面板。
 *
 * <p>复用设置抽屉的滑出机制与共享样式类（settings-backdrop/settings-drawer），
 * 由 ChatWindow 监听 open-scenes 事件打开（与 open-settings 同一套解耦模式）。
 * 后续新场景在 scenes/registry.ts 注册即自动出现在导航，本组件零改动。
 */
export default function SceneCenterDrawer({ onClose }: { onClose: () => void }) {
  const [activeId, setActiveId] = useState<string>(SCENES[0]?.id ?? '')
  const active = SCENES.find((s) => s.id === activeId) ?? SCENES[0]

  return (
    <>
      <div className="settings-backdrop" onClick={onClose} />
      <aside className="settings-drawer" role="dialog" aria-label="场景中心">
        <header className="settings-drawer__header">
          <h2>场景中心</h2>
          <button type="button" className="settings-drawer__close" onClick={onClose} aria-label="关闭场景中心">✕</button>
        </header>
        <nav className="settings-tabs">
          {SCENES.map((s) => (
            <button
              key={s.id}
              type="button"
              className={`settings-tab-btn ${active?.id === s.id ? 'active' : ''}`}
              onClick={() => setActiveId(s.id)}
            >
              {s.name}
            </button>
          ))}
        </nav>
        <div className="settings-drawer__body">
          {active ? (
            <div className="settings-tab">
              <div className="settings-hint">{active.description}</div>
              {/* 面板自管理数据；key 保证切换场景时重新挂载刷新 */}
              <active.Panel key={active.id} />
            </div>
          ) : (
            <div className="scene-panel__empty">还没有已注册的场景</div>
          )}
        </div>
      </aside>
    </>
  )
}
