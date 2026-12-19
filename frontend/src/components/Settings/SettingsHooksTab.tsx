import { useCallback, useEffect, useState } from 'react'
import { fetchHooksStatus, reloadHooks, testHook } from '../../api/client'
import type { HooksStatus, HooksTestResult } from '../../types'
import './SettingsHooksTab.scss'

const EVENTS = ['SessionStart', 'UserPromptSubmit', 'PreToolUse', 'PostToolUse', 'Stop'] as const

/**
 * Hooks 策略闸 Tab（PLAN-HOOKS，最小可用）：状态回读、热重载、单事件干跑。
 * 配置文件本身在磁盘维护（用户级 ~/.himate/hooks.json + 项目级 .himate/hooks.json），
 * 此处只读展示——改文件后点「热重载」免重启生效。
 */
export default function SettingsHooksTab() {
  const [status, setStatus] = useState<HooksStatus | null>(null)
  const [loadError, setLoadError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const [msg, setMsg] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [testEvent, setTestEvent] = useState<string>('PreToolUse')
  const [testSubject, setTestSubject] = useState('executeCommand')
  const [testInput, setTestInput] = useState('{"command":"ls /tmp"}')
  const [testPrompt, setTestPrompt] = useState('')
  const [testResult, setTestResult] = useState<HooksTestResult | null>(null)

  const load = useCallback(async () => {
    const s = await fetchHooksStatus()
    if (!s) {
      setLoadError('加载失败：无法连接后端服务')
      return
    }
    setLoadError(null)
    setStatus(s)
  }, [])

  useEffect(() => {
    void load()
  }, [load])

  const reload = async () => {
    if (busy) return
    setBusy(true)
    const r = await reloadHooks()
    setBusy(false)
    if (r.ok) {
      setMsg(r.message || '已重载')
      setError(null)
    } else {
      setError(r.error || '重载失败')
      setMsg(null)
    }
    await load()
  }

  const runTest = async () => {
    if (busy) return
    const needsSubject = testEvent === 'PreToolUse' || testEvent === 'PostToolUse'
    if (needsSubject && !testSubject.trim()) {
      setError('PreToolUse / PostToolUse 需要工具名（subject）')
      setMsg(null)
      return
    }
    let input: unknown
    if (needsSubject && testInput.trim()) {
      try {
        input = JSON.parse(testInput)
      } catch {
        setError('工具入参不是合法 JSON')
        setMsg(null)
        return
      }
    }
    setBusy(true)
    const r = await testHook({
      event: testEvent,
      subject: needsSubject ? testSubject.trim() : undefined,
      input,
      prompt: testEvent === 'UserPromptSubmit' && testPrompt.trim() ? testPrompt : undefined,
    })
    setBusy(false)
    setTestResult(r)
    setMsg(null)
    setError(null)
  }

  return (
    <div className="settings-tab settings-skill">
      <div className="settings-skill__bar">
        <span className="settings-memory__meta">
          {status === null
            ? '加载中…'
            : `${status.hookCount} 条 hook · ${status.eventCount} 个事件 · 配置在磁盘文件维护（此处只读）`}
        </span>
        <div className="settings-shell__actions">
          <button type="button" className="settings-btn" onClick={() => void load()}>刷新</button>
          <button type="button" className="settings-btn settings-btn--primary" disabled={busy} onClick={() => void reload()}>
            热重载
          </button>
        </div>
      </div>

      {loadError && (
        <p className="settings-error">
          {loadError}
          <button type="button" className="settings-btn" onClick={() => void load()}>重试</button>
        </p>
      )}
      {status?.lastError && <p className="settings-error">配置加载告警：{status.lastError}</p>}

      {status && (
        <div className="settings-memory__card">
          <div className="settings-memory__head">
            <span className="settings-memory__title">配置文件（Claude Code hooks.json 兼容）</span>
            <span className="settings-memory__meta">两级合并加载 · 改文件后热重载免重启</span>
          </div>
          <ul className="settings-skill__list">
            <li className="settings-skill__item">
              <div className="settings-skill__head">
                <code className="settings-shell__cmd">{status.configPaths[0]}</code>
                <span className={`settings-mcp__badge ${status.userConfig ? 'settings-mcp__badge--on' : ''}`}>
                  用户级{status.userConfig ? ' · 已加载' : ' · 不存在'}
                </span>
              </div>
            </li>
            <li className="settings-skill__item">
              <div className="settings-skill__head">
                <code className="settings-shell__cmd">{status.configPaths[1]}</code>
                <span className={`settings-mcp__badge ${status.projectConfig ? 'settings-mcp__badge--on' : ''}`}>
                  项目级{status.projectConfig ? ' · 已加载' : ' · 不存在'}
                </span>
              </div>
            </li>
          </ul>
          {status.userConfig && <pre className="settings-hooks__raw">{status.userConfig}</pre>}
          {status.projectConfig && <pre className="settings-hooks__raw">{status.projectConfig}</pre>}
          <details className="settings-a2a__notes">
            <summary>事件与决策规则</summary>
            <p className="settings-hint">
              5 个事件：SessionStart（会话首回合注入上下文）/ UserPromptSubmit（消息门禁与注入）/
              PreToolUse（工具调用前拦截：deny 拒绝、ask 弹确认卡）/ PostToolUse（调用后审计，deny 不生效）/
              Stop（回合结束通知，notify-only）。命令经 stdin 收官方 payload，exit 2 = deny，
              stdout JSON 的 permissionDecision = allow/deny/ask，additionalContext 注入对话上下文；
              多 hook 串行执行，决策按 deny &gt; ask &gt; allow 合并。
            </p>
            <p className="settings-hint">
              rank：deny 拦截 / ask 人工确认 / allow 放行 / none 无决策；Stop 的 continue:false 目前仅记录不改变收尾（notify-only）。
            </p>
          </details>
        </div>
      )}

      <div className="settings-memory__card">
        <div className="settings-memory__head">
          <span className="settings-memory__title">单事件干跑</span>
          <span className="settings-memory__meta">真实执行命中的 hook 命令（合成 payload，session=hook-test）</span>
        </div>
        <div className="settings-shell__modes">
          {EVENTS.map((e) => (
            <button
              key={e}
              type="button"
              className={`settings-btn ${testEvent === e ? 'settings-btn--primary' : ''}`}
              disabled={busy}
              onClick={() => setTestEvent(e)}
            >
              {e}
            </button>
          ))}
        </div>
        {(testEvent === 'PreToolUse' || testEvent === 'PostToolUse') && (
          <div className="settings-shell__dir-input">
            <label className="settings-field">
              <span>工具名</span>
              <input
                placeholder="如 executeCommand"
                value={testSubject}
                onChange={(e) => setTestSubject(e.target.value)}
              />
            </label>
            <label className="settings-field">
              <span>工具入参（JSON）</span>
              <input
                placeholder='如 {"command":"ls /tmp"}'
                value={testInput}
                onChange={(e) => setTestInput(e.target.value)}
              />
            </label>
          </div>
        )}
        {testEvent === 'UserPromptSubmit' && (
          <div className="settings-shell__dir-input">
            <label className="settings-field">
              <span>模拟用户消息</span>
              <input
                placeholder="如：帮我把这个文件改名"
                value={testPrompt}
                onChange={(e) => setTestPrompt(e.target.value)}
              />
            </label>
          </div>
        )}
        <button type="button" className="settings-btn settings-btn--primary" disabled={busy} onClick={() => void runTest()}>
          执行干跑
        </button>
        {testResult && (
          <div className="settings-skill__item">
            <div className="settings-skill__head">
              <span className={`settings-mcp__badge ${testResult.ok ? 'settings-mcp__badge--on' : ''}`}>
                {testResult.ok ? testResult.rank || 'none' : '失败'}
              </span>
              <span className="settings-memory__meta">
                {testResult.event}
                {testResult.subject ? ` · ${testResult.subject}` : ''}
                {typeof testResult.durationMs === 'number' ? ` · ${testResult.durationMs}ms` : ''}
                {testResult.continueFalse ? ' · continue:false' : ''}
              </span>
            </div>
            {testResult.error && <p className="settings-error">{testResult.error}</p>}
            {testResult.reason && <p className="settings-skill__desc">原因：{testResult.reason}</p>}
            {testResult.additionalContext && (
              <p className="settings-skill__desc">注入上下文：{testResult.additionalContext}</p>
            )}
          </div>
        )}
      </div>

      {error && <p className="settings-error">{error}</p>}
      {msg && <p className="settings-ok">{msg}</p>}
    </div>
  )
}
