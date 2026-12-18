import { useCallback, useEffect, useState } from 'react'
import {
  createCronJob,
  deleteCronJob,
  fetchCronJobs,
  runCronJobNow,
  setCronJobEnabled,
  updateCronJob,
} from '../../api/client'
import type { CronJobView } from '../../api/client'
import { useChatStore } from '../../stores/chatStore'
import './SettingsCronTab.scss';

const STATUS_LABEL: Record<string, string> = {
  ok: '正常',
  error: '失败',
  missed: '已错过',
}

/**
 * 定时任务 Tab（PLAN-CAPABILITY-UPGRADES 一）：任务列表（启停/手跑/删除）+ 新建表单。
 * 模型也能经工具自建任务（只能绑当前会话）；这里可跨会话总览。
 */
export default function SettingsCronTab() {
  const sessions = useChatStore((s) => s.sessions)
  const [jobs, setJobs] = useState<CronJobView[]>([])
  const [loadError, setLoadError] = useState<string | null>(null)
  const [msg, setMsg] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const [form, setForm] = useState({ name: '', scheduleSpec: '', sessionId: '', prompt: '', taskType: 'TEXT' })
  // 行内编辑：editingId=正在编辑的任务 id，editForm 为其可编辑字段的草稿
  const [editingId, setEditingId] = useState<string | null>(null)
  const [editForm, setEditForm] = useState({ name: '', scheduleSpec: '', prompt: '', taskType: 'TEXT' })

  const startEdit = (j: CronJobView) => {
    setEditingId(j.id)
    setEditForm({ name: j.name, scheduleSpec: j.scheduleSpec, prompt: j.prompt, taskType: j.taskType })
  }
  const cancelEdit = () => setEditingId(null)

  const load = useCallback(async () => {
    try {
      setJobs(await fetchCronJobs())
      setLoadError(null)
    } catch {
      setLoadError('加载失败：无法连接后端服务')
    }
  }, [])

  useEffect(() => { void load() }, [load])
  useEffect(() => {
    if (!msg && !error) return
    const t = setTimeout(() => { setMsg(null); setError(null) }, 5000)
    return () => clearTimeout(t)
  }, [msg, error])

  const sessionName = (id: string) => sessions.find((s) => s.id === id)?.title ?? id

  const act = async (fn: () => Promise<{ ok: boolean; error?: string }>, okMsg: string) => {
    setBusy(true)
    const r = await fn()
    setBusy(false)
    if (r.ok) { setMsg(okMsg); await load() } else { setError(r.error ?? '操作失败') }
  }

  const create = async () => {
    if (!form.name.trim() || !form.scheduleSpec.trim() || !form.sessionId || !form.prompt.trim()) {
      setError('名称、触发描述、绑定会话、投递内容都不能为空')
      return
    }
    setBusy(true)
    const r = await createCronJob(form)
    setBusy(false)
    if (r.ok) {
      setMsg('任务已创建：' + (r.job?.name ?? form.name))
      setForm({ name: '', scheduleSpec: '', sessionId: '', prompt: '', taskType: form.taskType })
      await load()
    } else {
      setError(r.error ?? '创建失败')
    }
  }

  const saveEdit = async () => {
    if (!editingId) return
    if (!editForm.name.trim() || !editForm.scheduleSpec.trim() || !editForm.prompt.trim()) {
      setError('名称、触发描述、投递内容都不能为空')
      return
    }
    setBusy(true)
    const r = await updateCronJob(editingId, editForm)
    setBusy(false)
    if (r.ok) {
      setMsg('任务已保存：' + (r.job?.name ?? editForm.name))
      setEditingId(null)
      await load()
    } else {
      setError(r.error ?? '保存失败')
    }
  }

  return (
    <div className="settings-tab">
      <p className="settings-tab__hint">
        到点自动投递：TEXT 型直推文案不烧 token；AGENT 型每轮真实跑一次模型。
        对话里也可以直接说「每天 9 点帮我…」让助手自建任务。
      </p>
      {loadError && <div className="settings-tab__error">{loadError}</div>}
      {msg && <div className="settings-tab__msg" role="status">{msg}</div>}
      {error && <div className="settings-tab__error" role="alert">{error}</div>}

      <div className="settings-cron__list">
        {jobs.length === 0 && <div className="settings-tab__empty">还没有定时任务。</div>}
        {jobs.map((j) => (
          <div key={j.id} className={`settings-cron__row ${j.enabled ? '' : 'settings-cron__row--off'}`}>
            {editingId === j.id ? (
              <div className="settings-cron__edit">
                <label>名称<input value={editForm.name} onChange={(e) => setEditForm({ ...editForm, name: e.target.value })} /></label>
                <label>触发描述
                  <input value={editForm.scheduleSpec} onChange={(e) => setEditForm({ ...editForm, scheduleSpec: e.target.value })}
                    placeholder="cron:0 9 * * * 或 interval:3600 或 date:2026-12-08T09:00:00" />
                </label>
                <label>任务类型
                  <select value={editForm.taskType} onChange={(e) => setEditForm({ ...editForm, taskType: e.target.value })}>
                    <option value="TEXT">TEXT（直推文案，不烧 token）</option>
                    <option value="AGENT">AGENT（每轮跑模型）</option>
                  </select>
                </label>
                <label>投递内容
                  <textarea value={editForm.prompt} onChange={(e) => setEditForm({ ...editForm, prompt: e.target.value })}
                    rows={3} placeholder="TEXT=到点推送的文案；AGENT=到点让模型执行的指令" />
                </label>
                <div className="settings-cron__edit-actions">
                  <button type="button" disabled={busy} onClick={() => void saveEdit()}>保存</button>
                  <button type="button" disabled={busy} onClick={cancelEdit}>取消</button>
                </div>
              </div>
            ) : (
              <>
            <div className="settings-cron__row-main">
              <div className="settings-cron__row-title">
                <strong>{j.name}</strong>
                <code>{j.scheduleSpec}</code>
                <span className={`settings-cron__badge ${j.taskType === 'AGENT' ? 'settings-cron__badge--agent' : ''}`}>
                  {j.taskType === 'AGENT' ? 'AGENT' : 'TEXT'}
                </span>
                {!j.enabled && <span className="settings-cron__badge">已停用</span>}
              </div>
              <div className="settings-cron__row-sub">
                会话：{sessionName(j.sessionId)}
                {j.lastStatus && <> · 上次：{STATUS_LABEL[j.lastStatus] ?? j.lastStatus}
                  {j.lastError && <span data-tip={j.lastError}>（{j.lastError.slice(0, 30)}）</span>}
                </>}
              </div>
              <div className="settings-cron__row-prompt" data-tip={j.prompt}>{j.prompt}</div>
            </div>
                <div className="settings-cron__row-actions">
                  <button type="button" disabled={busy} onClick={() => startEdit(j)}>编辑</button>
                  <button type="button" disabled={busy} onClick={() => void act(() => setCronJobEnabled(j.id, !j.enabled), j.enabled ? '已停用' : '已启用')}>
                {j.enabled ? '停用' : '启用'}
              </button>
              <button type="button" disabled={busy} onClick={() => void act(() => runCronJobNow(j.id), '已提交手动执行')}>手跑</button>
              <button type="button" disabled={busy} className="settings-cron__danger" onClick={() => void act(() => deleteCronJob(j.id), '已删除')}>删除</button>
                </div>
              </>
            )}
          </div>
        ))}
      </div>

      <div className="settings-memory__card">
      <div className="settings-memory__head">
        <span className="settings-memory__title">新建任务</span>
      </div>
      <div className="settings-cron__form">
        <label>名称<input value={form.name} onChange={(e) => setForm({ ...form, name: e.target.value })} placeholder="如：晨间天气播报" /></label>
        <label>触发描述
          <input value={form.scheduleSpec} onChange={(e) => setForm({ ...form, scheduleSpec: e.target.value })}
            placeholder="cron:0 9 * * * 或 interval:3600 或 date:2026-12-08T09:00:00" />
        </label>
        <label>任务类型
          <select value={form.taskType} onChange={(e) => setForm({ ...form, taskType: e.target.value })}>
            <option value="TEXT">TEXT（直推文案，不烧 token）</option>
            <option value="AGENT">AGENT（每轮跑模型）</option>
          </select>
        </label>
        <label>绑定会话
          <select value={form.sessionId} onChange={(e) => setForm({ ...form, sessionId: e.target.value })}>
            <option value="">选择会话…</option>
            {sessions.map((s) => <option key={s.id} value={s.id}>{s.title}</option>)}
          </select>
        </label>
        <label>投递内容
          <textarea value={form.prompt} onChange={(e) => setForm({ ...form, prompt: e.target.value })}
            rows={3} placeholder="TEXT=到点推送的文案；AGENT=到点让模型执行的指令" />
        </label>
        <button type="button" className="settings-btn settings-btn--primary" disabled={busy} onClick={() => void create()}>创建任务</button>
      </div>
      </div>
    </div>
  )
}
