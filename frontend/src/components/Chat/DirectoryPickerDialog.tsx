import { useCallback, useEffect, useRef, useState } from 'react'
import { fsBrowseDirs, type FsDirEntry } from '../../api/client'
import { Icon } from './Sidebar'
import './DirectoryPickerDialog.scss';

interface Props {
  open: boolean
  /** 确认选择（返回选中目录的绝对路径） */
  onPick: (path: string) => void
  onClose: () => void
}

/**
 * 目录选择对话框：浏览文件系统选目录（后端 /fs/dirs 只列子目录，不做写操作）。
 *
 * <p>path 为空 = 文件系统根（Windows 盘符列表）；点子目录进入，点「上一级」返回，
 * 「选择当前目录」确认。为什么不用 Tauri 原生对话框：本应用 UI 与 API 同源、
 * Tauri IPC 刻意未启用（见 PLAN-DESKTOP），后端浏览方案在桌面与纯浏览器里行为一致。
 */
export default function DirectoryPickerDialog({ open, onPick, onClose }: Props) {
  const [currentPath, setCurrentPath] = useState('')
  const [parent, setParent] = useState<string | null>(null)
  const [dirs, setDirs] = useState<FsDirEntry[]>([])
  const [loading, setLoading] = useState(false)
  const [error, setError] = useState<string | null>(null)

  const load = useCallback(async (path: string) => {
    setLoading(true)
    setError(null)
    const result = await fsBrowseDirs(path || undefined)
    setLoading(false)
    if (!result) {
      setError('无法读取该目录（不存在或无权限）')
      return
    }
    setCurrentPath(result.path)
    setParent(result.parent)
    setDirs(result.dirs)
  }, [])

  // onClose 来自父组件的内联箭头，每次父渲染都是新引用——若进 effect 依赖，
  // 父组件任何重渲染（store 轮询/流式更新）都会重跑本 effect，把视图打回盘符列表。
  // 用 ref 固定身份，effect 只真正依赖 open。
  const onCloseRef = useRef(onClose)
  useEffect(() => {
    onCloseRef.current = onClose
  })

  useEffect(() => {
    if (!open) return
    setError(null)
    void load('')
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onCloseRef.current()
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [open, load])

  if (!open) return null

  const canSelect = currentPath !== ''
  // 根视图（currentPath 为空）时两个导航按钮都无意义；盘符根（parent=null 但已进入）
  // 「上一级」不可用，但「此电脑」必须可用——否则进了盘符就回不去盘符列表
  const atRootsView = currentPath === ''

  return (
    <div className="dir-picker__overlay">
      <div className="dir-picker" role="dialog" aria-modal="true" aria-label="选择目录">
        <div className="dir-picker__head">
          <span className="dir-picker__title">选择目录</span>
          <button type="button" className="dir-picker__close" onClick={onClose} aria-label="关闭"><Icon.X /></button>
        </div>

        <div className="dir-picker__path" data-tip={currentPath || '文件系统根'}>
          <code>{currentPath || '此电脑'}</code>
          <button
            type="button"
            className="dir-picker__up"
            disabled={loading || !parent}
            onClick={() => void load(parent ?? '')}
          >
            上一级
          </button>
          <button
            type="button"
            className="dir-picker__up"
            disabled={loading || atRootsView}
            onClick={() => void load('')}
            data-tip="回到盘符列表"
          >
            此电脑
          </button>
        </div>

        <div className="dir-picker__list">
          {loading && <p className="dir-picker__hint">读取中…</p>}
          {!loading && error && <p className="dir-picker__error">{error}</p>}
          {!loading && !error && !dirs.length && <p className="dir-picker__hint">没有子目录了。</p>}
          {!loading && dirs.map((d) => (
            <button
              key={d.path}
              type="button"
              className="dir-picker__item"
              data-tip={d.path}
              onClick={() => void load(d.path)}
            >
              <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
                <path d="M22 19a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h5l2 3h9a2 2 0 0 1 2 2z" />
              </svg>
              <span>{d.name}</span>
            </button>
          ))}
        </div>

        <div className="dir-picker__actions">
          <button type="button" className="dir-picker__btn" onClick={onClose}>取消</button>
          <button
            type="button"
            className="dir-picker__btn dir-picker__btn--primary"
            disabled={!canSelect || loading}
            onClick={() => onPick(currentPath)}
          >
            选择当前目录
          </button>
        </div>
      </div>
    </div>
  )
}
