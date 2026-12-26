import { useCallback, useEffect, useRef, useState } from 'react'
import {
  clearShellHistory,
  fetchShellHistory,
  fetchShellStatus,
  fetchTerminalStatus,
  setShellChoice,
  setShellDirs,
  setShellEnabled,
  setShellMaxTimeoutSeconds,
  setShellMode,
  setTerminalEnabled,
} from '../../api/client'
import type { ShellHistoryItem, ShellStatus } from '../../types'

const PREVIEW_COUNT = 3
const HISTORY_FETCH = 50

const MODE_LABEL: Record<string, string> = {
  off: '关闭',
  auto: '自动',
}

const SHELL_LABEL: Record<string, string> = {
  auto: '自动探测',
  bash: 'bash',
  powershell: 'PowerShell',
  cmd: 'cmd',
}

/**
 * 本地工具 Tab（PLAN-V3 R5）：总闸开关、允许目录管理、运行模式切换、执行历史。
 *
 * <p>总闸与允许目录都存后端 SQLite，保存后下一轮对话即时生效（工具每次调用取当前值）。
 * 危险命令/敏感文件写入的确认卡在聊天窗口呈现（ConfirmPanel），本页不再列待确认项。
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
  // ref 镜像供 load() 判断「草稿是否有未保存改动」——若无条件 setDirDraft(服务端值)，
  // 用户刚点「添加」的条目会被冲掉（草稿须脏保护）
  const [dirBaseline, setDirBaseline] = useState<string[]>([])
  const [dirDraft, setDirDraftState] = useState<string[]>([])
  const dirBaselineRef = useRef<string[]>([])
  const dirDraftRef = useRef<string[]>([])
  const [dirInput, setDirInput] = useState('')
  // 自定义 shell 路径的输入态（与关键字选择互不干扰：填写后点「使用该路径」）
  const [shellPath, setShellPath] = useState('')
  // 单次执行上限（秒）的输入态：运行时可配，长任务需要超过 120s
  const [timeoutDraft, setTimeoutDraft] = useState('120')

  /** 统一的草稿写入：state + ref 同步（ref 给 load() 的脏判断用） */
  const applyDraft = (v: string[]) => {
    dirDraftRef.current = v
    setDirDraftState(v)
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
    // 上限输入态跟随服务端值（用户编辑中不覆盖：用 draft 与 baseline 差异判断太绕，
    // 这里只在 load 触发时同步——保存后自己会 load 一次，值相同不会打断输入）
    setTimeoutDraft(String(s.maxTimeoutSeconds ?? 120))
  }, [])

  const loadHistory = useCallback(async () => {
    setHistory(await fetchShellHistory(HISTORY_FETCH))
  }, [])

  useEffect(() => {
    void load()
    void loadHistory()
    void fetchTerminalStatus().then((t) => setTerminalEnabledState(t ? t.enabled : null))
  }, [load, loadHistory])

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

  /** 切总闸：打开时后端会自动把 off 模式拉回 auto。 */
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

  /**
   * 保存单次执行上限（秒）。
   *
   * <p>上限与外层工具预算联动：调高后长任务（全量构建/全量测试）不会在命令跑完前被掐断。
   */
  const saveTimeout = async () => {
    if (busy) return
    const n = Number(timeoutDraft.trim())
    if (!Number.isFinite(n) || !Number.isInteger(n) || n < 1 || n > 3600) {
      fail('单次执行上限须为 1~3600 之间的整数秒')
      return
    }
    setBusy(true)
    const r = await setShellMaxTimeoutSeconds(n)
    setBusy(false)
    if (!r.ok) {
      fail(r.error || '保存失败')
      return
    }
    flash(r.message || '已保存')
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

  const dirsDirty = dirDraft.join('\n') !== dirBaseline.join('\n')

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
          <span className="settings-status-text">
            {status === null
              ? '加载中…'
              : status.allowed
                ? `本地命令已开启，模式：${MODE_LABEL[status.mode] || status.mode}`
                : '本地命令已关闭，模型不能执行命令'}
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
          <span className="settings-status-text">
            {terminalEnabled === null
              ? '加载中…'
              : terminalEnabled
                ? '内嵌终端已启用，顶栏终端按钮可用'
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
              关闭 = 一律拒绝；自动 = 普通命令直接执行，真正危险的命令（删除/格式化/关机等黑名单命中）
              会在聊天输入框上方弹确认卡由你拍板（多条待确认时胶囊切换），未确认 60 秒自动拒绝。
              黑名单是辅助拦截而非沙箱，不是第一道门；ssh 远端载荷不在本机黑名单管辖内。
            </p>
          </div>

          <div className="settings-memory__card">
            <div className="settings-memory__head">
              <span className="settings-memory__title">单次执行上限（秒）</span>
              <span className="settings-memory__meta">
                当前 {status.maxTimeoutSeconds}s 强杀
              </span>
            </div>
            <div className="settings-shell__dir-input">
              <label className="settings-field">
                <span>上限秒数</span>
                <input
                  type="number"
                  min={1}
                  max={3600}
                  value={timeoutDraft}
                  onChange={(e) => setTimeoutDraft(e.target.value)}
                  onKeyDown={(e) => {
                    if (e.key === 'Enter' && !e.nativeEvent.isComposing) {
                      e.preventDefault()
                      void saveTimeout()
                    }
                  }}
                />
              </label>
              <button
                type="button"
                className="settings-btn settings-btn--primary"
                disabled={busy}
                onClick={() => void saveTimeout()}
              >
                保存上限
              </button>
            </div>
            <p className="settings-hint">
              单条命令最长执行多久后强杀（1~3600 秒，默认 120）。全量构建、全量测试这类长任务
              需要调高，否则会在跑完前被掐断——命令被掐断后子进程可能仍在后台跑。
              本值同时决定工具调用的等待上限，调高后长任务可一次跑完。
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
                <span>自定义路径</span>
                <input
                  placeholder="如 C:\Program Files\Git\bin\bash.exe"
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
            <ul className="settings-skill__list settings-shell__dirs">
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
              约束的是<b>工作目录</b>，不是文件系统沙箱——命令自身仍可访问其他路径，危险命令由黑名单弹卡把人。
              项目绑定的工作目录自动并入允许目录，在 项目 侧边栏维护。
            </p>
            <p className="settings-hint">
              默认工作目录 <code>{status.cwd}</code>，超时 {status.maxTimeoutSeconds}s 强杀，
              输出各截断 {status.maxOutputBytes} 字节。
            </p>
          </div>
        </>
      )}

      {error && <p className="settings-error">{error}</p>}
      {msg && <p className="settings-ok">{msg}</p>}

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