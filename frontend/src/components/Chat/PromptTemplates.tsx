import { useEffect, useState } from 'react'
import { useChatStore } from '../../stores/chatStore'
import type { PromptTemplate } from '../../templates/builtinTemplates'
import { randomTemplateId, useOverriddenIds, usePromptTemplateStore, useTemplates } from '../../stores/promptTemplateStore'
import { Icon } from './Sidebar'
import { TemplateIcon } from '../../templates/templateIcons'
import './PromptTemplates.scss';

/** 把模板内容填入输入框（复用 InputArea 的 quick-prompt 事件通道，场景中心同款）。 */
function fillInput(prompt: string) {
  window.dispatchEvent(new CustomEvent('quick-prompt', { detail: prompt }))
}

/** 把模板内容直接发送（InputArea 监听；生成中由 InputArea 侧忽略）。 */
function sendNow(prompt: string) {
  window.dispatchEvent(new CustomEvent('quick-send', { detail: prompt }))
}

/** 紧凑卡片（空状态网格）：点击填入，悬停出编辑小按钮。 */
function TemplateCard({ tpl, compact }: { tpl: PromptTemplate; compact?: boolean }) {
  const openEdit = usePromptTemplateStore((s) => s.openEdit)
  const closePicker = usePromptTemplateStore((s) => s.closePicker)
  return (
    <div className={compact ? 'tpl-card tpl-card--compact' : 'tpl-card'}>
      <button
        type="button"
        className="tpl-card__main"
        onClick={() => { fillInput(tpl.prompt); closePicker() }}
        data-tip={tpl.title}
      >
        <span className="tpl-card__head">
          <span className="tpl-card__icon" aria-hidden><TemplateIcon icon={tpl.icon} /></span>
          <span className="tpl-card__title">{tpl.title}</span>
        </span>
        {!compact && tpl.desc && <span className="tpl-card__desc">{tpl.desc}</span>}
      </button>
      <button
        type="button"
        className="tpl-card__edit"
        onClick={() => openEdit(tpl)}
        data-tip="编辑模板"
        aria-label={`编辑模板 ${tpl.title}`}
      >
        <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
          <path d="M12 20h9" /><path d="M16.5 3.5a2.121 2.121 0 0 1 3 3L7 19l-4 1 1-4Z" />
        </svg>
      </button>
    </div>
  )
}

/** 空会话页模板卡片网格：自定义在前、内置随后，超出部分走「查看全部」弹窗。 */
// 17 + 新建瓦片 = 18：宽屏（~1150px 网格宽 6 列）正好 3 整行；窄屏回流多行，
// 全部模板仍可经「查看全部」抽屉到达。
const EMPTY_VISIBLE = 17

export function EmptyTemplateCards() {
  const { loading, loadError, saving, resetToDefaults, openPicker, openEdit } = usePromptTemplateStore()
  const templates = useTemplates()
  const [resetConfirm, setResetConfirm] = useState(false)

  if (loading) return null
  const visible = templates.slice(0, EMPTY_VISIBLE)
  const remaining = templates.length - visible.length

  return (
    <div className="tpl-empty">
      <div className="tpl-empty__hint">
        <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
          <rect x="3" y="3" width="7" height="7" /><rect x="14" y="3" width="7" height="7" />
          <rect x="14" y="14" width="7" height="7" /><rect x="3" y="14" width="7" height="7" />
        </svg>
        <span>点击卡片直接填入输入框，悬停可编辑 · 也能新增自己的模板</span>
      </div>
      {loadError && <p className="tpl-error">{loadError}</p>}
      <div className="tpl-empty__grid-wrap">
        <div className="tpl-grid tpl-grid--compact">
          {visible.map((tpl) => <TemplateCard key={tpl.id} tpl={tpl} compact />)}
          <button type="button" className="tpl-add-tile" onClick={() => openEdit()}>
            <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" aria-hidden>
              <line x1="12" y1="5" x2="12" y2="19" /><line x1="5" y1="12" x2="19" y2="12" />
            </svg>
            <span>新建模板</span>
          </button>
        </div>
      </div>
      <div className="tpl-empty__actions">
        {remaining > 0 && (
          <button type="button" className="tpl-btn" onClick={openPicker}>
            查看全部 {templates.length} 个模板
          </button>
        )}
        <button
          type="button"
          className={`tpl-btn ${resetConfirm ? 'tpl-btn--danger' : ''}`}
          disabled={saving}
          onClick={() => (resetConfirm ? void resetToDefaults().then(() => setResetConfirm(false)) : setResetConfirm(true))}
        >
          {resetConfirm ? '确认恢复默认？' : '恢复默认模板'}
        </button>
      </div>
    </div>
  )
}

