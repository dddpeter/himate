import { useState } from 'react'
import { discoverEndpointModels } from '../../api/client'
import type { DiscoveredModel, ModelProfile } from '../../types'

/** 从用户填写的 OpenAI 兼容端点导入模型：填 baseUrl+key → 发现模型 → 勾选（可多选批量导入）。 */
export default function ModelImportWizard({ onPick, onImport, onCancel }: {
  /** 单选导入 */
  onPick?: (draft: ModelProfile) => void
  /** 批量导入 */
  onImport?: (drafts: ModelProfile[]) => void
  onCancel: () => void
}) {
  const [baseUrl, setBaseUrl] = useState('')
  const [apiKey, setApiKey] = useState('')
  const [models, setModels] = useState<DiscoveredModel[] | null>(null)
  const [checked, setChecked] = useState<Set<string>>(new Set())
  const [error, setError] = useState<string | null>(null)
  const [loading, setLoading] = useState(false)
  const [filter, setFilter] = useState('')

  const discover = async () => {
    if (!baseUrl.trim()) {
      setError('请填写端点地址，如 https://api.deepseek.com/v1')
      return
    }
    setLoading(true)
    setError(null)
    setModels(null)
    setChecked(new Set())
    const r = await discoverEndpointModels(baseUrl.trim(), apiKey.trim())
    setLoading(false)
    if (!r.ok || !r.models) {
      setError(r.error ?? '发现失败')
      return
    }
    if (r.models.length === 0) {
      setError('端点返回了空模型清单')
      return
    }
    setModels(r.models)
  }

  const buildDraft = (m: DiscoveredModel): ModelProfile => ({
    name: m.id,
    protocol: 'openai',
    baseUrl: baseUrl.trim(),
    apiKey: apiKey.trim(),
    model: m.id,
    // 端点自报优先；拿不到就留空，交给服务端/用户在设置里确定——
    // 写死一个数会与模型真实能力不符（例如实际 96K 输出被记成 32K）
    maxTokens: m.maxTokens && m.maxTokens > 0 ? m.maxTokens : undefined,
    contextWindow: m.contextWindow && m.contextWindow > 0 ? m.contextWindow : undefined,
    streaming: true,
    reasoning: false,
  })

  const toggle = (id: string) => {
    setChecked((prev) => {
      const next = new Set(prev)
      if (next.has(id)) next.delete(id)
      else next.add(id)
      return next
    })
  }

  const importChecked = () => {
    if (!models) return
    const drafts = models.filter((m) => checked.has(m.id)).map(buildDraft)
    if (drafts.length === 0) return
    void (onImport ?? ((ds: ModelProfile[]) => onPick?.(ds[0])))?.(drafts)
  }

  const filtered = models?.filter((m) => !filter || m.id.toLowerCase().includes(filter.toLowerCase()))

  return (
    <div className="settings-tab">
      <p className="settings-hint">
        填写 OpenAI 兼容端点（/v1/models 协议），从该端点发现真实可用的模型并导入。
        导入的模型自动归入同一提供商（凭证共享，换 Key 一次生效）。
        <br />端点示例：https://api.deepseek.com/v1 · https://hqai-gw.xxx/openai/v1
      </p>
      <div className="settings-form">
        <label>
          端点地址
          <input value={baseUrl} onChange={(e) => setBaseUrl(e.target.value)}
            placeholder="https://api.deepseek.com/v1" />
        </label>
        <label>
          API Key
          <input type="password" value={apiKey} onChange={(e) => setApiKey(e.target.value)} placeholder="sk-..." />
        </label>
        <div className="settings-form__actions">
          <span />
          <button type="button" className="settings-btn settings-btn--primary" onClick={discover} disabled={loading}>
            {loading ? '发现中…' : '发现模型'}
          </button>
        </div>
      </div>
      {error && <p className="settings-error">{error}</p>}
      {models && models.length > 0 && (
        <>
          <p className="settings-hint">
            发现 {models.length} 个模型，勾选后导入（额度由端点自报，拿不到则留空，导入后可改）：
            <button type="button" className="settings-link" onClick={() => setChecked(new Set(models.map((m) => m.id)))}>全选</button>
            {' · '}
            <button type="button" className="settings-link" onClick={() => setChecked(new Set())}>清空</button>
          </p>
          <input className="settings-form__filter" placeholder="过滤模型 id…" value={filter} onChange={(e) => setFilter(e.target.value)} />
          <ul className="settings-list settings-list--scroll">
            {filtered?.map((m) => (
              <li key={m.id}>
                <button type="button" className="settings-row" onClick={() => toggle(m.id)}>
                  <span className="settings-row__title">
                    <input type="checkbox" checked={checked.has(m.id)} onChange={() => toggle(m.id)} />
                    {m.id}
                    {m.ownedBy ? <span className="settings-row__tag">{m.ownedBy}</span> : null}
                  </span>
                  {m.contextWindow && m.contextWindow > 0
                    ? <span className="settings-row__meta">{Math.round(m.contextWindow / 1000)}K ctx</span>
                    : null}
                </button>
              </li>
            ))}
            {filtered?.length === 0 && <li className="settings-hint">无匹配模型</li>}
          </ul>
          <div className="settings-form__actions">
            <span />
            <button type="button" className="settings-btn" onClick={onCancel}>取消</button>
            <button type="button" className="settings-btn settings-btn--primary" onClick={importChecked}
              disabled={checked.size === 0}>
              导入 {checked.size > 0 ? `${checked.size} 个` : ''}模型
            </button>
          </div>
        </>
      )}
    </div>
  )
}
