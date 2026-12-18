import { useCallback, useEffect, useRef, useState } from 'react'
import { deleteMcpServer, fetchMcp, fetchMcpServerRaw, importMcpServers, reloadMcp, setMcpEnabled } from '../../api/client'
import type { McpImportEntry, McpImportResult, McpOverview, McpServer } from '../../types'
import { Icon } from '../Chat/Sidebar'

type Target = 'user' | 'project'
type FormKind = 'remote' | 'stdio'
type RemoteType = 'http' | 'sse'

/** 表单里的 key-value 行（请求头 / 环境变量）。 */
interface KeyValueRow {
  key: string
  value: string
}

/** 添加/编辑 MCP server 的表单状态。 */
interface ServerForm {
  name: string
  kind: FormKind
  remoteType: RemoteType
  url: string
  protocolVersion: string
  command: string
  argsText: string
  headers: KeyValueRow[]
  env: KeyValueRow[]
  target: Target
  enabled: boolean
}

/** 由表单接管、不进入「原样保留」区的字段。 */
const MANAGED_KEYS = ['type', 'url', 'headers', 'command', 'args', 'env', 'enabled', 'protocolVersion'] as const

/**
 * MCP Tab：展示 MCP server、连接状态与工具清单。
 *
 * <p>以「普通用户可用」为主设计：
 * <ul>
 *   <li>添加/编辑走引导式表单——在线服务只填名称 + URL（可选请求头），本地程序填命令 + 参数 +
 *       环境变量；保存后自动重载并回报是否连接成功；</li>
 *   <li>粘贴 JSON（Claude Desktop / 服务商文档）保留为「批量导入」高级入口，支持预览；</li>
 *   <li>启停、删除、重新加载语义不变。</li>
 * </ul>
 */
