import { useEffect, useState } from 'react'
import type { ModelProfile, ModelProfileView, ModelProtocol } from '../../types'
import {
  deleteModelProfile,
  fetchModelProfiles,
  saveModelProfile,
  testModelProfile,
  type ModelTestResult,
} from '../../api/client'
import ModelImportWizard from './ModelImportWizard'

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

const EMPTY_FORM: ModelProfile = { name: '', protocol: 'openai', baseUrl: '', apiKey: '', model: '', maxTokens: undefined }

/** 模型 Tab：档案 CRUD + 连通性测试 + 设为默认。
 *  列表为脱敏视图（apiKeyMasked）；编辑时 apiKey 留空 = 保留原值。
 */
export default function SettingsModelTab() {
  const [profiles, setProfiles] = useState<ModelProfileView[]>([])
  const [form, setForm] = useState<ModelProfile | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [testing, setTesting] = useState(false)
  const [testResult, setTestResult] = useState<ModelTestResult | null>(null)
  const [saving, setSaving] = useState(false)
  /** 编辑中档案的 key 掩码（有值时 API Key 输入框 placeholder 显示，表明库里已有 key） */
  const [editingMask, setEditingMask] = useState('')
  /** 导入向导打开时记录来源（编辑已有档案会被向导预填替换） */
  const [wizardOpen, setWizardOpen] = useState(false)

  const reload = async () => {
    const r = await fetchModelProfiles()
    if (r) setProfiles(r.profiles)
  }
  useEffect(() => { void reload() }, [])

  const openForm = (view: ModelProfileView | null) => {
    setError(null)
    setTestResult(null)
    if (!view) {
      setForm({ ...EMPTY_FORM })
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
      vision: view.vision,
      contextWindow: view.contextWindow,
    })
    setEditingMask(view.apiKeyMasked ?? '')
  }

  const save = async () => {
    if (!form) return
    setSaving(true)
    try {
      await saveModelProfile(form)
      setForm(null)
      await reload()
    } catch (e) {
      setError(e instanceof Error ? e.message : '保存失败')
    } finally {
      setSaving(false)
    }
  }

  const remove = async (p: ModelProfileView) => {
    if (!p.id || !window.confirm(`删除档案「${p.name}」？${p.isDefault ? '（该档案为默认，删除后聊天回退 demo 端点）' : ''}`)) return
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
      contextWindow: p.contextWindow && p.contextWindow > 0 ? p.contextWindow : 0,
    }, true)
    await reload()
  }

  const test = async () => {
    if (!form) return
    setTesting(true)
    setTestResult(null)
    try {
      setTestResult(await testModelProfile(form))
    } catch (e) {
      setTestResult({ ok: false, error: e instanceof Error ? e.message : '测试失败' })
    } finally {
      setTesting(false)
    }
  }

  if (form) {
    const isHqai = form.protocol === 'hqai'
    return (
      <div className="settings-tab">
        <div className="settings-form">
          <label>
            名称
            <input value={form.name} onChange={(e) => setForm({ ...form, name: e.target.value })} placeholder="如 DeepSeek 官方" />
          </label>
          <label>
            协议
            <select value={form.protocol} onChange={(e) => setForm({ ...form, protocol: e.target.value as ModelProtocol })}>
              {PROTOCOLS.map((p) => <option key={p.value} value={p.value}>{p.label}</option>)}
            </select>
          </label>
          {isHqai ? (
            <p className="settings-hint">使用服务端 .env 配置的 HQAI 凭证，无需填写 API Key。</p>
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
              <label>
                模型名
                <input value={form.model} onChange={(e) => setForm({ ...form, model: e.target.value })} placeholder="deepseek-chat" />
              </label>
              <label>
                Max Tokens（最大输出；留空用服务端默认）
                <input type="number" value={form.maxTokens ?? ''} onChange={(e) => setForm({ ...form, maxTokens: e.target.value ? Number(e.target.value) : undefined })} placeholder="留空=默认" />
              </label>
              <label>
                上下文窗口（tokens；留空则按端点 /models 探测，探测不到显示为估算）
                <input type="number" value={form.contextWindow ?? ''} onChange={(e) => setForm({ ...form, contextWindow: e.target.value ? Number(e.target.value) : undefined })} placeholder="如 128000" />
              </label>
            </>
          )}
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
            <input type="checkbox" checked={form.vision ?? false}
              onChange={(e) => setForm({ ...form, vision: e.target.checked })} />
            支持图片输入（视觉）——上传图片后直接看图回答；不勾选时仍可尝试，但多数模型会答复看不清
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

  return (
    <div className="settings-tab">
      <div className="settings-form__actions settings-new">
        <button type="button" className="settings-btn settings-btn--primary" onClick={() => setWizardOpen(true)}>
          从端点导入
        </button>
        <button type="button" className="settings-btn" onClick={() => openForm(null)}>
          手动新建
        </button>
      </div>
      {wizardOpen && (
        <ModelImportWizard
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
      {profiles.length === 0 && !wizardOpen && (
        <p className="settings-hint">暂无档案，聊天走服务端默认模型。</p>
      )}
      <ul className="settings-list">
        {profiles.map((p) => (
          <li key={p.id} className={`settings-item ${p.isDefault ? 'settings-item--default' : ''}`}>
            <div className="settings-item__main">
              <span className="settings-item__title">
                {p.name}
                {p.isDefault && <em className="settings-item__badge">默认</em>}
              </span>
              <span className="settings-item__meta">
                {PROTOCOL_LABEL[p.protocol] ?? p.protocol}
                {p.model ? ` · ${p.model}` : ''}
                {p.apiKeyMasked ? ` · ${p.apiKeyMasked}` : ''}
                {p.reasoning ? ' · 推理' : ''}
                {p.streaming === false ? ' · 非流式' : ''}
                {p.contextWindow ? ` · ${Math.round(p.contextWindow / 1000)}K ctx` : ''}
              </span>
            </div>
            <div className="settings-item__actions">
              {!p.isDefault && (
                <button type="button" className="settings-btn" onClick={() => setDefault(p)}>设为默认</button>
              )}
              <button type="button" className="settings-btn" onClick={() => openForm(p)}>编辑</button>
              <button type="button" className="settings-btn settings-btn--danger" onClick={() => remove(p)}>删除</button>
            </div>
          </li>
        ))}
      </ul>
    </div>
  )
}
