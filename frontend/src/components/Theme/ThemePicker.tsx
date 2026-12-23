import { useEffect, useRef, useState } from 'react'
import { useThemeStore, resolveTheme, type ThemePref } from '../../stores/themeStore'
import { getTheme, themeHue } from '../../theme'
import './ThemePicker.scss';

/** 各主题的 accent 预览色（swatch 用，静态值——它展示的就是目标主题自己的主色） */
const ACCENT_SWATCH: Record<Exclude<ThemePref, 'system'>, string> = {
  'dark-klein': 'linear-gradient(135deg, #4d7cff, #22d3ee)',
  'dark-warm': 'linear-gradient(135deg, #fa6125, #fbbf24)',
  'dark-green': 'linear-gradient(135deg, #34d399, #2dd4bf)',
  'dark-pink': 'linear-gradient(135deg, #f472b6, #e879f9)',
  'dark-purple': 'linear-gradient(135deg, #a78bfa, #818cf8)',
  'light-klein': 'linear-gradient(135deg, #3b5bd9, #0891b2)',
  'light-warm': 'linear-gradient(135deg, #e0561f, #d97706)',
  'light-green': 'linear-gradient(135deg, #059669, #0d9488)',
  'light-pink': 'linear-gradient(135deg, #db2777, #be185d)',
  'light-purple': 'linear-gradient(135deg, #9333ea, #c026d3)',
}

const OPTIONS: Array<{ key: ThemePref; label: string }> = [
  { key: 'system', label: '跟随系统' },
  { key: 'dark-klein', label: '暗色 · 克莱因蓝' },
  { key: 'dark-warm', label: '暗色 · 暖橙' },
  { key: 'dark-green', label: '暗色 · 翠绿' },
  { key: 'dark-pink', label: '暗色 · 樱粉' },
  { key: 'dark-purple', label: '暗色 · 紫罗兰' },
  { key: 'light-klein', label: '亮色 · 克莱因蓝' },
  { key: 'light-warm', label: '亮色 · 暖橙' },
  { key: 'light-green', label: '亮色 · 翠绿' },
  { key: 'light-pink', label: '亮色 · 樱粉' },
  { key: 'light-purple', label: '亮色 · 紫罗兰' },
]

/** 顶栏主题快捷切换：按钮反映当前生效明暗，点击弹出 11 项菜单（跟随系统 + 10 主题） */
export default function ThemePicker() {
  const themePref = useThemeStore((s) => s.themePref)
  const systemDark = useThemeStore((s) => s.systemDark)
  const setThemePref = useThemeStore((s) => s.setThemePref)
  const accent = useThemeStore((s) => s.accent)
  const setAccent = useThemeStore((s) => s.setAccent)
  const [open, setOpen] = useState(false)
  const boxRef = useRef<HTMLDivElement>(null)

  const resolved = resolveTheme(themePref, systemDark)
  const lightMode = resolved.startsWith('light')
  const baseTheme = getTheme(resolved)
  // 取色器初始值：有自定义用自定义，否则用当前主题的 accent 种子
  const seedHex = accent ?? baseTheme?.colors.primary ?? '#4d7cff'
  const hue = baseTheme ? themeHue(baseTheme) : 0

  // 点击外部关闭
  useEffect(() => {
    if (!open) return
    const onDoc = (e: MouseEvent) => {
      if (boxRef.current && !boxRef.current.contains(e.target as Node)) {
        setOpen(false)
      }
    }
    document.addEventListener('mousedown', onDoc)
    return () => document.removeEventListener('mousedown', onDoc)
  }, [open])

  const pick = (pref: ThemePref) => {
    setThemePref(pref)
    setOpen(false)
  }

  /** 取色器回调：input type=color 只给 #rrggbb，直接交给 store 做 OKLCH 重染 */
  const onAccentChange = (e: React.ChangeEvent<HTMLInputElement>) => {
    setAccent(e.target.value)
  }

  return (
    <div className="theme-picker" ref={boxRef}>
      <button
        type="button"
        className="theme-picker__trigger"
        onClick={() => setOpen((v) => !v)}
        data-tip={`主题：${OPTIONS.find((o) => o.key === themePref)?.label ?? ''}`}
        aria-label="切换主题"
        aria-expanded={open}
      >
        {lightMode ? (
          // 太阳（亮色生效中）
          <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
            <circle cx="12" cy="12" r="4" />
            <path d="M12 2v2M12 20v2M4.93 4.93l1.41 1.41M17.66 17.66l1.41 1.41M2 12h2M20 12h2M4.93 19.07l1.41-1.41M17.66 6.34l1.41-1.41" />
          </svg>
        ) : (
          // 月亮（暗色生效中）
          <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
            <path d="M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z" />
          </svg>
        )}
      </button>

      {open && (
        <div className="theme-picker__menu" role="listbox">
          {OPTIONS.map((o) => (
            <button
              key={o.key}
              type="button"
              className={`theme-picker__option ${themePref === o.key ? 'selected' : ''}`}
              role="option"
              aria-selected={themePref === o.key}
              onClick={() => pick(o.key)}
            >
              {o.key !== 'system' && (
                <span className="theme-picker__swatch" style={{ background: ACCENT_SWATCH[o.key as Exclude<ThemePref, 'system'>] }} />
              )}
              <span className="theme-picker__option-main">
                <span className="theme-picker__option-name">
                  {o.label}
                  {o.key === 'system' && (
                    <em className="theme-picker__badge">当前系统·{systemDark ? '深色' : '浅色'}</em>
                  )}
                </span>
              </span>
              {themePref === o.key && (
                <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.5" strokeLinecap="round" strokeLinejoin="round">
                  <polyline points="20 6 9 17 4 12" />
                </svg>
              )}
            </button>
          ))}

          {/* 自定义强调色：取色器 + 色相读数 + 恢复默认 */}
          <div className="theme-picker__accent">
            <label className="theme-picker__accent-label">
              <span className="theme-picker__accent-title">强调色</span>
              <span className="theme-picker__accent-hex">
                {accent ? accent.toUpperCase() : `主题默认 · ${hue}°`}
              </span>
              <input
                type="color"
                className="theme-picker__accent-input"
                value={seedHex}
                onChange={onAccentChange}
                aria-label="自定义强调色"
              />
            </label>
            {accent && (
              <button
                type="button"
                className="theme-picker__accent-reset"
                onClick={() => setAccent(null)}
                title="恢复主题自带强调色"
              >
                恢复默认
              </button>
            )}
          </div>
        </div>
      )}
    </div>
  )
}
