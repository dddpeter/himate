import { useEffect, useMemo, useRef, useState } from 'react'
import { useChatStore } from '../../stores/chatStore'
import { fetchModelProfiles } from '../../api/client'
import type { ModelProfileView } from '../../types'
import ProviderBadge from '../ProviderBadge'
import './ModelPicker.scss';

const PROTOCOL_LABEL: Record<string, string> = {
  openai: 'OpenAI 兼容',
  anthropic: 'Anthropic',
  hqai: 'HQAI 网关',
  demo: '演示端点',
}

/** 选项第二行文本：档案名与模型标识同值时不重复展示同一串字。
 *  多数档案 name===model（导入时按模型名建档），不去重就会在两行各显示一遍。
 *  同值时退而展示协议标签（OpenAI 兼容 / Anthropic / …），信息不丢。 */
function metaTextOf(p: ModelProfileView): string {
  const model = p.model ?? ''
  const label = PROTOCOL_LABEL[p.protocol] || p.protocol
  if (model && model !== p.name) return model
  if (label && label !== p.name) return label
  return ''
}

/** 输入框工具栏模型选择器：下拉卡片按提供商分组（组头=徽章+名称），底部直达设置。
 *  挂载与每次展开时重新拉取档案（设置抽屉改动后回到输入框即最新）。
 */
export default function ModelPicker() {
  // 逐字段 selector（rerender-derived-state）：流式 token delta 不该重渲染模型选择器
  const sessionId = useChatStore((s) => s.sessionId)
  const sessionModels = useChatStore((s) => s.sessionModels)
  const setSessionModel = useChatStore((s) => s.setSessionModel)
  const [open, setOpen] = useState(false)
  const [profiles, setProfiles] = useState<ModelProfileView[]>([])
  const [defaultId, setDefaultId] = useState('')
  const boxRef = useRef<HTMLDivElement>(null)

  const load = () => {
    void fetchModelProfiles().then((r) => {
      if (r) {
        setProfiles(r.profiles)
        setDefaultId(r.defaultId)
      }
    })
  }
  // 挂载拉一次；之后每次展开重拉，替代旧的 refresh.version 外部驱动
  useEffect(load, [])
  const toggle = () => {
    if (!open) load()
    setOpen(!open)
  }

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

  // 当前选中（会话级选择，缺省=默认档案 id 或空）
  const currentId = sessionModels[sessionId] || defaultId
  // 关闭的档案不进选择器（设置里可重新启用）
  const selectable = profiles.filter((p) => p.enabled !== false)
  const current = selectable.find((p) => p.id === currentId)
  const currentLabel = current ? current.name : '默认模型'

  // 按提供商分组（档案已按创建时间正序，组按首见顺序排列；无主档案按协议名兜底成组）
  const groups = useMemo(() => {
    const byName = new Map<string, ModelProfileView[]>()
    for (const p of selectable) {
      const key = p.providerName || PROTOCOL_LABEL[p.protocol] || p.protocol
      const list = byName.get(key)
      if (list) {
        list.push(p)
      } else {
        byName.set(key, [p])
      }
    }
    return [...byName.entries()].map(([name, list]) => ({
      name,
      color: list.find((p) => p.providerColor)?.providerColor,
      profiles: list,
    }))
  }, [selectable])

  const choose = (id: string) => {
    setSessionModel(sessionId, id === defaultId ? '' : id)
    setOpen(false)
  }

  return (
    <div className="model-picker" ref={boxRef}>
      <button
        type="button"
        className="model-picker__trigger"
        onClick={toggle}
        data-tip={current?.model || '服务端默认模型'}
        aria-label="选择模型"
        aria-expanded={open}
      >
        {current?.providerName && (
          <ProviderBadge name={current.providerName} color={current.providerColor} size="sm" />
        )}
        <span className="model-picker__name">{currentLabel}</span>
        <svg className="model-picker__chevron" width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.5" strokeLinecap="round" strokeLinejoin="round">
          <polyline points="6 9 12 15 18 9" />
        </svg>
      </button>

      {open && (
        <div className="model-picker__menu" role="listbox">
          <ul className="model-picker__list">
            {selectable.length === 0 && (
              <li className="model-picker__empty">没有启用的档案，去设置里启用或添加</li>
            )}
            {groups.map((g) => (
              <li key={g.name} className="model-picker__group">
                <div className="model-picker__group-head">
                  <ProviderBadge name={g.name} color={g.color} size="sm" />
                  <span className="model-picker__group-count">{g.profiles.length}</span>
                </div>
                <ul className="model-picker__group-list">
                  {g.profiles.map((p) => (
                    <li key={p.id}>
                      <button
                        type="button"
                        className={`model-picker__option ${p.id === currentId ? 'selected' : ''}`}
                        role="option"
                        aria-selected={p.id === currentId}
                        onClick={() => choose(p.id)}
                      >
                        <span className="model-picker__option-main">
                          <span className="model-picker__option-name">
                            {p.name}
                            {p.isDefault && <em className="model-picker__badge">默认</em>}
                          </span>
                          {/* 档案名与模型标识同值时不重复渲染第二行（很多档案 name===model） */}
                          {metaTextOf(p) && (
                            <span className="model-picker__option-meta">{metaTextOf(p)}</span>
                          )}
                        </span>
                        {p.id === currentId && (
                          <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.5" strokeLinecap="round" strokeLinejoin="round">
                            <polyline points="20 6 9 17 4 12" />
                          </svg>
                        )}
                      </button>
                    </li>
                  ))}
                </ul>
              </li>
            ))}
          </ul>
          <button
            type="button"
            className="model-picker__manage"
            onClick={() => {
              setOpen(false)
              window.dispatchEvent(new CustomEvent('open-settings'))
            }}
          >
            <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
              <circle cx="12" cy="12" r="3" />
              <path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 1 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 1 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 1 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9a1.65 1.65 0 0 0 1.51 1H21a2 2 0 1 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z" />
            </svg>
            管理模型档案
          </button>
        </div>
      )}
    </div>
  )
}