/** 输入框工具栏的模板按钮：随时打开选择弹窗（会话进行中也可用）。 */
export function TemplatePickerButton() {
  const openPicker = usePromptTemplateStore((s) => s.openPicker)
  return (
    <button
      type="button"
      className="input-area__tool-btn"
      onClick={openPicker}
      data-tip="提示词模板"
      aria-label="提示词模板"
    >
      <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
        <rect x="3" y="3" width="7" height="7" /><rect x="14" y="3" width="7" height="7" />
        <rect x="14" y="14" width="7" height="7" /><rect x="3" y="14" width="7" height="7" />
      </svg>
    </button>
  )
}

/** 模板选择抽屉（右侧滑出，同设置抽屉语言）：全部模板卡 + 新建瓦片 + 恢复默认。 */
function TemplatePickerDialog() {
  const { pickerOpen, closePicker, openEdit, saving, loadError, resetToDefaults } = usePromptTemplateStore()
  const templates = useTemplates()
  const [resetConfirm, setResetConfirm] = useState(false)
  if (!pickerOpen) return null

  return (
    <div className="tpl-backdrop" onMouseDown={(e) => { if (e.target === e.currentTarget) closePicker() }}>
      <aside className="tpl-drawer" role="dialog" aria-modal="true" aria-label="提示词模板">
        <div className="tpl-drawer__head">
          <span className="tpl-drawer__title">提示词模板</span>
          <button type="button" className="tpl-dialog__close" onClick={closePicker} aria-label="关闭"><Icon.X /></button>
        </div>
        <p className="tpl-drawer__hint">点击卡片直接填入输入框，悬停可编辑 · 也能新增自己的模板</p>
        {loadError && <p className="tpl-error tpl-drawer__error">{loadError}</p>}
        <div className="tpl-drawer__body">
          <div className="tpl-grid tpl-grid--full">
            {templates.map((tpl) => <TemplateCard key={tpl.id} tpl={tpl} />)}
            <button type="button" className="tpl-add-tile tpl-add-tile--full" onClick={() => openEdit()}>
              <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" aria-hidden>
                <line x1="12" y1="5" x2="12" y2="19" /><line x1="5" y1="12" x2="19" y2="12" />
              </svg>
              <span>新建模板</span>
              <span className="tpl-add-tile__desc">把常用工作流存成模板</span>
            </button>
          </div>
        </div>
        <div className="tpl-drawer__foot">
          <button
            type="button"
            className={`tpl-btn ${resetConfirm ? 'tpl-btn--danger' : ''}`}
            disabled={saving}
            onClick={() => (resetConfirm ? void resetToDefaults().then(() => setResetConfirm(false)) : setResetConfirm(true))}
          >
            {resetConfirm ? '确认恢复默认？' : '恢复默认模板'}
          </button>
        </div>
      </aside>
    </div>
  )
}

