import { useState } from 'react'
import SettingsModelTab from './SettingsModelTab'
import SettingsMemoryTab from './SettingsMemoryTab'
import SettingsSkillTab from './SettingsSkillTab'
import SettingsMcpTab from './SettingsMcpTab'
import SettingsShellTab from './SettingsShellTab'
import SettingsHooksTab from './SettingsHooksTab'
import SettingsChannelTab from './SettingsChannelTab'
import SettingsCronTab from './SettingsCronTab'
import SettingsWebTab from './SettingsWebTab'
import SettingsMediaTab from './SettingsMediaTab'
import SettingsInterfaceTab from './SettingsInterfaceTab'
import SettingsRuntimeTab from './SettingsRuntimeTab'
import './Settings.scss';
import './SettingsDrawer.scss';
import { Icon } from '../Chat/Sidebar';

const TABS = [
  { key: 'interface', label: '界面' },
  { key: 'model', label: '模型' },
  { key: 'memory', label: '记忆' },
  { key: 'mcp', label: 'MCP' },
  { key: 'skill', label: 'Skill' },
  { key: 'shell', label: '本地工具' },
  { key: 'hooks', label: 'Hooks' },
  { key: 'channel', label: '渠道' },
  { key: 'cron', label: '定时任务' },
  { key: 'web', label: '联网' },
  { key: 'media', label: '媒体' },
  { key: 'runtime', label: '运行环境' },
] as const

type TabKey = (typeof TABS)[number]['key']

/** 设置抽屉：右侧滑出，Tab 导航（界面/模型/记忆/MCP/Skill/本地工具/Hooks/渠道/定时任务/联网/媒体/运行环境）。 */
export default function SettingsDrawer({ onClose }: { onClose: () => void }) {
  const [tab, setTab] = useState<TabKey>('model')

  return (
    <>
      <div className="settings-backdrop" onClick={onClose} />
      <aside className="settings-drawer" role="dialog" aria-label="设置">
        <header className="settings-drawer__header">
          <h2>设置</h2>
          <button type="button" className="settings-drawer__close" onClick={onClose} aria-label="关闭设置"><Icon.X /></button>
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
          <div hidden={tab !== 'interface'}><SettingsInterfaceTab /></div>
          <div hidden={tab !== 'model'}><SettingsModelTab /></div>
          <div hidden={tab !== 'memory'}><SettingsMemoryTab /></div>
          <div hidden={tab !== 'skill'}><SettingsSkillTab /></div>
          <div hidden={tab !== 'mcp'}><SettingsMcpTab /></div>
          <div hidden={tab !== 'shell'}><SettingsShellTab /></div>
          <div hidden={tab !== 'hooks'}><SettingsHooksTab /></div>
          <div hidden={tab !== 'channel'}><SettingsChannelTab /></div>
          <div hidden={tab !== 'cron'}><SettingsCronTab /></div>
          <div hidden={tab !== 'web'}><SettingsWebTab /></div>
          <div hidden={tab !== 'media'}><SettingsMediaTab /></div>
          <div hidden={tab !== 'runtime'}><SettingsRuntimeTab /></div>
        </div>
      </aside>
    </>
  )
}