export default function SettingsMcpTab() {
  const [data, setData] = useState<McpOverview | null>(null)
  const [loadError, setLoadError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const [toggling, setToggling] = useState<string | null>(null)
  const [msg, setMsg] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)

  // 引导式添加/编辑表单
  const [formOpen, setFormOpen] = useState(false)
  const [formMode, setFormMode] = useState<'add' | 'edit'>('add')
  const [form, setForm] = useState<ServerForm>(emptyForm)
  const [formError, setFormError] = useState<string | null>(null)
  const [showAdvanced, setShowAdvanced] = useState(false)
  const [saving, setSaving] = useState(false)
  /** 编辑时保留表单未覆盖的字段（timeout / envInherit / 服务商自定义字段），保存时原样带回归。 */
  const [rawExtra, setRawExtra] = useState<Record<string, unknown> | null>(null)
  const nameRef = useRef<HTMLInputElement | null>(null)

  // 批量 JSON 导入（高级）
  const [importOpen, setImportOpen] = useState(false)
  const [importText, setImportText] = useState('')
  const [target, setTarget] = useState<Target>('user')
  const [overwrite, setOverwrite] = useState(false)
  const [importing, setImporting] = useState(false)
  const [preview, setPreview] = useState<McpImportResult | null>(null)
  const importRef = useRef<HTMLTextAreaElement | null>(null)

  /** 两击式删除确认：已点过一次删除待确认的 server 名（Tauri WebView2 无 window.confirm，只能内联确认） */
  const [confirmDelete, setConfirmDelete] = useState<string | null>(null)
  /** 工具清单展开态（按 server 名）：默认收起，点卡片头部切换，展开后限高滚动 */
  const [expanded, setExpanded] = useState<Record<string, boolean>>({})
  const confirmTimer = useRef<number | null>(null)

  const load = useCallback(async () => {
    const d = await fetchMcp()
    if (!d) {
      setLoadError('加载失败：无法连接后端服务')
      return null
    }
    setLoadError(null)
    setData(d)
    return d
  }, [])

  useEffect(() => {
    void load()
  }, [load])

  const reload = async () => {
    if (busy) return
    setBusy(true)
    setError(null)
    setMsg(null)
    const r = await reloadMcp()
    setBusy(false)
    if (r.ok === false) {
      setError(r.error || '重载失败')
      setData((prev) => (prev ? { ...prev, servers: r.servers ?? prev.servers } : r))
      return
    }
    setData(r)
    setMsg(r.message || '已刷新')
  }

  /** 把导入结果里的 server 列表合回当前视图（后端已重载客户端）。 */
  const mergeImport = (r: McpImportResult) => {
    setData((prev) => {
      if (!prev) return prev
      if (r.servers) {
        return {
          ...prev,
          servers: r.servers,
          total: r.total ?? r.servers.length,
          connected: r.connected ?? prev.connected,
          loadedAt: r.loadedAt ?? prev.loadedAt,
        }
      }
      return prev
    })
  }

  // ==================== 表单：添加 / 编辑 ====================

  const openAdd = () => {
    setForm(emptyForm())
    setRawExtra(null)
    setFormMode('add')
    setFormError(null)
    setError(null)
    setMsg(null)
    setShowAdvanced(false)
    setFormOpen(true)
    setImportOpen(false)
    setPreview(null)
    setTimeout(() => nameRef.current?.focus(), 0)
  }

  /**
   * 编辑 server：取回目标配置文件里的原始 JSON，映射到表单；表单未覆盖的字段留在 rawExtra，
   * 保存时合并回去，避免编辑一次丢掉 timeout / envInherit 等服务商字段。
   */
  const startEdit = async (server: McpServer) => {
    const source = sourceTarget(server, data)
    if (!source || saving) {
      if (!source) setError(`无法确定「${server.name}」的来源（可能来自 application.yml），请在配置文件中手动编辑`)
      return
    }
    setError(null)
    setMsg(null)
    const r = await fetchMcpServerRaw(server.name, source)
    if (!r || !r.ok || !r.config) {
      setError(r?.error || `读取「${server.name}」当前配置失败`)
      return
    }
    const cfg = r.config
    const rawType = String(cfg.type ?? '').toLowerCase()
    const isStdio = rawType === 'stdio' || (rawType === '' && typeof cfg.command === 'string')
    const extra: Record<string, unknown> = { ...cfg }
    for (const key of MANAGED_KEYS) delete extra[key]

    setRawExtra(extra)
    setForm({
      name: server.name,
      kind: isStdio ? 'stdio' : 'remote',
      remoteType: rawType === 'sse' ? 'sse' : 'http',
      url: typeof cfg.url === 'string' ? cfg.url : '',
      protocolVersion: typeof cfg.protocolVersion === 'string' ? cfg.protocolVersion : '',
      command: typeof cfg.command === 'string' ? cfg.command : '',
      argsText: Array.isArray(cfg.args) ? cfg.args.filter((a): a is string => typeof a === 'string').join('\n') : '',
      headers: rowsFrom(cfg.headers),
      env: rowsFrom(cfg.env),
      target: source,
      enabled: cfg.enabled !== false,
    })
    setShowAdvanced(
      source === 'project'
      || cfg.enabled === false
      || rawType === 'sse'
      || typeof cfg.protocolVersion === 'string',
    )
    setFormMode('edit')
    setFormError(null)
    setFormOpen(true)
    setImportOpen(false)
    setPreview(null)
    setTimeout(() => nameRef.current?.focus(), 0)
  }

  const closeForm = () => {
    if (saving) return
    setFormOpen(false)
    setFormError(null)
  }

  const patchForm = (patch: Partial<ServerForm>) => {
    setForm((prev) => ({ ...prev, ...patch }))
    setFormError(null)
  }

  /** 表单 → mcp.json 条目；校验失败返回错误文案。 */
  const buildConfig = (): { config?: Record<string, unknown>; error?: string } => {
    const name = form.name.trim()
    if (!name) return { error: '请填写服务名称' }
    if (!/^[A-Za-z0-9._-]{1,64}$/.test(name)) {
      return { error: '名称只能包含字母、数字、. _ -，且不超过 64 个字符' }
    }
    if (formMode === 'add' && data?.servers.some((s) => s.name === name)) {
      return { error: `已有名为「${name}」的服务，请换一个名称，或直接点该服务的「编辑」` }
    }

    const config: Record<string, unknown> = { ...(rawExtra || {}) }
    if (form.kind === 'remote') {
      const url = form.url.trim()
      if (!url) return { error: '请填写服务地址' }
      if (!/^https?:\/\//i.test(url)) return { error: '服务地址需以 http:// 或 https:// 开头' }
      config.type = form.remoteType
      config.url = url
      delete config.command
      delete config.args
      delete config.env
      delete config.envInherit
      const headers = rowsToObject(form.headers)
      if (Object.keys(headers).length) config.headers = headers
      else delete config.headers
      const protocolVersion = form.protocolVersion.trim()
      if (protocolVersion) config.protocolVersion = protocolVersion
      else delete config.protocolVersion
    } else {
      const command = form.command.trim()
      if (!command) return { error: '请填写启动命令，例如 npx' }
      const args = form.argsText.split(/\r?\n/).map((s) => s.trim()).filter(Boolean)
      config.type = 'stdio'
      config.command = command
      if (args.length) config.args = args
      else delete config.args
      const env = rowsToObject(form.env)
      if (Object.keys(env).length) config.env = env
      else delete config.env
      delete config.url
      delete config.headers
      delete config.protocolVersion
    }
    config.enabled = form.enabled
    return { config }
  }

  const saveForm = async () => {
    if (saving) return
    const built = buildConfig()
    if (!built.config) {
      setFormError(built.error || '请检查填写内容')
      return
    }
    const name = form.name.trim()
    setSaving(true)
    setFormError(null)
    setError(null)
    setMsg(null)
    const r = await importMcpServers({
      json: JSON.stringify({ mcpServers: { [name]: built.config } }),
      target: form.target,
      overwrite: true,
      dryRun: false,
    })
    setSaving(false)
    if (!r.ok) {
      setFormError(r.error || '保存失败')
      return
    }
    mergeImport(r)
    setFormOpen(false)
    const saved = (r.servers || []).find((s) => s.name === name)
    if (saved && form.enabled && !saved.connected) {
      setError(`「${name}」已保存，但连接失败：${saved.error || '请检查地址或命令是否正确'}`)
    } else if (saved && saved.connected) {
      setMsg(saved.toolCount > 0
        ? `「${name}」已连接，可用 ${saved.toolCount} 个工具`
        : `「${name}」已连接（该服务未提供工具）`)
    } else {
      setMsg(`已保存「${name}」${form.enabled ? '' : '（未启用）'}`)
    }
  }

  // ==================== 批量 JSON 导入（高级） ====================

  const toggleImport = () => {
    setImportOpen((v) => !v)
    setFormOpen(false)
    setPreview(null)
    setTimeout(() => importRef.current?.focus(), 0)
  }

  const runImport = async (dryRun: boolean) => {
    if (importing) return
    if (!importText.trim()) {
      setError('请先粘贴 MCP 配置内容')
      importRef.current?.focus()
      return
    }
    setImporting(true)
    setError(null)
    setMsg(null)
    const r = await importMcpServers({ json: importText, target, overwrite, dryRun })
    setImporting(false)
    if (!r.ok) {
      setError(r.error || (dryRun ? '预览失败' : '导入失败'))
      return
    }
    setPreview(r)
    if (dryRun) {
      setMsg(r.message || '预览完成（未写入）')
      return
    }
    mergeImport(r)
    setMsg(r.message || '已导入')
    setImportText('')
    setPreview(null)
    setImportOpen(false)
  }

  // ==================== 启停 / 删除 ====================

  const toggle = async (server: McpServer) => {
    const source = sourceTarget(server, data)
    if (!source || toggling) {
      if (!source) setError('该 server 来自 application.yml，无法在此启停')
      return
    }
    setToggling(server.name)
    setError(null)
    setMsg(null)
    const next = !server.enabled
    const r = await setMcpEnabled(server.name, next, source)
    setToggling(null)
    if (!r.ok) {
      // 启用类失败常见于「配置已写入但连接失败」（如远端 405）：后端状态已翻转，
      // 重拉列表让卡片状态徽章变「不可用」+ 红点（hover 带完整出错信息），
      // 不再弹整条异常横幅；仅当状态确实未生效且无连接错误可看时才报错
      const fresh = await load()
      const refreshed = fresh?.servers.find((x) => x.name === server.name)
      if (refreshed?.enabled && refreshed?.error) return
      setError(r.error || '启停失败')
      return
    }
    if (next && r.serverConnected === false) {
      // 同口径：重拉确保卡片上的 connectError 已就位（红点 hover 用），不弹横幅
      await load()
      return
    }
    mergeImport(r)
    setMsg(r.message || (next ? '已启用' : '已禁用'))
  }

  const disarm = () => {
    setConfirmDelete(null)
    if (confirmTimer.current !== null) {
      window.clearTimeout(confirmTimer.current)
      confirmTimer.current = null
    }
  }

  // 卸载时清待确认定时器
  useEffect(
    () => () => {
      if (confirmTimer.current !== null) window.clearTimeout(confirmTimer.current)
    },
    [],
  )

  const remove = async (server: McpServer) => {
    const source = sourceTarget(server, data)
    if (!source) {
      setError(`无法确定「${server.name}」的来源（可能来自 application.yml），请在配置文件中手动删除`)
      return
    }
    // 第一击：武装待确认态（3 秒内再击才真删；超时自动复位）。
    // 不能用 window.confirm：Tauri WebView2 默认禁用脚本弹窗，confirm 恒返回 false，删除永远不执行。
    if (confirmDelete !== server.name) {
      disarm()
      setConfirmDelete(server.name)
      confirmTimer.current = window.setTimeout(() => setConfirmDelete(null), 3000)
      return
    }
    disarm()
    setError(null)
    setMsg(null)
    const r = await deleteMcpServer(server.name, source)
    if (!r.ok) {
      setError(r.error || '删除失败')
      return
    }
    mergeImport(r)
    setMsg(r.message || `已删除 ${server.name}`)
  }

  return (
    <div className="settings-tab settings-skill">
      <div className="settings-skill__bar">
        <span className="settings-memory__meta">
          {data === null ? '加载中…' : `共 ${data.total} 个服务 · 已连接 ${data.connected} 个`}
        </span>
        <div className="settings-mcp__actions">
          <button
            type="button"
            className="settings-btn settings-btn--primary"
            disabled={busy || importing || saving}
            onClick={openAdd}
          >
            添加服务
          </button>
          <button type="button" className="settings-btn" disabled={busy || importing || saving} onClick={() => void reload()}>
            {busy ? '刷新中…' : '刷新'}
          </button>
        </div>
      </div>
      <p className="settings-hint">
        MCP 服务能给 AI 增加额外能力，例如联网搜索、读写文件、访问数据库。添加后自动连接，无需重启。
      </p>
      <div className="settings-mcp__subbar">
        <span className="settings-hint">已有配置文件或从服务商复制了 JSON？</span>
        <button type="button" className="settings-link" disabled={busy || importing || saving} onClick={toggleImport}>
          {importOpen ? '收起批量导入' : '批量导入 JSON'}
        </button>
      </div>

      {formOpen && (
        <div className="settings-form settings-mcp__panel">
          <div className="settings-mcp__panel-head">
            <div className="settings-mcp__panel-title">
              <strong>{formMode === 'add' ? '添加 MCP 服务' : `编辑「${form.name}」`}</strong>
              <p className="settings-hint">
                {formMode === 'add' ? '填好名称和连接方式，保存后会自动连接。' : '修改后保存，立即生效。'}
              </p>
            </div>
          </div>

          <label>
            名称
            <input
              ref={nameRef}
              value={form.name}
              disabled={formMode === 'edit' || saving}
              autoComplete="off"
              placeholder="例如：weather、github、我的文件库"
              onChange={(e) => patchForm({ name: e.target.value })}
            />
            <span className="settings-hint">用于区分多个服务，仅字母、数字、. _ -</span>
          </label>

          <div className="settings-mcp__kind" role="radiogroup" aria-label="连接方式">
            <button
              type="button"
              role="radio"
              aria-checked={form.kind === 'remote'}
              className={`settings-mcp__kind-btn ${form.kind === 'remote' ? 'settings-mcp__kind-btn--on' : ''}`}
              onClick={() => patchForm({ kind: 'remote' })}
            >
              在线服务
              <span>填写服务商提供的网址</span>
            </button>
            <button
              type="button"
              role="radio"
              aria-checked={form.kind === 'stdio'}
              className={`settings-mcp__kind-btn ${form.kind === 'stdio' ? 'settings-mcp__kind-btn--on' : ''}`}
              onClick={() => patchForm({ kind: 'stdio' })}
            >
              本地程序
              <span>运行电脑上的命令</span>
            </button>
          </div>

          {form.kind === 'remote' ? (
            <>
              <label>
                服务地址
                <input
                  value={form.url}
                  placeholder="https://example.com/mcp"
                  spellCheck={false}
                  autoComplete="off"
                  onChange={(e) => patchForm({ url: e.target.value })}
                />
                <span className="settings-hint">从服务商文档复制，通常以 /mcp 结尾。</span>
              </label>
              <KeyValueRows
                label="请求头（可选）"
                hint="需要鉴权的服务在此填写，例如 Authorization = Bearer 你的密钥。"
                rows={form.headers}
                keyPlaceholder="Authorization"
                valuePlaceholder="Bearer …"
                addLabel="+ 添加请求头"
                onChange={(headers) => patchForm({ headers })}
              />
            </>
          ) : (
            <>
              <label>
                启动命令
                <input
                  value={form.command}
                  placeholder="npx（或某个可执行文件的完整路径）"
                  spellCheck={false}
                  autoComplete="off"
                  onChange={(e) => patchForm({ command: e.target.value })}
                />
              </label>
              <label>
                参数
                <textarea
                  className="settings-mcp__textarea settings-mcp__textarea--args"
                  value={form.argsText}
                  rows={3}
                  spellCheck={false}
                  autoComplete="off"
                  placeholder={'-y\n@modelcontextprotocol/server-filesystem\nD:\\data'}
                  onChange={(e) => patchForm({ argsText: e.target.value })}
                />
                <span className="settings-hint">一行一个参数，按顺序传给命令。</span>
              </label>
              <KeyValueRows
                label="环境变量（可选）"
                hint="程序需要的额外变量，例如 API_KEY = xxx。"
                rows={form.env}
                keyPlaceholder="API_KEY"
                valuePlaceholder="值"
                addLabel="+ 添加环境变量"
                onChange={(env) => patchForm({ env })}
              />
            </>
          )}

          <div className="settings-mcp__advanced">
            <button
              type="button"
              className="settings-link settings-mcp__advanced-toggle"
              onClick={() => setShowAdvanced((v) => !v)}
            >
              {showAdvanced ? '收起高级选项' : '高级选项'}
            </button>
            {showAdvanced && (
              <div className="settings-mcp__advanced-body">
                {form.kind === 'remote' && (
                  <>
                    <label>
                      传输协议
                      <select
                        value={form.remoteType}
                        onChange={(e) => patchForm({ remoteType: e.target.value as RemoteType })}
                      >
                        <option value="http">HTTP（推荐）</option>
                        <option value="sse">SSE（旧版服务）</option>
                      </select>
                    </label>
                    <label>
                      协议版本
                      <input
                        value={form.protocolVersion}
                        placeholder="一般留空；服务商要求时再填，例如 2024-11-05"
                        spellCheck={false}
                        autoComplete="off"
                        onChange={(e) => patchForm({ protocolVersion: e.target.value })}
                      />
                    </label>
                  </>
                )}
                <label>
                  保存位置
                  <select
                    value={form.target}
                    disabled={formMode === 'edit'}
                    onChange={(e) => patchForm({ target: e.target.value as Target })}
                  >
                    <option value="user">用户级（推荐）· 所有项目可用</option>
                    <option value="project">项目级 · 仅当前项目</option>
                  </select>
                  <span className="settings-hint">
                    {formMode === 'edit' ? '编辑时保存回原配置文件。' : '用户级存于 ~/.himate/mcp.json，项目级存于当前项目的 .himate/mcp.json。'}
                  </span>
                </label>
                <label className="settings-check">
                  <input
                    type="checkbox"
                    checked={form.enabled}
                    onChange={(e) => patchForm({ enabled: e.target.checked })}
                  />
                  保存后立即启用并连接
                </label>
              </div>
            )}
          </div>

          {formError && <p className="settings-error">{formError}</p>}
          <div className="settings-form__actions">
            <button type="button" className="settings-btn settings-btn--primary" disabled={saving} onClick={() => void saveForm()}>
              {saving ? '保存中…' : '保存并连接'}
            </button>
            <button type="button" className="settings-btn" disabled={saving} onClick={closeForm}>
              取消
            </button>
          </div>
        </div>
      )}

      {importOpen && (
        <div className="settings-mcp__import">
          <p className="settings-memory__meta">批量导入 JSON（高级）</p>
          <textarea
            ref={importRef}
            className="settings-mcp__textarea"
            value={importText}
            onChange={(e) => {
              setImportText(e.target.value)
              setPreview(null)
            }}
            rows={7}
            spellCheck={false}
            autoComplete="off"
            placeholder={'从服务商文档或 Claude Desktop 复制 mcpServers 片段，可一次多个：\n{\n  "mcpServers": {\n    "weather": {"url": "http://localhost:3002/mcp"},\n    "files": {"command": "npx", "args": ["-y", "@modelcontextprotocol/server-filesystem", "D:\\\\tmp"]}\n  }\n}'}
          />
          <div className="settings-mcp__import-row">
            <label className="settings-mcp__field">
              写入
              <select value={target} onChange={(e) => setTarget(e.target.value as Target)}>
                <option value="user">用户级 ~/.himate/mcp.json</option>
                <option value="project">项目级 .himate/mcp.json</option>
              </select>
            </label>
            <label className="settings-mcp__check">
              <input type="checkbox" checked={overwrite} onChange={(e) => setOverwrite(e.target.checked)} />
              覆盖同名
            </label>
            <div className="settings-mcp__actions">
              <button type="button" className="settings-btn" disabled={importing} onClick={() => void runImport(true)}>
                {importing ? '处理中…' : '预览'}
              </button>
              <button
                type="button"
                className="settings-btn settings-btn--primary"
                disabled={importing}
                onClick={() => void runImport(false)}
              >
                导入
              </button>
            </div>
          </div>
          <p className="settings-hint">
            支持 http / sse / stdio 三类条目（带 command 的自动按本地程序识别）。
          </p>
          {preview && <ImportPreview preview={preview} />}
        </div>
      )}

      {loadError && (
        <p className="settings-error">
          {loadError}
          <button type="button" className="settings-btn" onClick={() => void load()}>重试</button>
        </p>
      )}
      {error && <p className="settings-error">{error}</p>}
      {msg && <p className="settings-ok">{msg}</p>}

      <ul className="settings-skill__list">
        {(data?.servers || []).map((s) => {
          const source = sourceTarget(s, data)
          const isExpanded = !!expanded[s.name]
          return (
            <li key={s.name} className={`settings-skill__item ${s.connected ? '' : 'settings-skill__item--off'} ${isExpanded ? 'settings-mcp__item--open' : ''}`}>
              <div
                className="settings-skill__main settings-mcp__card-toggle"
                role="button"
                tabIndex={0}
                aria-expanded={isExpanded}
                data-tip={isExpanded ? '点击收起工具清单' : '点击展开工具清单'}
                onClick={() => setExpanded((prev) => ({ ...prev, [s.name]: !prev[s.name] }))}
                onKeyDown={(e) => {
                  if (e.key === 'Enter' || e.key === ' ') {
                    e.preventDefault()
                    setExpanded((prev) => ({ ...prev, [s.name]: !prev[s.name] }))
                  }
                }}
              >
                <div className="settings-skill__head">
                  <span className={`settings-mcp__chevron ${isExpanded ? 'settings-mcp__chevron--open' : ''}`} aria-hidden><Icon.ChevronRight /></span>
                  <span className="settings-skill__name">{s.name}</span>
                  <span className="settings-skill__source">{kindLabel(s)}</span>
                  <span
                    className={`settings-mcp__state settings-mcp__state--${serverState(s)}`}
                    data-tip={s.error || undefined}
                  >
                    <span className="settings-mcp__dot" />
                    {stateLabel(s)}
                  </span>
                  {source && <span className="settings-skill__source">{source === 'user' ? '用户级' : '项目级'}</span>}
                  {/* 命令/地址并入名称行（2026-12-19 用户反馈卡片内容可放一行）：单行省略，title 带全文 */}
                  <span className="settings-memory__path settings-mcp__cmd" title={s.command || s.url}>{s.command || s.url}</span>
                </div>
                {s.enabled && !s.connected && s.error && (
                  <p className="settings-mcp__error-line" title={s.error}>连接失败：{s.error}</p>
                )}
                {isExpanded && !!s.tools.length && (
                  <div className="settings-mcp__tools">
                    {s.tools.map((t) => (
                      <span key={t} className="settings-mcp__tool-chip">{t}</span>
                    ))}
                  </div>
                )}
              </div>
              <div className="settings-mcp__server-actions">
                <button
                  type="button"
                  role="switch"
                  aria-checked={s.enabled}
                  aria-label={`${s.name} 启用开关`}
                  className={`settings-switch ${s.enabled ? 'settings-switch--on' : ''}`}
                  disabled={!source || importing || busy || saving || toggling !== null}
                  data-tip={source ? '启用/禁用后立即重载并显示是否可用' : '来源为 application.yml，请在配置文件中启停'}
                  onClick={() => void toggle(s)}
                >
                  <span className="settings-switch__track">
                    <span className="settings-switch__thumb" />
                  </span>
                  <span className="settings-switch__label">
                    {toggling === s.name ? '…' : s.enabled ? '启用' : '禁用'}
                  </span>
                </button>
                <button
                  type="button"
                  className="settings-btn"
                  disabled={!source || importing || busy || saving}
                  data-tip={source ? '打开表单修改这个服务' : '来源为 application.yml，请手动编辑'}
                  onClick={() => void startEdit(s)}
                >
                  编辑
                </button>
                <button
                  type="button"
                  className={`settings-btn settings-btn--danger ${confirmDelete === s.name ? 'settings-btn--danger-armed' : ''}`}
                  disabled={!source || importing || busy || saving}
                  data-tip={source
                    ? (confirmDelete === s.name ? '再点一次确认删除，3 秒后自动取消' : '从来源配置中删除（点两次确认）')
                    : '来源为 application.yml，请手动删除'}
                  onClick={() => void remove(s)}
                >
                  {confirmDelete === s.name ? '确认删除？' : '删除'}
                </button>
              </div>
            </li>
          )
        })}
        {data && !data.total && !loadError && (
          <li className="settings-mcp__empty">
            <strong>还没有添加 MCP 服务</strong>
            <p className="settings-hint">
              它能让 AI 获得额外能力，例如联网搜索、读取文件、访问数据库。填一个名称和服务地址即可开始。
            </p>
            <button type="button" className="settings-btn settings-btn--primary" onClick={openAdd}>
              添加第一个服务
            </button>
          </li>
        )}
      </ul>

      {data && (
        <details className="settings-mcp__config">
          <summary>配置文件位置</summary>
          <p className="settings-memory__path">用户级：{data.configPaths?.user}</p>
          <p className="settings-memory__path">项目级：{data.configPaths?.project}</p>
        </details>
      )}
    </div>
  )
}

type ServerState = 'off' | 'ok' | 'warn' | 'err'

/** 状态指示：可用（已连接且有工具）/ 警告（已连接无工具）/ 不可用（启用但连接失败）/ 已禁用。 */
function serverState(server: McpServer): ServerState {
  if (!server.enabled) return 'off'
  if (!server.connected) return 'err'
  return server.toolCount > 0 ? 'ok' : 'warn'
}

function stateLabel(server: McpServer): string {
  if (!server.enabled) return '已禁用'
  if (!server.connected) return '不可用'
  return server.toolCount > 0 ? `可用 · ${server.toolCount} 工具` : '已连接 · 0 工具'
}

function kindLabel(server: McpServer): string {
  if (server.type === 'stdio') return '本地程序'
  return server.type === 'sse' ? '在线服务 · SSE' : '在线服务'
}

/** 依据 source 路径判断 server 来自哪一级配置；无法判断（如 application.yml）返回 null。 */
function sourceTarget(server: McpServer, data: McpOverview | null): Target | null {
  if (!server.source || !data?.configPaths) return null
  if (server.source === data.configPaths.project) return 'project'
  if (server.source === data.configPaths.user) return 'user'
  return null
}

function emptyForm(): ServerForm {
  return {
    name: '',
    kind: 'remote',
    remoteType: 'http',
    url: '',
    protocolVersion: '',
    command: '',
    argsText: '',
    headers: [],
    env: [],
    target: 'user',
    enabled: true,
  }
}

/** 原始 JSON 的 map 字段 → 表单行。 */
function rowsFrom(value: unknown): KeyValueRow[] {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return []
  return Object.entries(value as Record<string, unknown>).map(([key, v]) => ({
    key,
    value: v == null ? '' : String(v),
  }))
}

/** 表单行 → 原始 JSON 的 map 字段（忽略空 key，值做 trim）。 */
function rowsToObject(rows: KeyValueRow[]): Record<string, string> {
  const out: Record<string, string> = {}
  for (const row of rows) {
    const key = row.key.trim()
    if (!key) continue
    out[key] = row.value.trim()
  }
  return out
}

interface KeyValueRowsProps {
  label: string
  hint?: string
  rows: KeyValueRow[]
  keyPlaceholder: string
  valuePlaceholder: string
  addLabel: string
  onChange: (rows: KeyValueRow[]) => void
}

/** 请求头 / 环境变量的可增删行编辑器。 */
function KeyValueRows({ label, hint, rows, keyPlaceholder, valuePlaceholder, addLabel, onChange }: KeyValueRowsProps) {
  return (
    <div className="settings-mcp__kv">
      <div className="settings-mcp__kv-head">
        <span>{label}</span>
        <button type="button" className="settings-link" onClick={() => onChange([...rows, { key: '', value: '' }])}>
          {addLabel}
        </button>
      </div>
      {hint && <p className="settings-hint">{hint}</p>}
      {rows.map((row, index) => (
        <div className="settings-mcp__kv-row" key={index}>
          <input
            value={row.key}
            placeholder={keyPlaceholder}
            spellCheck={false}
            autoComplete="off"
            onChange={(e) => onChange(rows.map((r, i) => (i === index ? { ...r, key: e.target.value } : r)))}
          />
          <input
            value={row.value}
            placeholder={valuePlaceholder}
            spellCheck={false}
            autoComplete="off"
            onChange={(e) => onChange(rows.map((r, i) => (i === index ? { ...r, value: e.target.value } : r)))}
          />
          <button
            type="button"
            className="settings-mcp__kv-remove"
            aria-label="删除这一行"
            onClick={() => onChange(rows.filter((_, i) => i !== index))}
          >
            ×
          </button>
        </div>
      ))}
    </div>
  )
}

function ImportPreview({ preview }: { preview: McpImportResult }) {
  const entries = preview.entries || []
  const label: Record<McpImportEntry['action'], string> = {
    add: '新增',
    replace: '替换',
    skip: '跳过',
  }
  return (
    <div className="settings-mcp__preview">
      <p className="settings-memory__meta">
        {preview.dryRun ? '预览（未写入）' : '导入结果'}：新增 {preview.addCount ?? 0} · 替换{' '}
        {preview.replaceCount ?? 0} · 跳过 {preview.skipCount ?? 0}
        {preview.configPath ? ` → ${preview.configPath}` : ''}
      </p>
      {!!(preview.warnings || []).length && (
        <ul className="settings-mcp__warnings">
          {(preview.warnings || []).map((w) => (
            <li key={w}>{w}</li>
          ))}
        </ul>
      )}
      <ul className="settings-mcp__entries">
        {entries.map((e) => (
          <li key={e.name} className={`settings-mcp__entry ${e.action === 'skip' ? 'settings-mcp__entry--skip' : ''}`}>
            <span className={`settings-mcp__badge ${e.action === 'skip' ? '' : 'settings-mcp__badge--on'}`}>
              {label[e.action]}
            </span>
            <span className="settings-mcp__entry-name">{e.name}</span>
            {e.type && <span className="settings-skill__source">{e.type}</span>}
            <span className="settings-mcp__entry-reason">{e.reason}</span>
          </li>
        ))}
        {!entries.length && <li className="settings-hint">没有可导入的条目。</li>}
      </ul>
    </div>
  )
}
