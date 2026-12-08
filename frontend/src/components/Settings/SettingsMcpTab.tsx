import { useCallback, useEffect, useRef, useState } from 'react'
import { deleteMcpServer, fetchMcp, fetchMcpServerRaw, importMcpServers, reloadMcp, setMcpEnabled } from '../../api/client'
import type { McpImportEntry, McpImportResult, McpOverview, McpServer } from '../../types'

/**
 * MCP Tab（PLAN-V3 R3）：展示 mcp.json 中的 server、连接状态与工具清单。
 *
 * <p>支持四类写操作：
 * <ul>
 *   <li>重新加载：重读三级配置并重建客户端；</li>
 *   <li>粘贴导入：解析 Claude Desktop 风格片段 → 预览 add/replace/skip → 批量写入用户级/项目级
 *       mcp.json（支持 http / sse / stdio 三类条目，带 command 的自动按 stdio 识别）；</li>
 *   <li>编辑：取回该 server 的原始 JSON 预填导入面板（完整保留 args/env/headers），
 *       改完走同一导入管线按「覆盖同名」替换；</li>
 *   <li>删除：按 server 的配置来源（user/project）移除条目。</li>
 * </ul>
 * 重载后已缓存的 assistant 也会用上新工具（后端 DelegatingMcpToolProvider 动态委托）。
 */
