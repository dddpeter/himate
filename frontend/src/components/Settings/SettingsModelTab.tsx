import { useEffect, useMemo, useState } from 'react'
import type { ModelProfile, ModelProfileView, ModelProtocol, ModelProviderDto } from '../../types'
import {
  deleteModelProfile,
  deleteModelProvider,
  fetchModelProfiles,
  saveModelProfile,
  saveModelProvider,
  setModelProfileEnabled,
  testModelProfile,
  type ModelTestResult,
} from '../../api/client'
import ModelImportWizard from './ModelImportWizard'
import ProviderBadge from '../ProviderBadge'
import './SettingsModelProviders.scss';

const PROTOCOLS: { value: ModelProtocol; label: string }[] = [
  { value: 'openai', label: 'OpenAI 兼容' },
  { value: 'anthropic', label: 'Anthropic' },
  { value: 'hqai', label: 'HQAI 网关' },
]

const PROTOCOL_LABEL: Record<string, string> = {
  openai: 'OpenAI 兼容',
  anthropic: 'Anthropic',
  hqai: 'HQAI 网关',
  demo: '演示端点',
}

/** 手动新建时「新建提供商」选项值 */
const NEW_PROVIDER = '__new__'

const EMPTY_FORM: ModelProfile = {
  name: '',
  protocol: 'openai',
  baseUrl: '',
  apiKey: '',
  model: '',
  maxTokens: undefined,
  // 默认按支持读图处理（绝大多数模型都支持视觉）
  vision: true,
}

const EMPTY_PROVIDER_FORM = {
  id: '',
  name: '',
  protocol: 'openai' as ModelProtocol,
  baseUrl: '',
  apiKey: '',
  keyId: '',
  secretKey: '',
  color: '',
}

type ProviderForm = typeof EMPTY_PROVIDER_FORM

/** 模型 Tab：提供商管理（凭证收归）+ 模型档案按提供商分组展示 + 连通性测试 + 设为默认。
 *  添加两入口不变（从端点导入 / 手动新建），档案按凭证指纹自动挂靠提供商。
 */
