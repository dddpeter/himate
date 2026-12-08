import { useUiStore,
  CHAT_FONT_SIZE_MIN,
  CHAT_FONT_SIZE_MAX,
  CHAT_FONT_SIZE_DEFAULT,
  UI_FONT_SIZE_MIN,
  UI_FONT_SIZE_MAX,
  UI_FONT_SIZE_DEFAULT,
  FONT_FAMILY_OPTIONS,
  type SidebarMode } from '../../stores/uiStore'
import { useThemeStore, type ThemePref } from '../../stores/themeStore'

const MODES: Array<{ value: SidebarMode; label: string }> = [
  { value: 'wide', label: '宽侧边（默认）' },
  { value: 'rail', label: '窄侧边（图标栏）' },
]

/** 聊天字号档位：13.5 为历史默认基准，其余按需微调 */
const FONT_SIZES: number[] = [12, 13, 13.5, 14, 15, 16, 18, 20]

/** 界面字号档位：14 为 body 历史基准，范围略窄于聊天字号 */
const UI_FONT_SIZES: number[] = [12, 13, 14, 15, 16, 17, 18]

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

/** 主题分组渲染顺序：跟随系统单列，深色一族，浅色一族 */
const THEME_GROUPS: Array<{ title: string; prefs: ThemePref[] }> = [
  { title: '自动', prefs: ['system'] },
  { title: '深色', prefs: ['dark-klein', 'dark-warm', 'dark-green', 'dark-pink', 'dark-purple'] },
  { title: '浅色', prefs: ['light-klein', 'light-warm', 'light-green', 'light-pink', 'light-purple'] },
]

/**
 * 界面 Tab：外观偏好（主题 / 字号 / 字体族 / 侧边栏布局，纯前端 localStorage，不经后端）。
 *
 * <p>所有偏好改动立即生效并记住：主题走 themeStore（同顶栏主题按钮一份状态），
 * 字号/字体族经根节点 CSS 变量（--ui-font-size / --ui-font-family）与聊天区变量
 * （--chat-font-size / --chat-font-family）注入，见 App.tsx 与 ChatWindow。
 */