/** 模板编辑弹窗：新建/编辑通用；内置模板支持覆盖与恢复默认。 */
function TemplateEditDialog() {
  const {
    editing, closeEdit, upsert, remove, restoreOverride, saving, saveError,
  } = usePromptTemplateStore()
  const overridden = useOverriddenIds()
  const busy = useChatStore((s) => s.isProcessing && !!s.busySessions[s.sessionId])
  const [draft, setDraft] = useState<PromptTemplate | null>(editing)
  const [error, setError] = useState<string | null>(null)

  // 弹窗每次打开同步目标模板；关闭时本组件不渲染
  useEffect(() => {
    if (editing) {
      setDraft(editing)
      setError(null)
    }
  }, [editing])

  if (!editing || !draft) return null

  const isNew = draft.id === ''
  const isBuiltin = draft.builtin === true
  const isOverridden = overridden.has(draft.id)

  const set = (patch: Partial<PromptTemplate>) => setDraft((prev) => (prev ? { ...prev, ...patch } : prev))

  const onSave = async () => {
    const entry: PromptTemplate = {
      id: draft.id || randomTemplateId(),
      icon: draft.icon.trim() || 'pin',
      title: draft.title.trim(),
      desc: draft.desc.trim(),
      prompt: draft.prompt.trim(),
    }
    if (!entry.title || !entry.prompt) {
      setError('标题和提示词不能为空')
      return
    }
    if (await upsert(entry)) {
      closeEdit()
    }
  }

  const onFill = () => {
    const prompt = draft.prompt.trim()
    if (!prompt) {
      setError('标题和提示词不能为空')
      return
    }
    fillInput(prompt)
    closeEdit()
  }

  const onSend = () => {
    const prompt = draft.prompt.trim()
    if (!prompt) {
      setError('标题和提示词不能为空')
      return
    }
    if (busy) return
    sendNow(prompt)
    closeEdit()
  }

  return (
    <div className="tpl-overlay">
      <div className="tpl-dialog" role="dialog" aria-modal="true" aria-label={isNew ? '新建提示词模板' : '编辑提示词模板'}>
        <div className="tpl-dialog__head">
          <span className="tpl-dialog__title">{isNew ? '新建提示词模板' : '编辑提示词模板'}</span>
          <button type="button" className="tpl-dialog__close" onClick={closeEdit} aria-label="关闭"><Icon.X /></button>
        </div>
        <div className="tpl-form">
          <div className="tpl-form__row">
            <label className="tpl-form__field tpl-form__field--icon">
              <span>图标</span>
              <input value={draft.icon} maxLength={8} onChange={(e) => set({ icon: e.target.value })} />
            </label>
            <label className="tpl-form__field">
              <span>标题</span>
              <input
                value={draft.title}
                maxLength={120}
                placeholder="卡片上显示的短标题"
                onChange={(e) => set({ title: e.target.value })}
              />
            </label>
          </div>
          <label className="tpl-form__field">
            <span>说明</span>
            <input
              value={draft.desc}
              maxLength={200}
              placeholder="一句话说明，显示在卡片上"
              onChange={(e) => set({ desc: e.target.value })}
            />
          </label>
          <label className="tpl-form__field">
            <span>提示词</span>
            <textarea
              value={draft.prompt}
              rows={10}
              placeholder="完整提示词，发送给 HiMate 的内容"
              className="tpl-form__prompt"
              onChange={(e) => set({ prompt: e.target.value })}
            />
          </label>
          {(error || saveError) && <p className="tpl-error">{error ?? saveError}</p>}
        </div>
        <div className="tpl-dialog__foot tpl-dialog__foot--split">
          <div className="tpl-dialog__foot-group">
            {isBuiltin && isOverridden && (
              <button type="button" className="tpl-btn" disabled={saving} onClick={() => void restoreOverride(draft).then((ok) => ok && closeEdit())}>
                恢复默认
              </button>
            )}
            {!isNew && (
              <button type="button" className="tpl-btn tpl-btn--danger" disabled={saving} onClick={() => void remove(draft).then((ok) => ok && closeEdit())}>
                {isBuiltin ? '移出模板库' : '删除'}
              </button>
            )}
          </div>
          <div className="tpl-dialog__foot-group">
            <button type="button" className="tpl-btn" onClick={onFill}>填入输入框</button>
            <button type="button" className="tpl-btn" disabled={busy} onClick={onSend} data-tip={busy ? '当前会话生成中' : undefined}>
              直接发送
            </button>
            <button type="button" className="tpl-btn tpl-btn--primary" disabled={saving} onClick={() => void onSave()}>
              {saving ? '保存中…' : '保存修改'}
            </button>
          </div>
        </div>
      </div>
    </div>
  )
}

/** 两个弹窗的统一挂载点（ChatWindow 渲染一次；入口按钮只负责开）。 */
export function PromptTemplateDialogs() {
  return (
    <>
      <TemplatePickerDialog />
      <TemplateEditDialog />
    </>
  )
}
