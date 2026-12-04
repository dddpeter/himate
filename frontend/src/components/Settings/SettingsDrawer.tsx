import { useState } from 'react'
import SettingsModelTab from './SettingsModelTab'
import SettingsMemoryTab from './SettingsMemoryTab'
import './Settings.css'

const TABS = [
  { key: 'model', label: '模型' },
  { key: 'memory', label: '记忆' },
  { key: 'mcp', label: 'MCP' },
  { key: 'skill', label: 'Skill' },
  { key: 'shell', label: '本地工具' },
] as const

type TabKey = (typeof TABS)[number]['key']

/** 设置抽屉：右侧滑出，Tab 导航。MCP/Skill/本地工具为后续版本占位。 */
export default function SettingsDrawer({ onClose }: { onClose: () => void }) {
  const [tab, setTab] = useState<TabKey>('model')

  return (
    <>
      <div className="settings-backdrop" onClick={onClose} />
      <aside className="settings-drawer" role="dialog" aria-label="设置">
        <header className="settings-drawer__header">
          <h2>设置</h2>
          <button type="button" className="settings-drawer__close" onClick={onClose} aria-label="关闭设置">✕</button>
        </header>
        <nav className="settings-tabs">
          {TABS.map((t) => (
            <button
              key={t.key}
              type="button"
              className={`settings-tab-btn ${tab === t.key ? 'active' : ''}`}
              onClick={() => setTab(t.key)}
            >
              {t.label}
            </button>
          ))}
        </nav>
        <div className="settings-drawer__body">
          {/* 保持挂载、hidden 切换：切 Tab 不丢未保存的编辑内容 */}
          <div hidden={tab !== 'model'}><SettingsModelTab /></div>
          <div hidden={tab !== 'memory'}><SettingsMemoryTab /></div>
          {tab !== 'model' && tab !== 'memory' && (
            <p className="settings-hint">「{TABS.find((t) => t.key === tab)?.label}」管理将在后续版本提供。</p>
          )}
        </div>
      </aside>
    </>
  )
}