export default function SettingsInterfaceTab() {
  const sidebarMode = useUiStore((s) => s.sidebarMode)
  const setSidebarMode = useUiStore((s) => s.setSidebarMode)
  const chatFontSize = useUiStore((s) => s.chatFontSize)
  const setChatFontSize = useUiStore((s) => s.setChatFontSize)
  const uiFontSize = useUiStore((s) => s.uiFontSize)
  const setUiFontSize = useUiStore((s) => s.setUiFontSize)
  const uiFontFamily = useUiStore((s) => s.uiFontFamily)
  const setUiFontFamily = useUiStore((s) => s.setUiFontFamily)
  const chatFontFamily = useUiStore((s) => s.chatFontFamily)
  const setChatFontFamily = useUiStore((s) => s.setChatFontFamily)
  const themePref = useThemeStore((s) => s.themePref)
  const setThemePref = useThemeStore((s) => s.setThemePref)

  return (
    <div className="settings-tab settings-interface">
      <section className="settings-memory__card">
        <div className="settings-memory__head">
          <span className="settings-memory__title">主题</span>
          <span className="settings-memory__meta">当前偏好：{THEME_LABEL[themePref]}</span>
        </div>
        {THEME_GROUPS.map((g) => (
          <div key={g.title} className="settings-interface__theme-group">
            <span className="settings-interface__theme-title">{g.title}</span>
            <div className="settings-interface__modes">
              {g.prefs.map((p) => (
                <button
                  key={p}
                  type="button"
                  className={`settings-btn ${themePref === p ? 'settings-btn--primary' : ''}`}
                  disabled={themePref === p}
                  onClick={() => setThemePref(p)}
                >
                  {THEME_LABEL[p]}
                </button>
              ))}
            </div>
          </div>
        ))}
        <p className="settings-hint">
          「跟随系统」按系统深浅色自动落到克莱因蓝系；显式主题不受系统切换影响。顶栏主题按钮与此处同一份偏好。
        </p>
      </section>

      <section className="settings-memory__card">
        <div className="settings-memory__head">
          <span className="settings-memory__title">界面字号</span>
          <span className="settings-memory__meta">
            当前：{uiFontSize === UI_FONT_SIZE_DEFAULT ? `${uiFontSize}px（默认）` : `${uiFontSize}px`}
          </span>
        </div>
        <div className="settings-interface__modes">
          {UI_FONT_SIZES.filter((n) => n >= UI_FONT_SIZE_MIN && n <= UI_FONT_SIZE_MAX).map((n) => (
            <button
              key={n}
              type="button"
              className={`settings-btn ${uiFontSize === n ? 'settings-btn--primary' : ''}`}
              disabled={uiFontSize === n}
              onClick={() => setUiFontSize(n)}
            >
              {n === UI_FONT_SIZE_DEFAULT ? `${n}px（默认）` : `${n}px`}
            </button>
          ))}
        </div>
        <p className="settings-hint">侧栏、设置、输入框等整体界面文字的基准字号，立即生效并记住。</p>
      </section>

      <section className="settings-memory__card">
        <div className="settings-memory__head">
          <span className="settings-memory__title">界面字体</span>
          <span className="settings-memory__meta">
            当前：{FONT_FAMILY_OPTIONS.find((o) => o.value === uiFontFamily)?.label}
          </span>
        </div>
        <div className="settings-interface__modes">
          {FONT_FAMILY_OPTIONS.map((o) => (
            <button
              key={o.value || 'default'}
              type="button"
              className={`settings-btn ${uiFontFamily === o.value ? 'settings-btn--primary' : ''}`}
              disabled={uiFontFamily === o.value}
              onClick={() => setUiFontFamily(o.value)}
            >
              {o.label}
            </button>
          ))}
        </div>
        <p className="settings-hint">整体界面文字的字体族；「默认」跟随主题内置字体栈。</p>
      </section>

      <section className="settings-memory__card">
        <div className="settings-memory__head">
          <span className="settings-memory__title">聊天字号</span>
          <span className="settings-memory__meta">
            当前：{chatFontSize === CHAT_FONT_SIZE_DEFAULT ? `${chatFontSize}px（默认）` : `${chatFontSize}px`}
          </span>
        </div>
        <div className="settings-interface__modes">
          {FONT_SIZES.filter((n) => n >= CHAT_FONT_SIZE_MIN && n <= CHAT_FONT_SIZE_MAX).map((n) => (
            <button
              key={n}
              type="button"
              className={`settings-btn ${chatFontSize === n ? 'settings-btn--primary' : ''}`}
              disabled={chatFontSize === n}
              onClick={() => setChatFontSize(n)}
            >
              {n === CHAT_FONT_SIZE_DEFAULT ? `${n}px（默认）` : `${n}px`}
            </button>
          ))}
        </div>
        <p className="settings-hint">
          消息正文与标题按此基准缩放，立即生效并记住；输入框与侧栏等界面文字不受影响。
        </p>
      </section>

      <section className="settings-memory__card">
        <div className="settings-memory__head">
          <span className="settings-memory__title">聊天字体</span>
          <span className="settings-memory__meta">
            当前：{FONT_FAMILY_OPTIONS.find((o) => o.value === chatFontFamily)?.label}
          </span>
        </div>
        <div className="settings-interface__modes">
          {FONT_FAMILY_OPTIONS.map((o) => (
            <button
              key={o.value || 'default'}
              type="button"
              className={`settings-btn ${chatFontFamily === o.value ? 'settings-btn--primary' : ''}`}
              disabled={chatFontFamily === o.value}
              onClick={() => setChatFontFamily(o.value)}
            >
              {o.label}
            </button>
          ))}
        </div>
        <p className="settings-hint">消息气泡正文的字体族；「默认」跟随界面整体字体。</p>
      </section>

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
    </div>
  )
}
