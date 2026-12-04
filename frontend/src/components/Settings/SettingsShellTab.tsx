import { useCallback, useEffect, useRef, useState } from 'react'
import { fetchShellHistory, fetchShellStatus, setShellMode, settleShellConfirm } from '../../api/client'
import type { ShellHistoryItem, ShellStatus } from '../../types'

const MODE_LABEL: Record<string, string> = {
  off: '关闭',
  confirm: '需确认',
  auto: '自动',
}

/**
 * 本地工具 Tab（PLAN-V3 R5）：总闸状态、运行模式切换、待确认命令回执、执行历史。
 *
 * <p>confirm 模式下工具线程会阻塞等待回执（后端最长 120s），这里定时轮询待确认列表，
 * 放行/拒绝后立刻回读，避免模型那边超时。
 */
export default function SettingsShellTab() {
  const [status, setStatus] = useState<ShellStatus | null>(null)
  const [history, setHistory] = useState<ShellHistoryItem[]>([])
  const [loadError, setLoadError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const [msg, setMsg] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const timer = useRef<ReturnType<typeof setInterval> | null>(null)

  const load = useCallback(async () => {
    const s = await fetchShellStatus()
    if (!s) {
      setLoadError('加载失败：无法连接后端服务')
      return
    }
    setLoadError(null)
    setStatus(s)
  }, [])

  const loadHistory = useCallback(async () => {
    setHistory(await fetchShellHistory(20))
  }, [])

  useEffect(() => {
    void load()
    void loadHistory()
  }, [load, loadHistory])

  // confirm 模式下轮询待确认项（工具侧正在等待回执）
  useEffect(() => {
    if (status?.allowed && status.mode === 'confirm') {
      timer.current = setInterval(() => void load(), 2000)
    }
    return () => {
      if (timer.current) {
        clearInterval(timer.current)
        timer.current = null
      }
    }
  }, [status?.allowed, status?.mode, load])

  const changeMode = async (mode: string) => {
    if (busy) return
    setBusy(true)
    setError(null)
    setMsg(null)
    const r = await setShellMode(mode)
    setBusy(false)
    if (!r.ok) {
      setError(r.error || '切换失败')
      return
    }
    setMsg(r.message || '已切换')
    await load()
  }

  const settle = async (id: string, approve: boolean) => {
    setError(null)
    const r = await settleShellConfirm(id, approve)
    if (!r.ok) {
      setError(r.error || '回执失败')
    } else if (!approve) {
      setMsg('已拒绝该命令')
    }
    await load()
    if (approve) void loadHistory()
  }

  return (
    <div className="settings-tab settings-skill">
      <div className="settings-skill__bar">
        <span className="settings-memory__meta">
          {status === null
            ? '加载中…'
            : status.allowed
              ? `模式：${MODE_LABEL[status.mode] || status.mode}`
              : '总闸未开启'}
        </span>
        <button type="button" className="settings-btn" onClick={() => { void load(); void loadHistory() }}>
          刷新
        </button>
      </div>

      <p className="settings-hint">
        三层安全门：总闸 <code>agent.shell.allowed</code>（关闭时模型完全看不到该工具）→
        运行模式（关闭 / 需确认 / 自动）→ 危险命令黑名单。工作目录固定为{' '}
        <code>{status?.cwd || '—'}</code>，超时 {status?.maxTimeoutSeconds ?? '—'}s 强杀，输出各截断{' '}
        {status?.maxOutputBytes ?? '—'} 字节。
      </p>

      {loadError && (
        <p className="settings-error">
          {loadError}
          <button type="button" className="settings-btn" onClick={() => void load()}>重试</button>
        </p>
      )}

      {status && !status.allowed && (
        <p className="settings-hint">
          总闸未开启：在配置里设置 <code>agent.shell.allowed=true</code> 并重启后端后，此页可切换运行模式。
        </p>
      )}

      {status?.allowed && (
        <div className="settings-shell__modes">
          {status.modes.map((m) => (
            <button
              key={m}
              type="button"
              className={`settings-btn ${status.mode === m ? 'settings-btn--primary' : ''}`}
              disabled={busy || status.mode === m}
              onClick={() => void changeMode(m)}
            >
              {MODE_LABEL[m] || m}
            </button>
          ))}
        </div>
      )}

      {error && <p className="settings-error">{error}</p>}
      {msg && <p className="settings-ok">{msg}</p>}

      {!!status?.pending.length && (
        <>
          <span className="settings-memory__title">待确认命令（{status.pending.length}）</span>
          <ul className="settings-skill__list">
            {status.pending.map((p) => (
              <li key={p.id} className="settings-skill__item">
                <div className="settings-skill__main">
                  <code className="settings-shell__cmd">{p.command}</code>
                  <span className="settings-memory__meta">
                    等待中 · {new Date(p.createdAt).toLocaleTimeString()}
                  </span>
                </div>
                <div className="settings-shell__actions">
                  <button type="button" className="settings-btn settings-btn--primary" onClick={() => void settle(p.id, true)}>
                    允许
                  </button>
                  <button type="button" className="settings-btn settings-btn--danger" onClick={() => void settle(p.id, false)}>
                    拒绝
                  </button>
                </div>
              </li>
            ))}
          </ul>
        </>
      )}

      <span className="settings-memory__title">执行历史</span>
      <ul className="settings-skill__list">
        {history.map((h) => (
          <li key={h.id} className="settings-skill__item">
            <div className="settings-skill__main">
              <div className="settings-skill__head">
                <code className="settings-shell__cmd">{h.command}</code>
                <span className={`settings-mcp__badge ${h.exitCode === 0 ? 'settings-mcp__badge--on' : ''}`}>
                  exit {h.exitCode} · {h.mode} · {h.durationMs}ms{h.truncated ? ' · 截断' : ''}
                </span>
              </div>
              {h.summary && <p className="settings-skill__desc">{h.summary}</p>}
            </div>
          </li>
        ))}
        {!history.length && <li className="settings-hint">暂无执行记录。</li>}
      </ul>
    </div>
  )
}