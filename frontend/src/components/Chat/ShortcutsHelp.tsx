import { useEffect, useMemo } from 'react'
import { comboLabel, listShortcuts } from '../../utils/shortcuts'
import { Icon } from './Sidebar'
import './ShortcutsHelp.scss'

interface Props {
  open: boolean
  onClose: () => void
}

/** 输入框内专属的固定条目：这些快捷键由 InputArea 自己处理，不走全局注册表 */
const INPUT_ENTRIES: { keys: string; label: string }[] = [
  { keys: 'Enter', label: '发送消息' },
  { keys: 'Shift+Enter', label: '换行' },
  { keys: 'Tab', label: '接受补全建议' },
  { keys: 'Esc', label: '关闭补全 / 斜杠菜单' },
  { keys: 'Ctrl+Z', label: '撤销输入（含提示词填入、清空等程序化改动）' },
  { keys: 'Ctrl+Shift+Z', label: '重做输入' },
  { keys: 'Ctrl+Y', label: '重做输入（备选键）' },
  { keys: 'Ctrl+U', label: '清空输入框（可撤销）' },
  { keys: 'Ctrl+`', label: '打开 / 收起终端' },
]

/**
 * 快捷键一览（Ctrl+/ 打开）。
 *
 * 全局部分从注册表实时读取——新增快捷键只需在 useAppShortcuts 里加一条带 label 的
 * 定义，这里自动出现，不用同步维护两份清单。
 */
export default function ShortcutsHelp({ open, onClose }: Props) {
  // 只在打开时读快照：注册表在组件挂载后才填满，用 open 触发重算
  const groups = useMemo(() => {
    if (!open) return [] as { name: string; items: { keys: string; label: string }[] }[]
    const byGroup = new Map<string, { keys: string; label: string }[]>()
    for (const d of listShortcuts()) {
      if (!d.label) continue
      const g = d.group || '其他'
      const arr = byGroup.get(g) || []
      arr.push({ keys: comboLabel(d.combo), label: d.label })
      byGroup.set(g, arr)
    }
    const out = [...byGroup.entries()].map(([name, items]) => ({ name, items }))
    out.push({ name: '输入框', items: INPUT_ENTRIES })
    return out
  }, [open])

  useEffect(() => {
    if (!open) return
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose()
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [open, onClose])

  if (!open) return null

  return (
    <div className="shortcuts-help__overlay" onClick={onClose}>
      <div
        className="shortcuts-help"
        role="dialog"
        aria-modal="true"
        aria-label="快捷键"
        onClick={(e) => e.stopPropagation()}
      >
        <div className="shortcuts-help__head">
          <span className="shortcuts-help__title">快捷键</span>
          <button type="button" className="shortcuts-help__close" onClick={onClose} aria-label="关闭">
            <Icon.X />
          </button>
        </div>
        <div className="shortcuts-help__body">
          {groups.map((g) => (
            <section className="shortcuts-help__group" key={g.name}>
              <h4 className="shortcuts-help__group-title">{g.name}</h4>
              <dl className="shortcuts-help__list">
                {g.items.map((it) => (
                  <div className="shortcuts-help__row" key={`${g.name}-${it.keys}`}>
                    <dt className="shortcuts-help__keys">
                      {it.keys.split(/[+＋]/).map((k, i) => (
                        <kbd className="shortcuts-help__key" key={`${it.keys}-${i}`}>{k}</kbd>
                      ))}
                    </dt>
                    <dd className="shortcuts-help__label">{it.label}</dd>
                  </div>
                ))}
              </dl>
            </section>
          ))}
        </div>
      </div>
    </div>
  )
}
