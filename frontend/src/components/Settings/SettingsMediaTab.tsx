import { useCallback, useEffect, useState } from 'react'
import {
  fetchMediaProviders,
  fetchMediaSettings,
  createMediaProvider,
  updateMediaProvider,
  setMediaProviderEnabled,
  deleteMediaProvider,
  testMediaProvider,
  putMediaSettings,
} from '../../api/client'
import { Icon } from '../Chat/Sidebar'
import type { MediaProviderDto, MediaProvidersResponse, MediaSettingsDto, MediaProviderTestResult } from '../../types'

/** 编辑抽屉状态：null = 关闭；空 id = 新建 */
interface EditState {
  id: string
  type: string
  name: string
  endpoint: string
  apiKey: string
  model: string
  priority: number
  paramsText: string
  isNew: boolean
}

const EMPTY_EDIT: EditState = {
  id: '',
  type: 'sensenova',
  name: '',
  endpoint: 'https://token.sensenova.cn/v1/images/generations',
  apiKey: '',
  model: 'sensenova-u1-fast',
  priority: 100,
  paramsText: '',
  isNew: true,
}

/** 参数键值对文本 ↔ 对象（每行 key=value 或 key: value）。 */
function parseParamsText(text: string): Record<string, string> | null {
  const out: Record<string, string> = {}
  for (const line of text.split('\n')) {
    const t = line.trim()
    if (!t) continue
    const idx = t.search(/[=:]/)
    if (idx <= 0) return null
    out[t.slice(0, idx).trim()] = t.slice(idx + 1).trim()
  }
  return out
}

function paramsToText(params: Record<string, string> | undefined): string {
  if (!params) return ''
  return Object.entries(params).map(([k, v]) => `${k}=${v}`).join('\n')
}

/**
 * 设置 → 媒体（PLAN-MEDIA-UI R2）：图片生成多 Provider 实例管理。
 *
 * <p>实例卡片：启停 / 优先级 / 设为画图默认 / 编辑 / 删除 / 在线测试（真实最小生成请求，
 * 显示耗时与错误）。api-key 回显打码，空值提交 = 保留原值。能力级设置（默认 provider、
 * 下载到本地）保存即时生效，无需重启。
 */
