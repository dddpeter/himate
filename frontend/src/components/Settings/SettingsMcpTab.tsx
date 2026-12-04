import { useCallback, useEffect, useState } from 'react'
import { fetchMcp, reloadMcp } from '../../api/client'
import type { McpOverview } from '../../types'

/**
 * MCP Tab（PLAN-V3 R3）：展示 mcp.json 中的 server、连接状态与工具清单，支持热重载。
 *
 * <p>重载后已缓存的 assistant 也会用上新工具（后端 DelegatingMcpToolProvider 动态委托），
 * 所以这里只需要触发重载并回读服务端状态。
 */
export default function SettingsMcpTab() {
  const [data, setData] = useState<McpOverview | null>(null)
  const [loadError, setLoadError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const [msg, setMsg] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)

  const load = useCallback(async () => {
    const d = await fetchMcp()
    if (!d) {
      setLoadError('加载失败：无法连接后端服务')
      return
    }
    setLoadError(null)
    setData(d)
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

  return (
    <div className="settings-tab settings-skill">
      <div className="settings-skill__bar">
        <span className="settings-memory__meta">
          {data === null ? '加载中…' : `共 ${data.total} 个 server · 已连接 ${data.connected} 个`}
        </span>
        <button type="button" className="settings-btn" disabled={busy} onClick={() => void reload()}>
          {busy ? '重载中…' : '重新加载'}
        </button>
      </div>
      <p className="settings-hint">
        来源：用户级 <code>~/.himate/mcp.json</code> + 项目级 <code>.himate/mcp.json</code> + 旧版 yml（同名后者覆盖）。
        改完文件点「重新加载」即可生效，无需重启。
      </p>

      {loadError && (
        <p className="settings-error">
          {loadError}
          <button type="button" className="settings-btn" onClick={() => void load()}>重试</button>
        </p>
      )}
      {error && <p className="settings-error">{error}</p>}
      {msg && <p className="settings-ok">{msg}</p>}

      <ul className="settings-skill__list">
        {(data?.servers || []).map((s) => (
          <li key={s.name} className={`settings-skill__item ${s.connected ? '' : 'settings-skill__item--off'}`}>
            <div className="settings-skill__main">
              <div className="settings-skill__head">
                <span className="settings-skill__name">{s.name}</span>
                <span className={`settings-mcp__badge ${s.connected ? 'settings-mcp__badge--on' : ''}`}>
                  {!s.enabled ? '已禁用' : s.connected ? `已连接 · ${s.toolCount} 工具` : '未连接'}
                </span>
              </div>
              <p className="settings-memory__path">{s.url}</p>
              {s.error && <p className="settings-error">{s.error}</p>}
              {!!s.tools.length && (
                <p className="settings-skill__desc">{s.tools.slice(0, 8).join('、')}{s.tools.length > 8 ? ' …' : ''}</p>
              )}
            </div>
          </li>
        ))}
        {data && !data.total && !loadError && (
          <li className="settings-hint">
            未配置 MCP server。在 <code>~/.himate/mcp.json</code> 写入 {'{"mcpServers": {...}}'} 后点「重新加载」。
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