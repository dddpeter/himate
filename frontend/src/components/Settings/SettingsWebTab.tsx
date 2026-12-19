import { useCallback, useEffect, useState } from 'react'
import {
  fetchSearxngSettings,
  putSearxngSettings,
  fetchWebToolsStatus,
  setWebFetchEnabled,
  setWebFetchJina,
  setWebSearchProvider,
  setWebTavilyKey,
} from '../../api/client'
import type { SearxngSettingsDto, WebToolsStatus } from '../../types'

const PROVIDER_LABEL: Record<string, string> = {
  searxng: 'SearXNG（本地）',
  tavily: 'Tavily（云端）',
}

/**
 * 联网 Tab（PLAN-WEB-TOOLS）：网页抓取总闸与 Jina 降级开关、搜索引擎切换、Tavily key 管理。
 *
 * <p>全部存后端 SQLite，改完下一次对话/搜索即生效（工具与引擎路由每次调用取当前值）。
 * Tavily key 只写不读，界面仅展示「已配置/未配置」。
 */
export default function SettingsWebTab() {
  const [status, setStatus] = useState<WebToolsStatus | null>(null)
  const [loadError, setLoadError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const [msg, setMsg] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [apiKeyDraft, setApiKeyDraft] = useState('')
  /** SearXNG 连接设置（PLAN-MEDIA-UI R3）：enabled/baseUrl/language/maxResults */
  const [searxng, setSearxng] = useState<SearxngSettingsDto | null>(null)
  const [sxBaseUrl, setSxBaseUrl] = useState('')
  const [sxLanguage, setSxLanguage] = useState('')
  const [sxMax, setSxMax] = useState('')
  const [sxMsg, setSxMsg] = useState<string | null>(null)
  const [sxError, setSxError] = useState<string | null>(null)

  const load = useCallback(async () => {
    const [s, sx] = await Promise.all([fetchWebToolsStatus(), fetchSearxngSettings()])
    if (!s) {
      setLoadError('加载失败：无法连接后端服务')
      return
    }
    setLoadError(null)
    setStatus(s)
    if (sx) {
      setSearxng(sx)
      // 草稿只在首次载入填充，保存成功后同步（不打断用户正在编辑的内容）
      setSxBaseUrl((v) => (v === '' ? sx.baseUrl : v))
      setSxLanguage((v) => (v === '' ? sx.language : v))
      setSxMax((v) => (v === '' ? String(sx.maxResults) : v))
    }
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

  /** 保存 SearXNG 连接（PLAN-MEDIA-UI R3）：改完下一轮搜索生效。 */
  const saveSearxng = async (patch: Record<string, unknown>, okText: string) => {
    if (busy) return
    setBusy(true)
    setSxError(null)
    try {
      const next = await putSearxngSettings(patch)
      setSearxng(next)
      setSxMsg(okText)
    } catch (e) {
      setSxError(e instanceof Error ? e.message : '保存失败')
    } finally {
      setBusy(false)
    }
  }

  const toggleFetch = async () => {
    if (busy || !status) return
    setBusy(true)
    const next = !status.fetch.enabled
    const r = await setWebFetchEnabled(next)
    setBusy(false)
    if (!r.ok) {
      fail(r.error || '切换失败')
      return
    }
    flash(next ? '网页抓取已开启，模型下一轮对话即可使用' : '网页抓取已关闭，模型调用会被拒绝')
    await load()
  }

  const toggleJina = async () => {
    if (busy || !status) return
    setBusy(true)
    const next = !status.fetch.jinaEnabled
    const r = await setWebFetchJina(next)
    setBusy(false)
    if (!r.ok) {
      fail(r.error || '切换失败')
      return
    }
    flash(next ? 'Jina 降级已开启：复杂页面会经 r.jina.ai 转换' : 'Jina 降级已关闭：不再向第三方发送 URL')
    await load()
  }

  const changeProvider = async (provider: string) => {
    if (busy || !status || status.search.provider === provider) return
    if (provider === 'tavily' && !status.search.tavilyConfigured) {
      fail('Tavily 未配置 API key：先在下方填入 key 再切换')
      return
    }
    setBusy(true)
    const r = await setWebSearchProvider(provider)
    setBusy(false)
    if (!r.ok) {
      fail(r.error || '切换失败')
      return
    }
    flash(`搜索引擎已切换为 ${PROVIDER_LABEL[provider] || provider}`)
    await load()
  }

  const saveKey = async () => {
    if (busy || !status) return
    const key = apiKeyDraft.trim()
    if (!key) {
      fail('API key 不能为空；如需清除请点「清除」')
      return
    }
    setBusy(true)
    const r = await setWebTavilyKey(key)
    setBusy(false)
    if (!r.ok) {
      fail(r.error || '保存失败')
      return
    }
    setApiKeyDraft('')
    flash('Tavily API key 已保存，下一次搜索即生效')
    await load()
  }

  const clearKey = async () => {
    if (busy || !status) return
    setBusy(true)
    const r = await setWebTavilyKey('')
    setBusy(false)
    if (!r.ok) {
      fail(r.error || '清除失败')
      return
    }
    setApiKeyDraft('')
    flash('Tavily API key 已清除；搜索引擎将回退 SearXNG')
    await load()
  }

  return (
    <div className="settings-tab settings-skill">
      <div className="settings-skill__bar">
        <div className="settings-shell__switch-row">
          <button
            type="button"
            role="switch"
            aria-checked={!!status?.fetch.enabled}
            aria-label="网页抓取总闸"
            className={`settings-switch ${status?.fetch.enabled ? 'settings-switch--on' : ''}`}
            disabled={busy || !status}
            onClick={() => void toggleFetch()}
          >
            <span className="settings-switch__track">
              <span className="settings-switch__thumb" />
            </span>
          </button>
          <span className="settings-web__status">
            {status === null
              ? '加载中…'
              : status.fetch.enabled
                ? `网页抓取已开启，每会话最多 ${status.fetch.maxFetches} 次`
                : '网页抓取已关闭，模型不能抓取网页'}
          </span>
        </div>
        <button type="button" className="settings-btn" onClick={() => void load()}>
          刷新
        </button>
      </div>

      {loadError && (
        <p className="settings-error">
          {loadError}
          <button type="button" className="settings-btn" onClick={() => void load()}>重试</button>
        </p>
      )}

      {status && (
        <>
          <div className="settings-memory__card">
            <div className="settings-memory__head">
              <span className="settings-memory__title">Jina Reader 降级</span>
              <span className="settings-head-switch">
                <span className="settings-memory__meta">
                  {status.fetch.jinaEnabled ? '复杂页面经 r.jina.ai 转换' : '关闭，不向第三方发送 URL'}
                </span>
              <button
                type="button"
                role="switch"
                aria-checked={status.fetch.jinaEnabled}
                aria-label="Jina Reader 降级开关"
                className={`settings-switch ${status.fetch.jinaEnabled ? 'settings-switch--on' : ''}`}
                disabled={busy}
                onClick={() => void toggleJina()}
              >
                <span className="settings-switch__track">
                  <span className="settings-switch__thumb" />
                </span>
              </button>
              </span>
            </div>
            <p className="settings-hint">
              直抓拿不到正文（JS 渲染/反爬/PDF）时，把网址发送给 r.jina.ai 由其云端转换成
              Markdown 再返回。开启意味着该第三方能看到被访问的 URL；关闭后只做本地直抓。
            </p>
          </div>

          <div className="settings-memory__card">
            <div className="settings-memory__head">
              <span className="settings-memory__title">联网搜索引擎</span>
              <span className="settings-memory__meta">研究链路 web_search 使用，切换即时生效</span>
            </div>
            <div className="settings-shell__modes">
              {status.search.providers.map((p) => {
                const disabled = busy || status.search.provider === p
                  || (p === 'tavily' && !status.search.tavilyConfigured)
                return (
                  <button
                    key={p}
                    type="button"
                    className={`settings-btn ${status.search.provider === p ? 'settings-btn--primary' : ''}`}
                    disabled={disabled}
                    data-tip={p === 'tavily' && !status.search.tavilyConfigured ? '未配置 API key' : undefined}
                    onClick={() => void changeProvider(p)}
                  >
                    {PROVIDER_LABEL[p] || p}
                  </button>
                )
              })}
            </div>
            <p className="settings-hint">
              SearXNG 为本地元搜索实例（{status.search.searxngEnabled ? '已启用' : '已停用'}，连接配置见下方）；Tavily 为云端搜索，免费额度 1000 次/月。选了 Tavily 但 key
              被清除时会自动回退 SearXNG。
            </p>
          </div>

          {/* SearXNG 连接（PLAN-MEDIA-UI R3）：改完下一轮搜索生效 */}
          {searxng && (
            <div className="settings-memory__card">
              <div className="settings-memory__head">
                <span className="settings-memory__title">SearXNG 连接</span>
                <span className="settings-head-switch">
                  <span className="settings-memory__meta">
                    {searxng.enabled ? '已启用，下一轮搜索生效' : '已停用，改用 Tavily'}
                  </span>
                <button
                  type="button"
                  role="switch"
                  aria-checked={searxng.enabled}
                  aria-label="SearXNG 启用开关"
                  className={`settings-switch ${searxng.enabled ? 'settings-switch--on' : ''}`}
                  disabled={busy}
                  onClick={() => void saveSearxng({ enabled: !searxng.enabled }, !searxng.enabled ? 'SearXNG 已启用' : 'SearXNG 已停用')}
                >
                  <span className="settings-switch__track">
                    <span className="settings-switch__thumb" />
                  </span>
                </button>
                </span>
              </div>
              <div className="settings-agent__grid">
                <label className="settings-field settings-agent__field">
                  <span className="settings-agent__name">
                    服务地址
                    {searxng.baseUrlSource !== 'db' && <em className="settings-agent__tag">出厂默认</em>}
                  </span>
                  <input
                    value={sxBaseUrl}
                    placeholder="http://localhost:18080"
                    onChange={(e) => setSxBaseUrl(e.target.value)}
                    disabled={busy}
                  />
                  <span className="settings-hint settings-agent__hint">SearXNG 根地址，不带 /search</span>
                </label>
                <label className="settings-field settings-agent__field">
                  <span className="settings-agent__name">搜索语言</span>
                  <input
                    value={sxLanguage}
                    placeholder="zh-CN"
                    onChange={(e) => setSxLanguage(e.target.value)}
                    disabled={busy}
                  />
                  <span className="settings-hint settings-agent__hint">留空回退 zh-CN</span>
                </label>
                <label className="settings-field settings-agent__field">
                  <span className="settings-agent__name">
                    返回结果数
                  </span>
                  <input
                    type="number"
                    min={1}
                    max={50}
                    value={sxMax}
                    onChange={(e) => setSxMax(e.target.value)}
                    disabled={busy}
                  />
                  <span className="settings-hint settings-agent__hint">1–50 条</span>
                </label>
              </div>
              <div className="settings-web__actions">
                <button
                  type="button"
                  className="settings-btn settings-btn--primary"
                  disabled={busy}
                  onClick={() =>
                    void saveSearxng(
                      { baseUrl: sxBaseUrl, language: sxLanguage, maxResults: sxMax === '' ? undefined : Number(sxMax) },
                      'SearXNG 连接已保存，下一轮搜索生效',
                    )
                  }
                >
                  保存连接
                </button>
                <button
                  type="button"
                  className="settings-btn"
                  disabled={busy}
                  onClick={() => {
                    setSxBaseUrl(searxng.baseUrl)
                    setSxLanguage(searxng.language)
                    setSxMax(String(searxng.maxResults))
                  }}
                >
                  还原显示
                </button>
              </div>
              {sxMsg && <p className="settings-ok">{sxMsg}</p>}
              {sxError && <p className="settings-error">{sxError}</p>}
            </div>
          )}

          <div className="settings-memory__card">
            <div className="settings-memory__head">
              <span className="settings-memory__title">Tavily API Key</span>
              <span className="settings-memory__meta">
                {status.search.tavilyConfigured ? '已配置' : '未配置'}
              </span>
            </div>
            <div className="settings-web__inline">
              <label className="settings-field">
                <span>API Key</span>
                <input
                  type="password"
                  autoComplete="off"
                  placeholder={status.search.tavilyConfigured ? '已保存，输入新 key 覆盖' : 'tvly-…'}
                  value={apiKeyDraft}
                  onChange={(e) => setApiKeyDraft(e.target.value)}
                  disabled={busy}
                />
              </label>
              <button type="button" className="settings-btn settings-btn--primary" disabled={busy || !apiKeyDraft.trim()} onClick={() => void saveKey()}>
                保存
              </button>
              {status.search.tavilyConfigured && (
                <button type="button" className="settings-btn" disabled={busy} onClick={() => void clearKey()}>
                  清除
                </button>
              )}
            </div>
            <p className="settings-hint">
              key 只存本机 SQLite，不会回显；也可用环境变量 TAVILY_API_KEY 作为首次默认值
              （界面保存过之后以界面为准）。免费申请：tavily.com。
            </p>
          </div>
        </>
      )}

      {msg && <p className="settings-ok">{msg}</p>}
      {error && <p className="settings-error">{error}</p>}
    </div>
  )
}