export default function SettingsModelTab() {
  const [profiles, setProfiles] = useState<ModelProfileView[]>([])
  const [providers, setProviders] = useState<ModelProviderDto[]>([])
  /** 模型档案表单（null=列表态） */
  const [form, setForm] = useState<ModelProfile | null>(null)
  /** 手动新建/编辑时选中的提供商 id（现有 id 或 NEW_PROVIDER） */
  const [formProviderId, setFormProviderId] = useState<string>('')
  /** 提供商管理表单（null=不展示） */
  const [providerForm, setProviderForm] = useState<ProviderForm | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [msg, setMsg] = useState<string | null>(null)
  /** 正在切换启停的档案 id（防重复点击） */
  const [busyId, setBusyId] = useState<string | null>(null)
  const [testing, setTesting] = useState(false)
  const [testResult, setTestResult] = useState<ModelTestResult | null>(null)
  const [saving, setSaving] = useState(false)
  const [savingProvider, setSavingProvider] = useState(false)
  /** 编辑中档案的 key 掩码（有值时 API Key 输入框 placeholder 显示，表明库里已有 key） */
  const [editingMask, setEditingMask] = useState('')
  /** 导入向导打开时记录来源（编辑已有档案会被向导预填替换） */
  const [wizardOpen, setWizardOpen] = useState(false)

  const reload = async () => {
    const r = await fetchModelProfiles()
    if (r) {
      setProfiles(r.profiles)
      setProviders(r.providers ?? [])
    }
  }
  useEffect(() => { void reload() }, [])

  /** 模型按提供商分组（组序 = 提供商创建序；无主档案按协议名兜底成组） */
  const groups = useMemo(() => {
    const byName = new Map<string, { name: string; color?: string; profiles: ModelProfileView[] }>()
    for (const p of profiles) {
      const name = p.providerName
        || providers.find((g) => g.id === p.providerId)?.name
        || PROTOCOL_LABEL[p.protocol] || p.protocol
      let g = byName.get(name)
      if (!g) {
        g = { name, color: p.providerColor, profiles: [] }
        byName.set(name, g)
      }
      g.profiles.push(p)
    }
    return [...byName.values()]
  }, [profiles, providers])

  /** 列表态的卡片：一个提供商一张卡（卡内列它的模型），组序 = 提供商创建序；
   *  没有提供商实体的档案组（按协议名兜底成组）排在后面。原先「提供商表 + 模型分组表」
   *  上下分离，同一批提供商要对照着看。 */
  const cards = useMemo(() => {
    const matched = new Set<string>()
    const list: { key: string; name: string; color?: string; provider: ModelProviderDto | null; profiles: ModelProfileView[] }[] = []
    for (const pv of providers) {
      const g = groups.find((x) => x.name === pv.name)
      if (g) matched.add(g.name)
      list.push({ key: `p:${pv.id}`, name: pv.name, color: pv.color, provider: pv, profiles: g?.profiles ?? [] })
    }
    for (const g of groups) {
      if (matched.has(g.name)) continue
      list.push({ key: `g:${g.name}`, name: g.name, color: g.color, provider: null, profiles: g.profiles })
    }
    return list
  }, [groups, providers])

  const openForm = (view: ModelProfileView | null) => {
    setError(null)
    setTestResult(null)
    setFormProviderId('')
    if (!view) {
      // 默认选中第一个提供商（通常接着同一个端点加模型）；没有提供商则落「新建」
      const first = providers[0]
      setFormProviderId(first?.id ?? NEW_PROVIDER)
      setForm(first
        ? { ...EMPTY_FORM, protocol: first.protocol, baseUrl: first.baseUrl ?? '' }
        : { ...EMPTY_FORM })
      setEditingMask('') // 新建无已存 key，清掉上次编辑残留的掩码，placeholder 回到 sk-...
      return
    }
    // 编辑：从视图重建表单（apiKey 不回填明文——留空表示保留原值，placeholder 显示掩码；
    // streaming/reasoning/contextWindow 必须回填，否则保存会把后端原值重置为默认）
    setForm({
      id: view.id,
      name: view.name,
      protocol: view.protocol,
      baseUrl: view.baseUrl ?? '',
      apiKey: '',
      model: view.model ?? '',
      maxTokens: view.maxTokens,
      streaming: view.streaming,
      reasoning: view.reasoning,
      vision: view.vision ?? true,
      visionPassthrough: view.visionPassthrough ?? false,
      contextWindow: view.contextWindow,
      providerId: view.providerId,
    })
    setFormProviderId(view.providerId || NEW_PROVIDER)
    setEditingMask(view.apiKeyMasked ?? '')
  }
  const save = async () => {
    if (!form) return
    setSaving(true)
    try {
      // 挂现有提供商：providerId 传服务端（凭证跟提供商）；「新建提供商」走凭证指纹 find-or-create
      await saveModelProfile(
        formProviderId && formProviderId !== NEW_PROVIDER
          ? { ...form, providerId: formProviderId }
          : form,
      )
      setForm(null)
      await reload()
    } catch (e) {
      setError(e instanceof Error ? e.message : '保存失败')
    } finally {
      setSaving(false)
    }
  }

  const toggleEnabled = async (p: ModelProfileView) => {
    if (!p.id) return
    const next = p.enabled === false
    setBusyId(p.id)
    const r = await setModelProfileEnabled(p.id, next)
    setBusyId(null)
    if (!r.ok) {
      setError(r.error || '切换失败')
      return
    }
    setError(null)
    setMsg(next ? `已启用「${p.name}」` : `已关闭「${p.name}」${r.defaultId === '' ? '（已无可用档案，回退 demo）' : ''}`)
    await reload()
  }

  const remove = async (p: ModelProfileView) => {
    if (!p.id || !window.confirm(`删除模型「${p.name}」？${p.isDefault ? '（该模型为默认，删除后聊天回退 demo 端点）' : ''}`)) return
    await deleteModelProfile(p.id)
    await reload()
  }

  const setDefault = async (p: ModelProfileView) => {
    if (!p.id) return
    // 全量字段回传（apiKey 除外，后端留空保留语义）——缺字段会被后端 upsert 用默认值覆盖
    await saveModelProfile({
      id: p.id,
      name: p.name,
      protocol: p.protocol,
      baseUrl: p.baseUrl,
      apiKey: undefined,
      model: p.model ?? '',
      // 额度三态：留空要能清掉旧值，发 0 表示「显式清除」（后端把 <=0 落成 null）；
      // 直接发 undefined 会被后端当成「不修改」而保留原值
      maxTokens: p.maxTokens && p.maxTokens > 0 ? p.maxTokens : 0,
      streaming: p.streaming,
      reasoning: p.reasoning,
      vision: p.vision,
      visionPassthrough: p.visionPassthrough,
      contextWindow: p.contextWindow && p.contextWindow > 0 ? p.contextWindow : 0,
      providerId: p.providerId,
    }, true)
    await reload()
  }

  const test = async () => {
    if (!form) return
    setTesting(true)
    setTestResult(null)
    try {
      // 挂现有提供商且未保存过：凭证在提供商上，带 providerId 让服务端带出后测试
      const payload = formProviderId && formProviderId !== NEW_PROVIDER
        ? { ...form, providerId: formProviderId, apiKey: form.id ? form.apiKey : undefined }
        : form
      setTestResult(await testModelProfile(payload))
    } catch (e) {
      setTestResult({ ok: false, error: e instanceof Error ? e.message : '测试失败' })
    } finally {
      setTesting(false)
    }
  }

  // ==================== 提供商管理 ====================

  const openProviderForm = (g: ModelProviderDto | null) => {
    setError(null)
    setMsg(null)
    if (!g) {
      setProviderForm({ ...EMPTY_PROVIDER_FORM })
      return
    }
    setProviderForm({
      id: g.id,
      name: g.name,
      protocol: g.protocol,
      baseUrl: g.baseUrl ?? '',
      apiKey: '',
      keyId: '',
      secretKey: '',
      color: g.color ?? '',
    })
  }

  const saveProvider = async () => {
    if (!providerForm) return
    setSavingProvider(true)
    try {
      await saveModelProvider({
        id: providerForm.id || undefined,
        name: providerForm.name || undefined,
        protocol: providerForm.protocol,
        baseUrl: providerForm.baseUrl || undefined,
        apiKey: providerForm.apiKey || undefined,
        keyId: providerForm.keyId || undefined,
        secretKey: providerForm.secretKey || undefined,
        color: providerForm.color || undefined,
      })
      setProviderForm(null)
      await reload()
      setMsg('提供商已保存')
    } catch (e) {
      setError(e instanceof Error ? e.message : '保存失败')
    } finally {
      setSavingProvider(false)
    }
  }

  const removeProvider = async (g: ModelProviderDto) => {
    const count = g.modelCount ?? 0
    if (!window.confirm(`删除提供商「${g.name}」？${count > 0 ? `下面还有 ${count} 个模型，需先删除。` : ''}`)) return
    const r = await deleteModelProvider(g.id)
    if (!r.ok) {
      setError(r.error || '删除失败')
      return
    }
    setError(null)
    setMsg(`已删除提供商「${g.name}」`)
    await reload()
  }

  // ==================== 表单态渲染 ====================

  if (providerForm) {
    const isHqai = providerForm.protocol === 'hqai'
    const isDemo = providerForm.protocol === 'demo'
    return (
      <div className="settings-tab">
        <p className="settings-hint">
          提供商收纳协议、端点与凭证；模型挂靠在提供商下，改提供商凭证即对该提供商全部模型生效。
        </p>
        <div className="settings-form settings-card-form">
          <label>
            名称（留空按端点自动识别）
            <input value={providerForm.name} onChange={(e) => setProviderForm({ ...providerForm, name: e.target.value })}
              placeholder="如 DeepSeek / OpenAI / 公司网关" />
          </label>
          <label>
            协议
            <select value={providerForm.protocol} onChange={(e) => setProviderForm({ ...providerForm, protocol: e.target.value as ModelProtocol })}>
              {PROTOCOLS.map((p) => <option key={p.value} value={p.value}>{p.label}</option>)}
            </select>
          </label>
          {!isDemo && !isHqai && (
            <>
              <label>
                Base URL（留空用协议默认）
                <input value={providerForm.baseUrl} onChange={(e) => setProviderForm({ ...providerForm, baseUrl: e.target.value })} placeholder="https://api.deepseek.com/v1" />
              </label>
              <label>
                API Key{providerForm.id ? '（留空保留原值）' : ''}
                <input type="password" value={providerForm.apiKey} onChange={(e) => setProviderForm({ ...providerForm, apiKey: e.target.value })}
                  placeholder="sk-..." />
              </label>
            </>
          )}
          {isHqai && (
            <>
              <p className="settings-hint">
                HQAI 凭证：优先使用下方 keyId/secretKey（存本机 SQLite）；留空时回退服务端 env 的 HQAI_*。
              </p>
              <label>
                Key ID{providerForm.id ? '（留空保留原值）' : ''}
                <input value={providerForm.keyId} onChange={(e) => setProviderForm({ ...providerForm, keyId: e.target.value })}
                  placeholder="hq 档 keyId，如 ak-…" />
              </label>
              <label>
                Secret Key{providerForm.id ? '（留空保留原值）' : ''}
                <input type="password" value={providerForm.secretKey} onChange={(e) => setProviderForm({ ...providerForm, secretKey: e.target.value })}
                  placeholder="hq 档 secretKey" />
              </label>
            </>
          )}
          {isDemo && <p className="settings-hint">演示端点无凭证（langchain4j 公共演示端点，无可用档案时兜底）。</p>}
          {error && <p className="settings-error">{error}</p>}
          <div className="settings-form__actions">
            <span className="settings-form__spacer" />
            <button type="button" className="settings-btn" onClick={() => setProviderForm(null)}>取消</button>
            <button type="button" className="settings-btn settings-btn--primary" onClick={saveProvider} disabled={savingProvider}>
              {savingProvider ? '保存中…' : '保存'}
            </button>
          </div>
        </div>
      </div>
    )
  }

  if (form) {
    const pickedProvider = providers.find((g) => g.id === formProviderId)
    const isNewProvider = formProviderId === NEW_PROVIDER
    const isHqai = isNewProvider && form.protocol === 'hqai'
    return (
      <div className="settings-tab">
        <div className="settings-form settings-card-form">
          <label>
            提供商
            <select value={formProviderId} onChange={(e) => {
              const id = e.target.value
              setFormProviderId(id)
              const g = providers.find((p) => p.id === id)
              // 挂现有提供商：协议/端点/凭证都跟提供商，表单只留模型级字段
              if (g) {
                setForm({ ...form, protocol: g.protocol, baseUrl: g.baseUrl ?? '', apiKey: '' })
                setEditingMask(g.apiKeyMasked ?? '')
              } else {
                setForm({ ...form, protocol: 'openai', baseUrl: '', apiKey: '' })
                setEditingMask('')
              }
              setTestResult(null)
            }}>
              {providers.map((g) => (
                <option key={g.id} value={g.id}>{g.name}（{g.modelCount ?? 0} 个模型）</option>
              ))}
              <option value={NEW_PROVIDER}>＋ 新建提供商…</option>
            </select>
          </label>
          <label>
            名称
            <input value={form.name} onChange={(e) => setForm({ ...form, name: e.target.value })} placeholder="如 DeepSeek 官方" />
          </label>
          {isNewProvider ? (
            <>
              <label>
                协议
                <select value={form.protocol} onChange={(e) => setForm({ ...form, protocol: e.target.value as ModelProtocol })}>
                  {PROTOCOLS.map((p) => <option key={p.value} value={p.value}>{p.label}</option>)}
                </select>
              </label>
              {isHqai ? (
                <>
                  <label>
                    Key ID
                    <input value={form.keyId ?? ''} onChange={(e) => setForm({ ...form, keyId: e.target.value })} placeholder="hq 档 keyId，如 ak-…" />
                  </label>
                  <label>
                    Secret Key
                    <input type="password" value={form.secretKey ?? ''} onChange={(e) => setForm({ ...form, secretKey: e.target.value })} placeholder="hq 档 secretKey" />
                  </label>
                </>
              ) : (
                <>
                  <label>
                    Base URL（留空用协议默认）
                    <input value={form.baseUrl ?? ''} onChange={(e) => setForm({ ...form, baseUrl: e.target.value })} placeholder="https://api.deepseek.com/v1" />
                  </label>
                  <label>
                    API Key{form.id ? (editingMask ? `（已保存 ${editingMask}，留空保留）` : '（留空保留原值）') : ''}
                    <input type="password" value={form.apiKey ?? ''} onChange={(e) => setForm({ ...form, apiKey: e.target.value })}
                      placeholder={editingMask || 'sk-...'} />
                  </label>
                </>
              )}
            </>
          ) : (
            pickedProvider && (
              <p className="settings-hint">
                协议 / 端点 / API Key 跟随提供商「{pickedProvider.name}」（
                {PROTOCOL_LABEL[pickedProvider.protocol] ?? pickedProvider.protocol}
                {pickedProvider.baseUrl ? ` · ${pickedProvider.baseUrl}` : ''}
                {pickedProvider.apiKeyMasked ? ` · ${pickedProvider.apiKeyMasked}` : ''}），
                改凭证请编辑提供商。
              </p>
            )
          )}
          <label>
            模型名
            <input value={form.model} onChange={(e) => setForm({ ...form, model: e.target.value })} placeholder="deepseek-chat" />
          </label>
          <label>
            Max Tokens
            <input type="number" value={form.maxTokens ?? ''} onChange={(e) => setForm({ ...form, maxTokens: e.target.value ? Number(e.target.value) : undefined })} placeholder="留空=默认" />
            <span className="settings-hint settings-agent__hint">最大输出，留空用服务端默认</span>
          </label>
          <label>
            上下文窗口
            <input type="number" value={form.contextWindow ?? ''} onChange={(e) => setForm({ ...form, contextWindow: e.target.value ? Number(e.target.value) : undefined })} placeholder="如 128000" />
            <span className="settings-hint settings-agent__hint">单位 tokens，留空按端点探测，探测不到显示为估算</span>
          </label>
          {error && <p className="settings-error">{error}</p>}
          {testResult && (
            <p className={testResult.ok ? 'settings-ok' : 'settings-error'}>
              {testResult.ok ? `连通正常：${testResult.reply}` : `测试失败：${testResult.error}`}
            </p>
          )}
          <label className="settings-check">
            <input type="checkbox" checked={form.streaming ?? true}
              onChange={(e) => setForm({ ...form, streaming: e.target.checked })} />
            启用流式输出（不支持 SSE 的兼容网关可关闭，将降级为整段回复）
          </label>
          <label className="settings-check">
            <input type="checkbox" checked={form.reasoning ?? false}
              onChange={(e) => setForm({ ...form, reasoning: e.target.checked })} />
            推理模型（输出思考过程，前端渲染为可折叠思考块）
          </label>
          <label className="settings-check">
            <input type="checkbox" checked={form.vision ?? true}
              onChange={(e) => setForm({ ...form, vision: e.target.checked })} />
            支持图片输入（视觉）——默认开启（当前绝大多数模型都能读图）；确认该模型不支持时再取消勾选
          </label>
          <label className="settings-check">
            <input type="checkbox" checked={form.visionPassthrough ?? false}
              onChange={(e) => setForm({ ...form, visionPassthrough: e.target.checked })} />
            图片直注（image_url）——把图片直接发给模型（快一步，但个别网关会把 base64 压平成文本，实测看图失效时关掉）
          </label>
          <div className="settings-form__actions">
            <button type="button" className="settings-btn" onClick={test} disabled={testing}>
              {testing ? '测试中…' : '测试连接'}
            </button>
            <span className="settings-form__spacer" />
            <button type="button" className="settings-btn" onClick={() => setForm(null)}>取消</button>
            <button type="button" className="settings-btn settings-btn--primary" onClick={save} disabled={saving}>
              {saving ? '保存中…' : '保存'}
            </button>
          </div>
        </div>
      </div>
    )
  }

  // ==================== 列表态：提供商管理 + 模型分组列表 ====================

  return (
    <div className="settings-tab">
      <div className="settings-form__actions settings-new">
        <button type="button" className="settings-btn settings-btn--primary" onClick={() => setWizardOpen(true)}>
          从端点导入
        </button>
        <button type="button" className="settings-btn" onClick={() => openForm(null)}>
          手动新建
        </button>
        <span className="settings-form__spacer" />
        <button type="button" className="settings-btn" onClick={() => openProviderForm(null)}>
          ＋ 新建提供商
        </button>
      </div>
      {wizardOpen && (
        <ModelImportWizard
          profiles={profiles}
          onImport={async (drafts) => {
            setWizardOpen(false)
            try {
              for (const d of drafts) {
                await saveModelProfile(d)
              }
              await reload()
            } catch (e) {
              setError(e instanceof Error ? e.message : '导入失败')
            }
          }}
          onCancel={() => setWizardOpen(false)}
        />
      )}
      {msg && <p className="settings-ok">{msg}</p>}
      {error && <p className="settings-error">{error}</p>}

      {cards.length === 0 && !wizardOpen && (
        <p className="settings-hint">暂无模型，聊天走服务端默认模型。</p>
      )}
      {cards.map((c) => {
        // 组内模型共享提供商级信息（协议/端点/key 掩码），只在卡头显示一次，行内不再重复
        const pv = c.provider
        const meta = [
          pv ? (PROTOCOL_LABEL[pv.protocol] ?? pv.protocol) : '',
          pv?.baseUrl || (c.profiles[0]?.baseUrl ?? ''),
          pv?.apiKeyMasked || pv?.keyIdMasked || c.profiles[0]?.apiKeyMasked || '',
          `${c.profiles.length} 个模型`,
        ].filter(Boolean).join(' · ')
        return (
          <section key={c.key} className="settings-memory__card settings-model-group">
            <div className="settings-memory__head">
              <span className="settings-memory__title"><ProviderBadge name={c.name} color={c.color} /></span>
              <span className="settings-memory__meta">{meta}</span>
            </div>
            {c.profiles.length > 0 && (
              <ul className="settings-list">
                {c.profiles.map((p) => (
                  <li
                    key={p.id}
                    className={`settings-item ${p.isDefault ? 'settings-item--default' : ''} ${p.enabled === false ? 'settings-item--disabled' : ''}`}
                  >
                    <div className="settings-item__main">
                      <span className="settings-item__title">
                        {p.name}
                        {p.isDefault && <em className="settings-item__badge">默认</em>}
                        {p.enabled === false && <em className="settings-item__badge settings-item__badge--muted">已关闭</em>}
                      </span>
                      <span className="settings-item__meta">
                        {/* 模型标识与档案名同值时不重复（导入多按模型名建档，此前两行同一串字） */}
                        {[
                          p.model && p.model !== p.name ? p.model : '',
                          p.reasoning ? '推理' : '',
                          p.vision !== false ? '视觉' : '',
                          p.streaming === false ? '非流式' : '',
                          p.contextWindow ? `${Math.round(p.contextWindow / 1000)}K ctx` : '',
                        ].filter(Boolean).join(' · ')}
                      </span>
                    </div>
                    <div className="settings-item__actions">
                      <button
                        type="button"
                        className={`settings-btn ${p.enabled === false ? '' : 'settings-btn--ghost'}`}
                        disabled={busyId === p.id}
                        onClick={() => void toggleEnabled(p)}
                      >
                        {p.enabled === false ? '启用' : '关闭'}
                      </button>
                      {!p.isDefault && p.enabled !== false && (
                        <button type="button" className="settings-btn settings-btn--ghost" onClick={() => void setDefault(p)}>设为默认</button>
                      )}
                      <button type="button" className="settings-btn" onClick={() => openForm(p)}>编辑</button>
                      <button type="button" className="settings-btn settings-btn--danger" onClick={() => void remove(p)}>删除</button>
                    </div>
                  </li>
                ))}
              </ul>
            )}
            {pv && (
              <div className="settings-model-group__actions">
                <button type="button" className="settings-btn settings-btn--ghost" onClick={() => openProviderForm(pv)}>编辑提供商</button>
                <button type="button" className="settings-btn settings-btn--danger settings-btn--ghost" onClick={() => void removeProvider(pv)}>删除提供商</button>
              </div>
            )}
          </section>
        )
      })}
    </div>
  )
}