export default function SettingsMcpTab() {
  const [data, setData] = useState<McpOverview | null>(null)
  const [loadError, setLoadError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const [toggling, setToggling] = useState<string | null>(null)
  const [msg, setMsg] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)

  const [importOpen, setImportOpen] = useState(false)
  const [importText, setImportText] = useState('')
  const [target, setTarget] = useState<'user' | 'project'>('user')
  const [overwrite, setOverwrite] = useState(false)
  const [importing, setImporting] = useState(false)
  const [preview, setPreview] = useState<McpImportResult | null>(null)
  const [editing, setEditing] = useState<string | null>(null)
  /** 工具清单展开态（按 server 名）：默认收起，点卡片头部切换，展开后限高滚动 */
  const [expanded, setExpanded] = useState<Record<string, boolean>>({})
  const importRef = useRef<HTMLTextAreaElement | null>(null)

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
    setMsg(r.message || '已重载')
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
    setEditing(null)
    setImportOpen(false)
  }

  /**
   * 编辑 server：取回目标配置文件里的原始 JSON 预填导入面板（完整保留 args/env/headers），
   * 用户改完点「导入」按覆盖同名替换，走同一校验/预览/写入管线。
   */
  const startEdit = async (server: McpServer) => {
    const source = sourceTarget(server, data)
    if (!source || importing) {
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
    const wrapped = { mcpServers: { [server.name]: r.config } }
    setImportText(JSON.stringify(wrapped, null, 2))
    setTarget(source)
    setOverwrite(true)
    setEditing(server.name)
    setPreview(null)
    setImportOpen(true)
    setTimeout(() => importRef.current?.focus(), 0)
  }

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

  const remove = async (server: McpServer) => {
    const source = sourceTarget(server, data)
    if (!source) {
      setError(`无法确定「${server.name}」的来源（可能来自 application.yml），请在配置文件中手动删除`)
      return
    }
    if (!window.confirm(`从${source === 'user' ? '用户级' : '项目级'}配置删除 server「${server.name}」？`)) {
      return
    }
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
          {data === null ? '加载中…' : `共 ${data.total} 个 server · 已连接 ${data.connected} 个`}
        </span>
        <div className="settings-mcp__actions">
          <button
            type="button"
            className="settings-btn"
            disabled={busy || importing}
            onClick={() => {
              setImportOpen((v) => !v)
              setPreview(null)
              setEditing(null)
              setTimeout(() => importRef.current?.focus(), 0)
            }}
          >
            {importOpen ? '收起导入' : '粘贴导入'}
          </button>
          <button type="button" className="settings-btn" disabled={busy || importing} onClick={() => void reload()}>
            {busy ? '重载中…' : '重新加载'}
          </button>
        </div>
      </div>
      <p className="settings-hint">
        来源：用户级 <code>~/.himate/mcp.json</code> + 项目级 <code>.himate/mcp.json</code> + 旧版 yml（同名后者覆盖）。
        改完文件点「重新加载」即可生效，无需重启。
      </p>

      {importOpen && (
        <div className="settings-mcp__import">
          {editing && (
            <p className="settings-ok">
              正在编辑「{editing}」：已预填当前完整配置（含 args/env），改完点「导入」覆盖同名替换。
            </p>
          )}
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
            placeholder={'粘贴 mcpServers 片段（支持 http / sse / stdio），可一次多个：\n{\n  "mcpServers": {\n    "weather": {"url": "http://localhost:3002/mcp"},\n    "files": {"command": "npx", "args": ["-y", "@modelcontextprotocol/server-filesystem", "D:\\\\tmp"],\n              "env": {"SOME_VAR": "x"}}\n  }\n}'}
          />
          <div className="settings-mcp__import-row">
            <label className="settings-mcp__field">
              写入
              <select value={target} onChange={(e) => setTarget(e.target.value as 'user' | 'project')}>
                <option value="user">用户级 ~/.himate/mcp.json</option>
                <option value="project">项目级 .himate/mcp.json</option>
              </select>
            </label>
            <label className="settings-mcp__check">
              <input type="checkbox" checked={overwrite} onChange={(e) => setOverwrite(e.target.checked)} />
              覆盖同名
            </label>
            <div className="settings-mcp__actions">
              <button
                type="button"
                className="settings-btn"
                disabled={importing}
                onClick={() => void runImport(true)}
              >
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
            支持 <code>mcpServers</code> / 裸 name→server 映射 / 单个 server 对象；http / sse /
            stdio 三类条目均可导入（带 command 的自动按 stdio 识别，本地子进程自动继承用户环境）。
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
                title={isExpanded ? '点击收起工具清单' : '点击展开工具清单'}
                onClick={() => setExpanded((prev) => ({ ...prev, [s.name]: !prev[s.name] }))}
                onKeyDown={(e) => {
                  if (e.key === 'Enter' || e.key === ' ') {
                    e.preventDefault()
                    setExpanded((prev) => ({ ...prev, [s.name]: !prev[s.name] }))
                  }
                }}
              >
                <div className="settings-skill__head">
                  <span className={`settings-mcp__chevron ${isExpanded ? 'settings-mcp__chevron--open' : ''}`}>▸</span>
                  <span className="settings-skill__name">{s.name}</span>
                  <span className="settings-skill__source">{s.type === 'stdio' ? 'stdio 本地' : s.type.toUpperCase()}</span>
                  <span className={`settings-mcp__state settings-mcp__state--${serverState(s)}`}>
                    <span className="settings-mcp__dot" />
                    {stateLabel(s)}
                  </span>
                  {s.error && (
                    <span
                      className="settings-mcp__err-dot"
                      title={s.error}
                      aria-label={`${s.name} 连接失败详情`}
                    />
                  )}
                  {source && <span className="settings-skill__source">{source === 'user' ? '用户级' : '项目级'}</span>}
                </div>
                <p className="settings-memory__path">{s.command || s.url}</p>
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
                  disabled={!source || importing || busy || toggling !== null}
                  title={source ? '启用/禁用后立即重载并显示是否可用' : '来源为 application.yml，请在配置文件中启停'}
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
                  disabled={!source || importing || busy}
                  title={source ? '取回当前配置到导入面板编辑' : '来源为 application.yml，请手动编辑'}
                  onClick={() => void startEdit(s)}
                >
                  编辑
                </button>
                <button
                  type="button"
                  className="settings-btn settings-btn--danger"
                  disabled={!source || importing || busy}
                  title={source ? '从来源配置中删除' : '来源为 application.yml，请手动删除'}
                  onClick={() => void remove(s)}
                >
                  删除
                </button>
              </div>
            </li>
          )
        })}
        {data && !data.total && !loadError && (
          <li className="settings-hint">
            未配置 MCP server。点「粘贴导入」添加，或在 <code>~/.himate/mcp.json</code> 写入 {'{"mcpServers": {...}}'} 后点「重新加载」。
          </li>
        )}
      </ul>

      {data && (
        <p className="settings-memory__path">
          用户级：{data.configPaths?.user} · 项目级：{data.configPaths?.project}
        </p>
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

/** 依据 source 路径判断 server 来自哪一级配置；无法判断（如 application.yml）返回 null。 */
function sourceTarget(server: McpServer, data: McpOverview | null): 'user' | 'project' | null {
  if (!server.source || !data?.configPaths) return null
  if (server.source === data.configPaths.project) return 'project'
  if (server.source === data.configPaths.user) return 'user'
  return null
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