export default function SettingsMediaTab() {
  const [data, setData] = useState<MediaProvidersResponse | null>(null)
  const [settings, setSettings] = useState<MediaSettingsDto | null>(null)
  const [loadError, setLoadError] = useState<string | null>(null)
  const [msg, setMsg] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const [edit, setEdit] = useState<EditState | null>(null)
  const [testing, setTesting] = useState<string | null>(null)
  const [testResult, setTestResult] = useState<Record<string, MediaProviderTestResult>>({})
  const [confirmDelete, setConfirmDelete] = useState<string | null>(null)

  const load = useCallback(async () => {
    const [d, s] = await Promise.all([fetchMediaProviders(), fetchMediaSettings()])
    if (!d) {
      setLoadError('加载失败：无法连接后端服务')
      return
    }
    setLoadError(null)
    setData(d)
    if (s) setSettings(s)
  }, [])

  useEffect(() => {
    void load()
  }, [load])

  const flash = (text: string) => {
    setMsg(text)
    setError(null)
  }
  const fail = (text: string) => {
    setError(text)
    setMsg(null)
  }

  const openCreate = () => {
    setEdit({ ...EMPTY_EDIT })
  }

  const openEdit = (p: MediaProviderDto) => {
    setEdit({
      id: p.id,
      type: p.type,
      name: p.name,
      endpoint: p.endpoint,
      apiKey: '',
      model: p.model,
      priority: p.priority,
      paramsText: paramsToText(p.params),
      isNew: false,
    })
  }

  const saveEdit = async () => {
    if (!edit || busy) return
    const params = parseParamsText(edit.paramsText)
    if (params === null) {
      fail('私有参数格式有误：每行应为 key=value 或 key: value')
      return
    }
    setBusy(true)
    setError(null)
    try {
      const body = {
        type: edit.type,
        name: edit.name || edit.id,
        endpoint: edit.endpoint,
        apiKey: edit.apiKey,
        model: edit.model,
        priority: edit.priority,
        params,
      }
      if (edit.isNew) {
        await createMediaProvider({ ...body, id: edit.id })
        flash(`实例 ${edit.id} 已新增并即时生效`)
      } else {
        await updateMediaProvider(edit.id, body)
        flash(`实例 ${edit.id} 已保存并即时生效`)
      }
      setEdit(null)
      await load()
    } catch (e) {
      fail(e instanceof Error ? e.message : '保存失败')
    } finally {
      setBusy(false)
    }
  }

  const toggleEnabled = async (p: MediaProviderDto) => {
    if (busy) return
    setBusy(true)
    const r = await setMediaProviderEnabled(p.id, !p.enabled)
    setBusy(false)
    if (!r.ok) {
      fail(r.error || '操作失败')
      return
    }
    flash(p.enabled ? `实例 ${p.id} 已禁用（模型不再路由到它）` : `实例 ${p.id} 已启用`)
    await load()
  }

  const doDelete = async (id: string) => {
    if (busy) return
    setBusy(true)
    const r = await deleteMediaProvider(id)
    setBusy(false)
    setConfirmDelete(null)
    if (!r.ok) {
      fail(r.error || '删除失败')
      return
    }
    flash(`实例 ${id} 已删除`)
    await load()
  }

  const runTest = async (id: string) => {
    if (testing) return
    setTesting(id)
    setTestResult((m) => ({ ...m, [id]: { success: false, durationMs: 0, error: '测试中…约需数秒到一分钟' } }))
    const r = await testMediaProvider(id)
    setTesting(null)
    if (r) {
      setTestResult((m) => ({ ...m, [id]: r }))
    }
  }

  const changeDefault = async (id: string) => {
    if (busy || !settings) return
    setBusy(true)
    try {
      const next = await putMediaSettings({ imageDefaultProvider: id })
      if (next) setSettings(next)
      flash(id === '' ? '画图默认已改为「按优先级」' : `画图默认 provider 已设为 ${id}`)
    } catch (e) {
      fail(e instanceof Error ? e.message : '保存失败')
    } finally {
      setBusy(false)
    }
  }

  const toggleDownload = async () => {
    if (busy || !settings) return
    setBusy(true)
    try {
      const next = await putMediaSettings({ downloadToLocal: !settings.downloadToLocal })
      if (next) setSettings(next)
      flash(!settings.downloadToLocal ? '已开启：远端图片自动下载到本地（防临时 URL 过期）' : '已关闭：仅保留远端 URL')
    } catch (e) {
      fail(e instanceof Error ? e.message : '保存失败')
    } finally {
      setBusy(false)
    }
  }

  return (
    <div className="settings-tab settings-media">
      <div className="settings-skill__bar">
        <span className="settings-memory__meta">
          {data === null ? '加载中…' : `共 ${data.providers.length} 个实例 · 在册 ${data.inUse.length} 个`}
        </span>
        <div className="settings-media__bar-actions">
          <button type="button" className="settings-btn" onClick={() => void load()}>刷新</button>
          <button type="button" className="settings-btn settings-btn--primary" onClick={openCreate}>
            ＋ 新增实例
          </button>
        </div>
      </div>

      {loadError && (
        <p className="settings-error">
          {loadError}
          <button type="button" className="settings-btn" onClick={() => void load()}>重试</button>
        </p>
      )}
      {msg && <p className="settings-msg">{msg}</p>}
      {error && <p className="settings-error">{error}</p>}

      {/* 能力级设置 */}
      {settings && (
        <div className="settings-memory__card">
          <div className="settings-memory__head">
            <span className="settings-memory__title">画图默认 Provider</span>
            <span className="settings-memory__meta">
              {settings.imageDefaultProviderSource === 'db' ? '界面已设置' : '未设置（按优先级）'}
            </span>
          </div>
          <select
            className="settings-media__select"
            value={settings.imageDefaultProvider}
            disabled={busy || !data || data.providers.length === 0}
            onChange={(e) => void changeDefault(e.target.value)}
          >
            <option value="">（空）按优先级选择</option>
            {data?.providers.filter((p) => p.enabled).map((p) => (
              <option key={p.id} value={p.id}>{p.name}（{p.id}）</option>
            ))}
          </select>
          <div className="settings-shell__switch-row settings-media__dl-row">
            <button
              type="button"
              role="switch"
              aria-checked={settings.downloadToLocal}
              aria-label="下载到本地开关"
              className={`settings-switch ${settings.downloadToLocal ? 'settings-switch--on' : ''}`}
              disabled={busy}
              onClick={() => void toggleDownload()}
            >
              <span className="settings-switch__track">
                <span className="settings-switch__thumb" />
              </span>
            </button>
            <span className="settings-memory__meta">下载到本地（防临时 URL 过期，推荐开启）</span>
          </div>
        </div>
      )}

      {/* 实例卡片列表 */}
      {data && data.providers.length === 0 && (
        <p className="settings-hint">
          还没有媒体实例。点击「新增实例」配置画图服务（厂商 + api-key），保存即时生效。
        </p>
      )}
      {data?.providers.map((p) => {
        const inUse = data.inUse.includes(p.id)
        const tr = testResult[p.id]
        const isDefault = settings?.imageDefaultProvider === p.id
        return (
          <div key={p.id} className="settings-memory__card settings-media__provider">
            <div className="settings-media__head">
              <div className="settings-media__title-wrap">
                <span className="settings-media__title">{p.name}</span>
                <span className="settings-media__badges">
                  <span className="settings-media__badge">{p.id}</span>
                  <span className="settings-media__badge">{p.type}</span>
                  <span className="settings-media__badge">优先级 {p.priority}</span>
                  {isDefault && <span className="settings-media__badge settings-media__badge--accent">画图默认</span>}
                  {p.enabled ? (
                    inUse ? <span className="settings-media__badge settings-media__badge--ok">在册</span>
                      : <span className="settings-media__badge settings-media__badge--warn">未生效</span>
                  ) : (
                    <span className="settings-media__badge settings-media__badge--warn">已禁用</span>
                  )}
                </span>
              </div>
              <button
                type="button"
                role="switch"
                aria-checked={p.enabled}
                aria-label={`启停 ${p.id}`}
                className={`settings-switch ${p.enabled ? 'settings-switch--on' : ''}`}
                disabled={busy}
                onClick={() => void toggleEnabled(p)}
              >
                <span className="settings-switch__track">
                  <span className="settings-switch__thumb" />
                </span>
              </button>
            </div>
            <p className="settings-media__meta-line">
              模型 {p.model || '-'} · Key {p.apiKey ? p.apiKey : '未配置'} · 端点 {p.endpoint || '-'}
            </p>
            {Object.keys(p.params).length > 0 && (
              <p className="settings-media__meta-line">
                参数 {Object.entries(p.params).map(([k, v]) => `${k}=${v}`).join('，')}
              </p>
            )}
            <div className="settings-media__actions">
              <button type="button" className="settings-btn" onClick={() => void runTest(p.id)} disabled={!!testing}>
                {testing === p.id ? '测试中…' : '在线测试'}
              </button>
              <button type="button" className="settings-btn" onClick={() => openEdit(p)}>编辑</button>
              {!isDefault && p.enabled && (
                <button type="button" className="settings-btn" onClick={() => void changeDefault(p.id)}>
                  设为画图默认
                </button>
              )}
              <button type="button" className="settings-btn settings-media__danger" onClick={() => setConfirmDelete(p.id)}>
                删除
              </button>
            </div>
            {tr && (
              <p className={`settings-media__test ${tr.success ? 'settings-media__test--ok' : 'settings-media__test--fail'}`}>
                {tr.success ? (
                  <>
                    <Icon.Check /> 测试通过 · {tr.durationMs}ms
                  </>
                ) : (
                  <>
                    <Icon.AlertTriangle /> {tr.error || '测试失败'} · {tr.durationMs}ms
                  </>
                )}
              </p>
            )}
            {confirmDelete === p.id && (
              <div className="settings-media__confirm">
                <span>确认删除实例 {p.id}？画图路由将不再使用它。</span>
                <button type="button" className="settings-btn settings-media__danger" onClick={() => void doDelete(p.id)}>
                  确认删除
                </button>
                <button type="button" className="settings-btn" onClick={() => setConfirmDelete(null)}>取消</button>
              </div>
            )}
          </div>
        )
      })}

      {/* 编辑抽屉：遮罩点击不关闭（防误触丢表单），只走关闭按钮 / 取消 */}
      {edit && (
        <div className="settings-media__edit-backdrop">
          <div className="settings-media__edit" role="dialog" aria-label="编辑媒体实例">
            <header className="settings-media__edit-head">
              <h3>{edit.isNew ? '新增媒体实例' : `编辑实例：${edit.id}`}</h3>
              <button type="button" className="settings-media__edit-close" onClick={() => setEdit(null)} aria-label="关闭"><Icon.X /></button>
            </header>
            <label className="settings-media__field">
              <span>实例 ID{edit.isNew ? '' : '（不可改）'}</span>
              <input
                value={edit.id}
                disabled={!edit.isNew}
                placeholder="如 sensenova-2"
                onChange={(e) => setEdit({ ...edit, id: e.target.value })}
              />
            </label>
            <label className="settings-media__field">
              <span>厂商类型</span>
              <select value={edit.type} disabled={!edit.isNew} onChange={(e) => setEdit({ ...edit, type: e.target.value })}>
                <option value="sensenova">SenseNova（商汤文生图）</option>
                {/* 预留扩展位：后端暂未实现工厂，选中会报「不支持的厂商类型」 */}
                <option value="dall-e" disabled>dall-e（预留）</option>
                <option value="wanx" disabled>wanx（预留）</option>
              </select>
            </label>
            <label className="settings-media__field">
              <span>展示名</span>
              <input value={edit.name} placeholder="默认同实例 ID" onChange={(e) => setEdit({ ...edit, name: e.target.value })} />
            </label>
            <label className="settings-media__field">
              <span>API Key{edit.isNew ? '' : '（留空保持不变）'}</span>
              <input
                type="password"
                value={edit.apiKey}
                placeholder={edit.isNew ? '粘贴 api-key' : '留空 = 不修改'}
                autoComplete="off"
                onChange={(e) => setEdit({ ...edit, apiKey: e.target.value })}
              />
            </label>
            <label className="settings-media__field">
              <span>服务端点</span>
              <input value={edit.endpoint} onChange={(e) => setEdit({ ...edit, endpoint: e.target.value })} />
            </label>
            <label className="settings-media__field">
              <span>默认模型</span>
              <input value={edit.model} onChange={(e) => setEdit({ ...edit, model: e.target.value })} />
            </label>
            <label className="settings-media__field">
              <span>优先级（数字越小越优先）</span>
              <input
                type="number"
                value={edit.priority}
                onChange={(e) => setEdit({ ...edit, priority: Number(e.target.value) || 100 })}
              />
            </label>
            <label className="settings-media__field">
              <span>私有参数（每行 key=value，可留空）</span>
              <textarea
                className="settings-media__params"
                rows={3}
                value={edit.paramsText}
                placeholder={'size=2720x1536\nwatermark=false'}
                onChange={(e) => setEdit({ ...edit, paramsText: e.target.value })}
              />
            </label>
            <p className="settings-hint">
              保存即时生效（无需重启）。「在线测试」会真实调用一次生成接口（消耗一次额度）。
            </p>
            <div className="settings-media__edit-actions">
              <button type="button" className="settings-btn settings-btn--primary" disabled={busy} onClick={() => void saveEdit()}>
                {busy ? '保存中…' : '保存'}
              </button>
              <button type="button" className="settings-btn" onClick={() => setEdit(null)}>取消</button>
            </div>
          </div>
        </div>
      )}
    </div>
  )
}
