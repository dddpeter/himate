import { useEffect, useMemo, useState } from 'react'
import { discoverEndpointModels, fetchModelProviders } from '../../api/client'
import type { DiscoveredModel, ModelProfile, ModelProfileView, ModelProviderDto } from '../../types'

/** 「手动填写端点」选项值 */
const MANUAL = '__manual__'

/** 端点归一化：去空白、去尾部斜杠、小写（与后端指纹匹配口径同向，忽略书写差异） */
const normUrl = (u?: string) => (u ?? '').trim().replace(/\/+$/, '').toLowerCase()

/** 从端点导入模型：已有提供商直接选择（端点与 Key 自动带出，免重复输入），也可手动填写
 *  baseUrl+key → 发现模型 → 勾选（可多选批量导入）。导入草稿带 providerId（挂现有提供商，
 *  服务端从提供商带出凭证）；手动填写则按凭证指纹 find-or-create 自动归组。 */
export default function ModelImportWizard({ profiles, onPick, onImport, onCancel }: {
  /** 现有模型档案：用于判定「同提供商同模型」已导入，勾选阶段就禁止重复 */
  profiles: ModelProfileView[]
  /** 单选导入 */
  onPick?: (draft: ModelProfile) => void
  /** 批量导入 */
  onImport?: (drafts: ModelProfile[]) => void
  onCancel: () => void
}) {
  const [providers, setProviders] = useState<ModelProviderDto[]>([])
  const [providerSel, setProviderSel] = useState('') // ''=未手动选择，用派生默认（第一个可用提供商）
  const [baseUrl, setBaseUrl] = useState('')
  const [apiKey, setApiKey] = useState('')
  const [models, setModels] = useState<DiscoveredModel[] | null>(null)
  const [checked, setChecked] = useState<Set<string>>(new Set())
  const [error, setError] = useState<string | null>(null)
  const [loading, setLoading] = useState(false)
  const [filter, setFilter] = useState('')

  useEffect(() => {
    void fetchModelProviders().then(setProviders)
  }, [])

  // 可发现的提供商：必须有 baseUrl（demo 无端点、hqai 空端点进不了 /models 协议）
  const discoverable = providers.filter((g) => g.baseUrl)
  const activeSel = providerSel || discoverable[0]?.id || MANUAL
  const usingProvider = activeSel !== MANUAL
  const picked = providers.find((g) => g.id === activeSel)

  /** 目标提供商下已存在的模型标识：服务端 upsert 不做唯一性校验，
   *  同一提供商同一模型可被反复导入——前端在勾选阶段就挡掉。
   *  归属判定：选了提供商按 providerId；手填端点按 baseUrl 对齐到现有提供商
   *  （后端按凭证指纹 find-or-create，同端点同 key 会归入同一提供商）。 */
  const existingModels = useMemo(() => {
    const set = new Set<string>()
    const providerId = usingProvider ? picked?.id : undefined
    const endpoint = normUrl(usingProvider ? picked?.baseUrl : baseUrl)
    for (const p of profiles) {
      const sameProvider = providerId
        ? p.providerId === providerId
          || (!p.providerId && !!endpoint && normUrl(p.baseUrl) === endpoint)
        : !!endpoint && (
          normUrl(p.baseUrl) === endpoint
          || normUrl(providers.find((g) => g.id === p.providerId)?.baseUrl) === endpoint
        )
      if (sameProvider) set.add((p.model || p.name).trim())
    }
    return set
  }, [profiles, providers, usingProvider, picked, baseUrl])

  const discover = async () => {
    if (!usingProvider && !baseUrl.trim()) {
      setError('请填写端点地址，如 https://api.deepseek.com/v1')
      return
    }
    setLoading(true)
    setError(null)
    setModels(null)
    setChecked(new Set())
    const r = usingProvider
      ? await discoverEndpointModels('', '', activeSel)
      : await discoverEndpointModels(baseUrl.trim(), apiKey.trim())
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
    protocol: usingProvider ? (picked?.protocol ?? 'openai') : 'openai',
    // 挂现有提供商：端点/凭证留空，服务端 fillFromProvider 从提供商带出（提供商是事实源）
    baseUrl: usingProvider ? '' : baseUrl.trim(),
    apiKey: usingProvider ? '' : apiKey.trim(),
    providerId: usingProvider ? picked?.id : undefined,
    model: m.id,
    // 端点自报优先；拿不到就留空，交给服务端/用户在设置里确定——
    // 写死一个数会与模型真实能力不符（例如实际 96K 输出被记成 32K）
    maxTokens: m.maxTokens && m.maxTokens > 0 ? m.maxTokens : undefined,
    contextWindow: m.contextWindow && m.contextWindow > 0 ? m.contextWindow : undefined,
    streaming: true,
    reasoning: false,
  })

  const toggle = (id: string) => {
    if (existingModels.has(id)) return
    setChecked((prev) => {
      const next = new Set(prev)
      if (next.has(id)) next.delete(id)
      else next.add(id)
      return next
    })
  }

  const importChecked = () => {
    if (!models) return
    const drafts = models
      .filter((m) => checked.has(m.id) && !existingModels.has(m.id))
      .map(buildDraft)
    if (drafts.length === 0) return
    void (onImport ?? ((ds: ModelProfile[]) => onPick?.(ds[0])))?.(drafts)
  }

  const filtered = models?.filter((m) => !filter || m.id.toLowerCase().includes(filter.toLowerCase()))
  /** 已导入（同提供商同模型）的数量：提示用 */
  const existingCount = models?.filter((m) => existingModels.has(m.id)).length ?? 0

  return (
    <div className="settings-tab">
      <p className="settings-hint">
        已有提供商直接选择导入（地址与 Key 自动带出）；没有合适的就手动填写 OpenAI 兼容端点（/v1/models 协议）。
        导入的模型归入所选/同端点提供商（凭证共享，换 Key 一次生效）。
        <br />端点示例：https://api.deepseek.com/v1 · https://hqai-gw.xxx/openai/v1
      </p>
      <div className="settings-form">
        <label>
          模型提供商
          <select value={activeSel} onChange={(e) => {
            setProviderSel(e.target.value)
            setModels(null) // 换来源后旧发现结果已失效
            setError(null)
          }}>
            {discoverable.map((g) => (
              <option key={g.id} value={g.id}>{g.name}（{g.baseUrl}）</option>
            ))}
            <option value={MANUAL}>手动填写端点…</option>
          </select>
        </label>
        {usingProvider ? (
          <p className="settings-hint">
            端点与 API Key 使用提供商「{picked?.name}」的配置
            {picked?.apiKeyMasked ? `（${picked.apiKeyMasked}）` : ''}，直接发现模型即可；换 Key 请编辑该提供商。
          </p>
        ) : (
          <>
            <label>
              端点地址
              <input value={baseUrl} onChange={(e) => setBaseUrl(e.target.value)}
                placeholder="https://api.deepseek.com/v1" />
            </label>
            <label>
              API Key
              <input type="password" value={apiKey} onChange={(e) => setApiKey(e.target.value)} placeholder="sk-..." />
            </label>
          </>
        )}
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
            发现 {models.length} 个模型，勾选后导入（额度由端点自报，拿不到则留空，导入后可改）
            {existingCount > 0 ? `；其中 ${existingCount} 个该提供商已有，已禁止重复导入` : ''}：
            <button type="button" className="settings-link"
              onClick={() => setChecked(new Set(models.filter((m) => !existingModels.has(m.id)).map((m) => m.id)))}>全选</button>
            {' · '}
            <button type="button" className="settings-link" onClick={() => setChecked(new Set())}>清空</button>
          </p>
          <input className="settings-form__filter" placeholder="过滤模型 id…" value={filter} onChange={(e) => setFilter(e.target.value)} />
          <ul className="settings-list settings-list--scroll">
            {filtered?.map((m) => {
              const exists = existingModels.has(m.id)
              return (
                <li key={m.id}>
                  <button type="button" className="settings-row" onClick={() => toggle(m.id)}
                    disabled={exists} title={exists ? '该提供商已导入此模型' : undefined}>
                    <span className="settings-row__title">
                      <input type="checkbox" checked={checked.has(m.id)} disabled={exists} onChange={() => toggle(m.id)} />
                      <span className="settings-row__name">{m.id}</span>
                      {exists ? <span className="settings-row__tag">已导入</span> : null}
                      {m.ownedBy ? <span className="settings-row__tag">{m.ownedBy}</span> : null}
                    </span>
                    {m.contextWindow && m.contextWindow > 0
                      ? <span className="settings-row__meta">{Math.round(m.contextWindow / 1000)}K ctx</span>
                      : null}
                  </button>
                </li>
              )
            })}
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
