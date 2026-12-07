import { useUiStore, type SidebarMode } from '../../stores/uiStore'
import { useThemeStore, type ThemePref } from '../../stores/themeStore'

const MODES: Array<{ value: SidebarMode; label: string }> = [
  { value: 'wide', label: '宽侧边（默认）' },
  { value: 'rail', label: '窄侧边（图标栏）' },
]

const THEME_LABEL: Record<ThemePref, string> = {
  system: '跟随系统',
  'dark-klein': '深色 · 克莱因蓝',
  'dark-warm': '深色 · 暖色',
  'dark-green': '深色 · 绿色',
  'dark-pink': '深色 · 樱粉',
  'dark-purple': '深色 · 紫罗兰',
  'light-klein': '浅色 · 克莱因蓝',
  'light-warm': '浅色 · 暖色',
  'light-green': '浅色 · 绿色',
  'light-pink': '浅色 · 樱粉',
  'light-purple': '浅色 · 紫罗兰',
}

/**
 * 界面 Tab：外观偏好（侧边栏默认布局等，纯前端 localStorage，不经后端）。
 *
 * <p>侧边栏偏好与顶栏汉堡键/侧栏收起键写同一份 uiStore 状态：此处改动立即生效，
 * 下次启动也按此恢复（出厂默认宽侧边，从未手动选择过的用户同样拿到宽侧边）。
 */
export default function SettingsInterfaceTab() {
  const sidebarMode = useUiStore((s) => s.sidebarMode)
  const setSidebarMode = useUiStore((s) => s.setSidebarMode)
  const themePref = useThemeStore((s) => s.themePref)

  return (
    <div className="settings-tab settings-interface">
      <section className="settings-memory__card">
        <div className="settings-memory__head">
          <span className="settings-memory__title">侧边栏默认布局</span>
          <span className="settings-memory__meta">桌面端生效，立即应用并记住</span>
        </div>
        <div className="settings-interface__modes">
          {MODES.map((m) => (
            <button
              key={m.value}
              type="button"
              className={`settings-btn ${sidebarMode === m.value ? 'settings-btn--primary' : ''}`}
              disabled={sidebarMode === m.value}
              onClick={() => setSidebarMode(m.value)}
            >
              {m.label}
            </button>
          ))}
        </div>
        <p className="settings-hint">
          即启动时的默认布局：宽侧边显示会话列表，窄侧边只留图标栏。
          窄屏（≤768px）下侧边栏始终为覆盖层，不受此设置影响。
          顶栏汉堡键与侧栏收起键的切换同样会记住。
        </p>
      </section>

      <section className="settings-memory__card">
        <div className="settings-memory__head">
          <span className="settings-memory__title">主题</span>
          <span className="settings-memory__meta">当前偏好：{THEME_LABEL[themePref]}</span>
        </div>
        <p className="settings-hint">
          深浅色与色系用顶栏右侧的主题按钮切换（跟随系统 / 显式主题），选择会记住。
        </p>
      </section>
    </div>
  )
}
