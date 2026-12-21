import { useCallback, useEffect, useState } from 'react'
import SettingsModelTab from './SettingsModelTab'
import SettingsAgentTab from './SettingsAgentTab'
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
import { Icon } from '../Chat/Sidebar';

type TabIcon = keyof typeof Icon

const TABS = [
  { key: 'interface', label: '界面', icon: 'DockPanel' },
  { key: 'model', label: '模型', icon: 'Box' },
  { key: 'agent', label: 'Agent', icon: 'Bot' },
  { key: 'memory', label: '记忆', icon: 'BookOpen' },
  { key: 'mcp', label: 'MCP', icon: 'Plug' },
  { key: 'skill', label: 'Skill', icon: 'Sparkles' },
  { key: 'shell', label: '本地工具', icon: 'Terminal' },
  { key: 'hooks', label: 'Hooks', icon: 'Webhook' },
  { key: 'channel', label: '渠道', icon: 'Send' },
  { key: 'cron', label: '定时任务', icon: 'Clock' },
  { key: 'web', label: '联网', icon: 'Globe' },
  { key: 'media', label: '媒体', icon: 'Film' },
  { key: 'runtime', label: '运行环境', icon: 'Server' },
] as const satisfies readonly { key: string; label: string; icon: TabIcon }[]

type TabKey = (typeof TABS)[number]['key']

const SETTINGS_HASH = '#/settings/'

/** 从 hash 读当前 Tab（#/settings/web → web）；没有或不认识则返回 null */
function tabFromHash(): TabKey | null {
  if (!window.location.hash.startsWith(SETTINGS_HASH)) return null
  const key = window.location.hash.slice(SETTINGS_HASH.length).split(/[/?#]/)[0]
  return (TABS as readonly { key: string }[]).some((t) => t.key === key) ? (key as TabKey) : null
}

/** 分类分组：分类栏里按「管什么」归堆，比 12 项平铺好扫 */
const GROUPS: { title: string; icon: TabIcon; keys: TabKey[] }[] = [
  { title: '常规', icon: 'Sliders', keys: ['interface', 'model', 'agent', 'memory'] },
  { title: '能力', icon: 'GridSquare', keys: ['mcp', 'skill', 'shell', 'hooks'] },
  { title: '连接', icon: 'Share', keys: ['channel', 'cron', 'web', 'media'] },
  { title: '系统', icon: 'Settings', keys: ['runtime'] },
]

const META_OF = Object.fromEntries(TABS.map((t) => [t.key, t])) as Record<TabKey, (typeof TABS)[number]>

/** 设置页面（原右侧抽屉，2026-12-18 页面化）：占满侧栏以外的主区，hash #/settings。
 *  左侧分组分类栏 + 右侧内容列（主区窄时分类栏折回横排，见 Settings.scss 容器查询）。
 *  顶栏与聊天/场景/统计页同构（汉堡键 + 标题）。 */
export default function SettingsPage({ onToggleSidebar, sidebarToggleLabel }: {
  onToggleSidebar: () => void
  sidebarToggleLabel: string
}) {
  const [tab, setTab] = useState<TabKey>(() => tabFromHash() ?? 'model')

  // 刷新/直链/前进后退：hash 里的 Tab 变了就切过去（点 Tab 走 pickTab 写 hash，再回到这里）
  useEffect(() => {
    const apply = () => {
      const key = tabFromHash()
      if (key) setTab(key)
    }
    window.addEventListener('hashchange', apply)
    return () => window.removeEventListener('hashchange', apply)
  }, [])

  // 点 Tab 写 hash：带 Tab 的地址刷新后回到原页，浏览器前进/后退能在 Tab 间走
  const pickTab = useCallback((key: TabKey) => {
    const target = SETTINGS_HASH + key
    if (window.location.hash !== target) window.location.hash = target
  }, [])

  return (
    <div className="settings-page">
      <header className="settings-page__header">
        <button
          type="button"
          className="chat-header__menu"
          onClick={onToggleSidebar}
          data-tip={sidebarToggleLabel}
          aria-label={sidebarToggleLabel}
        >
          <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round">
            <line x1="3" y1="6" x2="21" y2="6" /><line x1="3" y1="12" x2="21" y2="12" /><line x1="3" y1="18" x2="21" y2="18" />
          </svg>
        </button>
        <h1 className="settings-page__title">设置</h1>
      </header>
      <div className="settings-page__rule" />

      <div className="settings-layout">
        <nav className="settings-nav" aria-label="设置分类">
          {GROUPS.map((g) => {
            const GroupIcon = Icon[g.icon]
            return (
            <div key={g.title} className="settings-nav__group">
              <p className="settings-nav__title"><GroupIcon />{g.title}</p>
              {g.keys.map((key) => {
                const TabIcon = Icon[META_OF[key].icon]
                return (
                <button
                  key={key}
                  type="button"
                  className={`settings-tab-btn ${tab === key ? 'active' : ''}`}
                  aria-current={tab === key ? 'page' : undefined}
                  onClick={() => pickTab(key)}
                >
                  <TabIcon />
                  <span>{META_OF[key].label}</span>
                </button>
                )
              })}
            </div>
            )
          })}
        </nav>

        <div className="settings-page__body">
          {/* 保持挂载、hidden 切换：切 Tab 不丢未保存的编辑内容 */}
          <div hidden={tab !== 'interface'}><SettingsInterfaceTab /></div>
          <div hidden={tab !== 'model'}><SettingsModelTab /></div>
          <div hidden={tab !== 'agent'}><SettingsAgentTab /></div>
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
      </div>
    </div>
  )
}
