import { useCallback, useEffect, useRef, useState } from 'react'
import {
  clearShellHistory,
  fetchShellHistory,
  fetchShellStatus,
  fetchTerminalStatus,
  setShellChoice,
  setShellDirs,
  setShellEnabled,
  setShellMode,
  setShellSafeCommands,
  setTerminalEnabled,
  settleShellConfirm,
} from '../../api/client'
import type { ShellHistoryItem, ShellStatus } from '../../types'

const PREVIEW_COUNT = 3
const HISTORY_FETCH = 50

const MODE_LABEL: Record<string, string> = {
  off: '关闭',
  confirm: '需确认',
  auto: '自动',
}

const SHELL_LABEL: Record<string, string> = {
  auto: '自动探测',
  bash: 'bash',
  powershell: 'PowerShell',
  cmd: 'cmd',
}

/**
 * 本地工具 Tab（PLAN-V3 R5）：总闸开关、允许目录管理、运行模式切换、待确认命令回执、执行历史。
 *
 * <p>总闸与允许目录都存后端 SQLite，保存后下一轮对话即时生效（工具每次调用取当前值）。
 * confirm 模式下工具线程会阻塞等待回执（后端最长 120s），这里定时轮询待确认列表。
 */
export default function SettingsShellTab() {
  const [status, setStatus] = useState<ShellStatus | null>(null)
  const [history, setHistory] = useState<ShellHistoryItem[]>([])
  /** 默认只展示最近 PREVIEW_COUNT 条，避免历史一多把面板撑爆 */
  const [historyExpanded, setHistoryExpanded] = useState(false)
  const [loadError, setLoadError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const [msg, setMsg] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  // 内嵌终端总闸（2026-12-08 拍板改默认开）：独立于本地命令总闸，同存后端 SQLite
  const [terminalEnabled, setTerminalEnabledState] = useState<boolean | null>(null)

  // 允许目录的编辑态（baseline = 服务端已保存，draft = 编辑中）。
  // ref 镜像供 load() 判断「草稿是否有未保存改动」——confirm 模式下 2s 轮询会反复走 load()，
  // 若无条件 setDirDraft(服务端值)，用户刚点「添加」的条目会在 2s 内被冲掉（草稿须脏保护）
  const [dirBaseline, setDirBaseline] = useState<string[]>([])
  const [dirDraft, setDirDraftState] = useState<string[]>([])
  const dirBaselineRef = useRef<string[]>([])
  const dirDraftRef = useRef<string[]>([])
  const [dirInput, setDirInput] = useState('')
  // 安全命令白名单编辑态（同允许目录：baseline/draft + ref 镜像脏保护，防 2s 轮询冲掉草稿）
  const [safeBaseline, setSafeBaseline] = useState<string[]>([])
  const [safeDraft, setSafeDraftState] = useState<string[]>([])
  const safeBaselineRef = useRef<string[]>([])
  const safeDraftRef = useRef<string[]>([])
  const [safeInput, setSafeInput] = useState('')
  // 自定义 shell 路径的输入态（与关键字选择互不干扰：填写后点「使用该路径」）
  const [shellPath, setShellPath] = useState('')
  const timer = useRef<ReturnType<typeof setInterval> | null>(null)

  /** 统一的草稿写入：state + ref 同步（ref 给 load() 的脏判断用） */
  const applyDraft = (v: string[]) => {
    dirDraftRef.current = v
    setDirDraftState(v)
  }

  /** 安全命令白名单草稿写入（同 applyDraft） */
  const applySafeDraft = (v: string[]) => {
    safeDraftRef.current = v
    setSafeDraftState(v)
  }

  const load = useCallback(async () => {
    const s = await fetchShellStatus()
    if (!s) {
      setLoadError('加载失败：无法连接后端服务')
      return
    }
    setLoadError(null)
    setStatus(s)
    // 草稿相对旧基线无改动（含首次加载）才同步服务端列表；有未保存编辑时保留草稿
    if (dirDraftRef.current.join('\n') === dirBaselineRef.current.join('\n')) {
      applyDraft(s.dirs)
    }
    dirBaselineRef.current = s.dirs
    setDirBaseline(s.dirs)
    // 安全命令白名单：同样的脏保护（confirm 模式 2s 轮询不能冲掉编辑中的动词）
    if (safeDraftRef.current.join('\n') === safeBaselineRef.current.join('\n')) {
      applySafeDraft(s.safeCommands ?? [])
    }
    safeBaselineRef.current = s.safeCommands ?? []
    setSafeBaseline(s.safeCommands ?? [])
  }, [])

  const loadHistory = useCallback(async () => {
    setHistory(await fetchShellHistory(HISTORY_FETCH))
  }, [])

  useEffect(() => {
    void load()
    void loadHistory()
    void fetchTerminalStatus().then((t) => setTerminalEnabledState(t ? t.enabled : null))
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

  const clearHistory = async () => {
    setBusy(true)
    const r = await clearShellHistory()
    setBusy(false)
    if (r.ok) {
      setHistory([])
      setHistoryExpanded(false)
      flash(`已清空 ${r.removed ?? 0} 条执行记录`)
    } else {
      setError(r.error || '清空失败')
    }
  }

  const flash = (text: string) => {
    setMsg(text)
    setError(null)
  }

  const fail = (text: string) => {
    setError(text)
    setMsg(null)
  }

  /** 切总闸：打开时后端会自动把 off 模式拉回 confirm。 */
  const toggleEnabled = async () => {
    if (busy || !status) return
    setBusy(true)
    const next = !status.allowed
    const r = await setShellEnabled(next)
    setBusy(false)
    if (!r.ok) {
      fail(r.error || '切换失败')
      return
    }
    flash(next ? '总闸已开启，模型下一轮对话即可使用本地命令' : '总闸已关闭，模型调用会被拒绝')
    await load()
  }

  /** 切内嵌终端总闸（默认开）：即时生效，关闭后新建终端连接被拒。 */
  const toggleTerminal = async () => {
    if (busy || terminalEnabled === null) return
    setBusy(true)
    const next = !terminalEnabled
    const r = await setTerminalEnabled(next)
    setBusy(false)
    if (!r.ok) {
      fail(r.error || '切换失败')
      return
    }
    setTerminalEnabledState(next)
    flash(next ? '内嵌终端已启用，顶栏终端按钮可用' : '内嵌终端已关闭，新建终端连接会被拒绝')
  }

  const changeShell = async (shell: string) => {
    if (busy) return
    setBusy(true)
    const r = await setShellChoice(shell)
    setBusy(false)
    if (!r.ok) {
      fail(r.error || '切换失败')
      return
    }
    flash(r.message || '已切换')
    await load()
  }

  const changeMode = async (mode: string) => {
    if (busy) return
    // 自动模式等于把本机命令执行权交给模型，切过去前做一次明确确认
    if (mode === 'auto') {
      const ok = window.confirm(
        '「自动」模式会跳过逐条确认，模型通过黑名单后直接在本机执行命令。\n' +
        '黑名单只挡常见破坏性命令，不是沙箱。确定切换？',
      )
      if (!ok) return
    }
    setBusy(true)
    const r = await setShellMode(mode)
    setBusy(false)
    if (!r.ok) {
      fail(r.error || '切换失败')
      return
    }
    flash(r.message || '已切换')
    await load()
  }

  const addDraft = () => {
    const value = dirInput.trim()
    if (!value) return
    if (dirDraft.includes(value)) {
      fail('该目录已在列表中')
      return
    }
    applyDraft([...dirDraft, value])
    setDirInput('')
    setMsg(null)
    setError(null)
  }

  const removeDraft = (dir: string) => {
    applyDraft(dirDraft.filter((d) => d !== dir))
  }

  const saveDirs = async () => {
    if (busy) return
    if (!dirDraft.length) {
      fail('至少保留一个允许目录')
      return
    }
    setBusy(true)
    const r = await setShellDirs(dirDraft)
    setBusy(false)
    if (!r.ok) {
      fail(r.error || '保存失败')
      return
    }
    flash(`已保存 ${r.dirs?.length ?? dirDraft.length} 个允许目录`)
    await load()
  }

  const settle = async (id: string, approve: boolean) => {
    const r = await settleShellConfirm(id, approve)
    if (!r.ok) {
      fail(r.error || '回执失败')
    } else if (!approve) {
      flash('已拒绝该命令')
    }
    await load()
    if (approve) void loadHistory()
  }

  const dirsDirty = dirDraft.join('\n') !== dirBaseline.join('\n')
  const safeDirty = safeDraft.join('\n') !== safeBaseline.join('\n')

  const addSafeVerb = () => {
    const value = safeInput.trim().toLowerCase()
    if (!value) return
    if (safeDraft.includes(value)) {
      fail('该动词已在白名单中')
      return
    }
    applySafeDraft([...safeDraft, value])
    setSafeInput('')
    setMsg(null)
    setError(null)
  }

  const removeSafeVerb = (verb: string) => {
    applySafeDraft(safeDraft.filter((v) => v !== verb))
  }

  const saveSafeCommands = async () => {
    if (busy) return
    setBusy(true)
    const r = await setShellSafeCommands(safeDraft)
    setBusy(false)
    if (!r.ok) {
      fail(r.error || '保存失败')
      return
    }
    flash(`已保存安全命令白名单（${r.commands?.length ?? safeDraft.length} 个自定义动词）`)
    await load()
  }

  return (
    <div className="settings-tab settings-skill">
      <div className="settings-skill__bar">
        <div className="settings-shell__switch-row">
          <button
            type="button"
            role="switch"
            aria-checked={!!status?.allowed}
            aria-label="本地命令总闸"
            className={`settings-switch ${status?.allowed ? 'settings-switch--on' : ''}`}
            disabled={busy || !status}
            onClick={() => void toggleEnabled()}
          >
            <span className="settings-switch__track">
              <span className="settings-switch__thumb" />
            </span>
          </button>
          <span className="settings-memory__meta">
            {status === null
              ? '加载中…'
              : status.allowed
                ? `总闸已开启 · 模式：${MODE_LABEL[status.mode] || status.mode}`
                : '总闸已关闭（模型不可执行命令）'}
          </span>
        </div>
        <button type="button" className="settings-btn" onClick={() => { void load(); void loadHistory(); void fetchTerminalStatus().then((t) => setTerminalEnabledState(t ? t.enabled : null)) }}>
          刷新
        </button>
      </div>

      {/* 内嵌终端总闸（默认开，独立于本地命令总闸） */}
      <div className="settings-skill__bar">
        <div className="settings-shell__switch-row">
          <button
            type="button"
            role="switch"
            aria-checked={terminalEnabled === true}
            aria-label="启用内嵌终端"
            className={`settings-switch ${terminalEnabled ? 'settings-switch--on' : ''}`}
            disabled={busy || terminalEnabled === null}
            onClick={() => void toggleTerminal()}
          >
            <span className="settings-switch__track">
              <span className="settings-switch__thumb" />
            </span>
          </button>
          <span className="settings-memory__meta">
            {terminalEnabled === null
              ? '加载中…'
              : terminalEnabled
                ? '内嵌终端已启用 · 顶栏终端按钮可用'
                : '内嵌终端已关闭（默认开启，此处手动关闭）'}
          </span>
        </div>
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
              <span className="settings-memory__title">运行模式</span>
              <span className="settings-memory__meta">
                {status.allowed ? '每次调用取当前值' : '总闸关闭时不会执行'}
              </span>
            </div>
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
            <p className="settings-hint">
              关闭 = 一律拒绝；需确认 = 每条命令弹待确认、由你放行；自动 = 通过黑名单即执行。
              黑名单只挡常见破坏性命令（删除/格式化/关机/管道执行远程脚本等），
              属于辅助拦截而非沙箱——不确定就留在「需确认」。
            </p>
          </div>

          <div className="settings-memory__card">
            <div className="settings-memory__head">
              <span className="settings-memory__title">Shell 选择（仅 Windows）</span>
              <span className="settings-memory__meta">
                {status.shellResolved ? `当前实际使用：${status.shellResolved}` : '其他平台恒用 sh'}
              </span>
            </div>
            <div className="settings-shell__modes">
              {(status.shells ?? ['auto', 'bash', 'powershell', 'cmd']).map((s) => (
                <button
                  key={s}
                  type="button"
                  className={`settings-btn ${status.shell === s ? 'settings-btn--primary' : ''}`}
                  disabled={busy || status.shell === s}
                  onClick={() => void changeShell(s)}
                >
                  {SHELL_LABEL[s] || s}
                </button>
              ))}
            </div>
            <div className="settings-shell__dir-input">
              <label className="settings-field">
                <input
                  placeholder="自定义可执行文件路径，例如 C:\Program Files\Git\bin\bash.exe"
                  value={shellPath}
                  onChange={(e) => setShellPath(e.target.value)}
                  onKeyDown={(e) => {
                    if (e.key === 'Enter' && !e.nativeEvent.isComposing) {
                      e.preventDefault()
                      if (shellPath.trim()) void changeShell(shellPath.trim())
                    }
                  }}
                />
              </label>
              <button
                type="button"
                className="settings-btn"
                disabled={busy || !shellPath.trim()}
                onClick={() => void changeShell(shellPath.trim())}
              >
                使用该路径
              </button>
            </div>
            <p className="settings-hint">
              自动 = 按优先级探测：bash（Git Bash/MSYS2 等，排除 System32 的 WSL 启动器）→
              PowerShell → cmd 兜底；PowerShell 输出已强制 UTF-8（修中文乱码）。
              切换下一轮命令即生效；自定义路径不可用时自动降级。非 Windows 恒用 sh，此处不生效。
            </p>
          </div>

          <div className="settings-memory__card">
            <div className="settings-memory__head">
              <span className="settings-memory__title">允许的工作目录</span>
              <span className="settings-memory__meta">
                {dirDraft.length} 个{dirsDirty ? ' · 未保存' : ''}
              </span>
            </div>
            <ul className="settings-skill__list">
              {dirDraft.map((dir) => (
                <li key={dir} className="settings-skill__item">
                  <div className="settings-skill__main">
                    <code className="settings-shell__cmd">{dir}</code>
                    {dir === status.cwd && <span className="settings-memory__meta">默认工作目录</span>}
                  </div>
                  <div className="settings-shell__actions">
                    <button
                      type="button"
                      className="settings-btn settings-btn--danger"
                      disabled={busy || dirDraft.length <= 1}
                      onClick={() => removeDraft(dir)}
                    >
                      移除
                    </button>
                  </div>
                </li>
              ))}
              {!dirDraft.length && <li className="settings-hint">暂无允许目录，请至少保留一个。</li>}
            </ul>

            <div className="settings-shell__dir-input">
              <label className="settings-field">
                <input
                  placeholder="绝对路径，支持 ~ 前缀，例如 ~/projects"
                  value={dirInput}
                  onChange={(e) => setDirInput(e.target.value)}
                  onKeyDown={(e) => {
                    if (e.key === 'Enter' && !e.nativeEvent.isComposing) {
                      e.preventDefault()
                      addDraft()
                    }
                  }}
                />
              </label>
              <button type="button" className="settings-btn" disabled={busy || !dirInput.trim()} onClick={addDraft}>
                添加
              </button>
              <button
                type="button"
                className="settings-btn settings-btn--primary"
                disabled={busy || !dirsDirty}
                onClick={() => void saveDirs()}
              >
                保存目录
              </button>
            </div>
            {!!status.projectDirs?.length && (
              <>
                <span className="settings-memory__title">项目目录（自动并入，随项目增删生效）</span>
                <ul className="settings-skill__list">
                  {status.projectDirs.map((dir) => (
                    <li key={dir} className="settings-skill__item">
                      <div className="settings-skill__head">
                        <code className="settings-shell__cmd">{dir}</code>
                        <span className="settings-mcp__badge settings-mcp__badge--on">项目</span>
                      </div>
                    </li>
                  ))}
                </ul>
              </>
            )}
            <p className="settings-hint">
              默认允许 <code>{status.defaultDirs[0]}</code>（应用数据）与{' '}
              <code>{status.defaultDirs[1]}</code>（用户目录）；目录必须已存在。
              约束的是<b>工作目录</b>，不是文件系统沙箱——命令自身仍可访问其他路径，涉及写操作建议用「需确认」模式。
              项目绑定的工作目录自动并入允许目录，在 项目 侧边栏维护。
            </p>
            <p className="settings-hint">
              默认工作目录 <code>{status.cwd}</code>，超时 {status.maxTimeoutSeconds}s 强杀，
              输出各截断 {status.maxOutputBytes} 字节。
            </p>
          </div>

          <div className="settings-memory__card">
            <div className="settings-memory__head">
              <span className="settings-memory__title">安全命令白名单</span>
              <span className="settings-memory__meta">
                {safeDraft.length} 个自定义动词{safeDirty ? ' · 未保存' : ''}
              </span>
            </div>
            <ul className="settings-skill__list">
              {safeDraft.map((verb) => (
                <li key={verb} className="settings-skill__item">
                  <div className="settings-skill__main">
                    <code className="settings-shell__cmd">{verb}</code>
                  </div>
                  <div className="settings-shell__actions">
                    <button
                      type="button"
                      className="settings-btn settings-btn--danger"
                      disabled={busy}
                      onClick={() => removeSafeVerb(verb)}
                    >
                      移除
                    </button>
                  </div>
                </li>
              ))}
              {!safeDraft.length && <li className="settings-hint">暂无自定义动词。</li>}
            </ul>

            <div className="settings-shell__dir-input">
              <label className="settings-field">
                <input
                  placeholder="单个命令动词，例如 uptime、tree"
                  value={safeInput}
                  onChange={(e) => setSafeInput(e.target.value)}
                  onKeyDown={(e) => {
                    if (e.key === 'Enter' && !e.nativeEvent.isComposing) {
                      e.preventDefault()
                      addSafeVerb()
                    }
                  }}
                />
              </label>
              <button type="button" className="settings-btn" disabled={busy || !safeInput.trim()} onClick={addSafeVerb}>
                添加
              </button>
              <button
                type="button"
                className="settings-btn settings-btn--primary"
                disabled={busy || !safeDirty}
                onClick={() => void saveSafeCommands()}
              >
                保存白名单
              </button>
            </div>
            {!!status.builtinSafeVerbs?.length && (
              <p className="settings-hint">
                内置只读动词（随 shell 家族变化，命中即免确认直接执行）：
                <code>{status.builtinSafeVerbs.join('、')}</code>
              </p>
            )}
            <p className="settings-hint">
              「需确认」模式下，命中白名单的纯只读命令（ps/ls/cat/grep/tasklist 等）跳过逐条确认直接执行；
              黑名单仍优先拦截，含重定向、命令替换的命令不进白名单（读文件可以，读后写盘要确认）。
              自定义动词只收单个词，最多 64 个。
            </p>
          </div>
        </>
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

      <div className="settings-shell__history-head">
        <span className="settings-memory__title">执行历史</span>
        {history.length > 0 && (
          <button type="button" className="settings-btn" disabled={busy} onClick={() => void clearHistory()}>
            清空
          </button>
        )}
      </div>
      <ul className="settings-skill__list">
        {(historyExpanded ? history : history.slice(0, PREVIEW_COUNT)).map((h) => (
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
      {history.length > PREVIEW_COUNT && (
        <button
          type="button"
          className="settings-shell__more"
          onClick={() => setHistoryExpanded((v) => !v)}
        >
          {historyExpanded ? '收起' : `展开全部 ${history.length} 条`}
        </button>
      )}
    </div>
  )
}