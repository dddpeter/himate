import { useCallback, useEffect, useState, type ReactNode } from 'react'
import {
  fetchAgentTuning,
  fetchAutoStartStatus,
  fetchDependencyHealth,
  fetchMigrationStatus,
  fetchModelProfiles,
  fetchNetworkStatus,
  fetchRuntimeInfo,
  fetchStoragePath,
  migrateStoragePath,
  putAgentTuning,
  resetStoragePath,
  setAutoStartEnabled,
  setLogDir,
  setNetworkMode,
  setStoragePath,
  type DependencyComponent,
  type StoragePathInfo,
} from '../../api/client'
import type { AgentTuningDto, AutoStartStatus, NetworkStatus, PathEntry, RuntimeInfo } from '../../types'
import { Icon } from '../Chat/Sidebar'

const DEP_LABELS: Record<string, string> = {
  llm: '模型接入',
  searxng: 'SearXNG 搜索',
  openviking: '共享记忆',
  mcp: 'MCP 工具',
  coupon: '领券',
}

function loadDismissed(): string[] {
  try { return JSON.parse(localStorage.getItem('himate.dep.dismissed') || '[]') } catch { return [] }
}

/**
 * 存储目录卡片（2026-12-11 设置页热切）：附件/媒体/会话记忆/消息副本/files 映射的根目录。
 * 切换即时生效；旧目录有数据时走「迁移并切换」（后台拷贝+进度轮询）。
 */
function StoragePathCard() {
  const [info, setInfo] = useState<StoragePathInfo | null>(null)
  const [draft, setDraft] = useState('')
  const [busy, setBusy] = useState(false)
  const [msg, setMsg] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)

  const load = useCallback(async () => {
    const s = await fetchStoragePath()
    if (s) setInfo(s)
  }, [])

  useEffect(() => { void load() }, [load])

  // 迁移中每秒轮询进度
  useEffect(() => {
    if (info?.migration.state !== 'running') return
    const timer = setInterval(async () => {
      const s = await fetchMigrationStatus()
      if (s) {
        setInfo((prev) => (prev ? { ...prev, migration: s } : prev))
        if (s.state === 'done') {
          setMsg(`迁移完成（${s.copiedFiles} 个文件），已切换到 ${s.to}`)
          void load()
        } else if (s.state === 'error') {
          setError(`迁移失败：${s.error ?? '未知错误'}`)
          void load()
        }
      }
    }, 1000)
    return () => clearInterval(timer)
  }, [info?.migration.state, load])

  const act = async (fn: () => Promise<{ ok: boolean; error?: string; current?: string }>, okMsg: (r: { current?: string }) => string) => {
    setBusy(true)
    setMsg(null)
    setError(null)
    const r = await fn()
    setBusy(false)
    if (r.ok) {
      setMsg(okMsg(r))
      await load()
    } else {
      setError(r.error || '操作失败')
    }
  }

  const switching = busy || info?.migration.state === 'running'

  return (
    <div className="settings-memory__card">
      <div className="settings-memory__head">
        <span className="settings-memory__title">存储目录</span>
        <span className="settings-memory__meta">
          {info ? `${info.current}${info.customized ? ' · 界面已设置' : ' · 默认'}` : '不可用'}
        </span>
      </div>
      {info ? (
        <>
          <p className="settings-runtime__line">
            附件、生成的媒体、会话记忆与消息副本都存放在该目录；切换即时生效（无需重启）。
          </p>
          <div className="settings-runtime__row">
            <span className="settings-runtime__label">新目录</span>
            <div className="settings-runtime__value">
              <input
                className="settings-input"
                style={{ width: '100%', fontFamily: 'var(--font-mono, monospace)' }}
                placeholder="绝对路径，如 D:\\data\\himate-files"
                value={draft}
                onChange={(e) => setDraft(e.target.value)}
                disabled={switching}
              />
            </div>
          </div>
          <div className="settings-shell__switch-row" style={{ gap: '0.5em' }}>
            <button
              type="button"
              className="settings-btn"
              disabled={switching || !draft.trim()}
              onClick={() => void act(
                () => setStoragePath(draft.trim()),
                (r) => `已切换到 ${r.current ?? draft}（新写入落新目录）`,
              )}
            >
              切换（空目录）
            </button>
            <button
              type="button"
              className="settings-btn"
              disabled={switching || !draft.trim()}
              onClick={() => void act(
                () => migrateStoragePath(draft.trim()),
                () => '迁移已启动',
              )}
            >
              迁移并切换
            </button>
            <button
              type="button"
              className="settings-btn"
              disabled={switching || !info.customized}
              onClick={() => void act(
                () => resetStoragePath(),
                (r) => `已恢复默认：${r.current ?? ''}`,
              )}
            >
              恢复默认
            </button>
          </div>
          <p className="settings-hint">
            「切换（空目录）」要求新目录为空；旧目录已有数据（记忆/附件）请用「迁移并切换」。
            迁移期间请避免上传附件、生成媒体；Shell 默认工作目录与允许目录会跟随新根自动调整。
          </p>
          {info.migration.state === 'running' && (
            <p className="settings-runtime__line" aria-label="迁移进行中">
              正在迁移到 {info.migration.to} · 已拷贝 {info.migration.copiedFiles} 个文件…
            </p>
          )}
          {info.migration.state === 'error' && (
            <p className="settings-error">上次迁移失败：{info.migration.error}</p>
          )}
          {msg && <p className="settings-ok">{msg}</p>}
          {error && <p className="settings-error">{error}</p>}
        </>
      ) : (
        <p className="settings-hint">当前后端版本不支持存储目录配置</p>
      )}
    </div>
  )
}

/** 依赖健康卡片（易用性）：深度自检结果可视 + DOWN 项给修复指引 + 「不再提醒」 */
function DependencyHealthCard() {
  const [deps, setDeps] = useState<Record<string, DependencyComponent> | null>(null)
  const [dismissed, setDismissed] = useState<string[]>(loadDismissed)

  useEffect(() => {
    void fetchDependencyHealth().then(setDeps)
  }, [])

  const dismiss = (key: string) => {
    const next = [...new Set([...loadDismissed(), key])]
    localStorage.setItem('himate.dep.dismissed', JSON.stringify(next))
    setDismissed(next)
  }

  const restore = (key: string) => {
    const next = loadDismissed().filter((k) => k !== key)
    localStorage.setItem('himate.dep.dismissed', JSON.stringify(next))
    setDismissed(next)
  }

  if (!deps) return null
  const entries = Object.entries(deps)
  const problem = entries.filter(([k, c]) => c.status === 'DOWN' && !dismissed.includes(k))
  if (!problem.length) return null

  return (
    <div className="settings-memory__card">
      <div className="settings-memory__head">
        <span className="settings-memory__title">依赖健康</span>
        <span className="settings-memory__meta">{problem.length} 项异常</span>
      </div>
      {entries.map(([key, c]) => {
        const hidden = c.status === 'DOWN' && dismissed.includes(key)
        if (hidden) {
          return (
            <p key={key} className="settings-runtime__line" style={{ opacity: 0.5 }}>
              {DEP_LABELS[key] ?? key}：异常已忽略
              <button className="settings-btn" style={{ marginLeft: '0.5em', fontSize: '0.85em' }} onClick={() => restore(key)}>
                恢复提醒
              </button>
            </p>
          )
        }
        return (
          <div key={key} className="settings-runtime__line">
            <span style={{ display: 'inline-flex', alignItems: 'center', color: c.status === 'UP' ? 'var(--ok, #22a06b)' : c.status === 'DOWN' ? '#d64545' : 'inherit' }}>
              {c.status === 'UP' ? <Icon.CircleFilled /> : c.status === 'DOWN' ? <Icon.AlertTriangle /> : <Icon.Circle />}
            </span>{' '}
            <strong>{DEP_LABELS[key] ?? key}</strong>：{c.detail}
            {c.hint && (
              <p style={{ margin: '4px 0 0 1.2em', fontSize: '0.9em', opacity: 0.75 }}>→ {c.hint}</p>
            )}
            {c.status === 'DOWN' && (
              <button className="settings-btn" style={{ marginLeft: '0.5em', fontSize: '0.85em' }} onClick={() => dismiss(key)}>
                不再提醒
              </button>
            )}
          </div>
        )
      })}
    </div>
  )
}

function formatBytes(n?: number): string {
  if (!n || n <= 0) return '0B'
  if (n >= 1024 * 1024) return `${(n / (1024 * 1024)).toFixed(1)}MB`
  if (n >= 1024) return `${(n / 1024).toFixed(1)}KB`
  return `${n}B`
}

function formatUptime(seconds: number): string {
  const d = Math.floor(seconds / 86400)
  const h = Math.floor((seconds % 86400) / 3600)
  const m = Math.floor((seconds % 3600) / 60)
  const s = seconds % 60
  if (d > 0) return `${d}天 ${h}小时`
  if (h > 0) return `${h}小时 ${m}分`
  if (m > 0) return `${m}分 ${s}秒`
  return `${s}秒`
}

const TEMP_LABEL: Record<string, string> = {
  chat: '日常对话',
  research: '深度调研',
  docqa: '文档问答',
  classify: '意图分类',
}

/** 路径行：路径 + 状态（存在/缺失 + 大小或文件数） */
function PathRow({ label, entry, hint }: { label: string; entry: PathEntry; hint?: string }) {
  // 目录报文件数、文本文件报字数行数、普通文件报大小；都没有就只说「存在」
  let status = '缺失'
  if (entry.exists) {
    if (entry.fileCount !== undefined) status = `存在 · ${entry.fileCount} 个文件`
    else if (entry.chars !== undefined) status = `存在 · ${entry.chars} 字 / ${entry.lines ?? 0} 行`
    else if (entry.sizeBytes !== undefined) status = `存在 · ${formatBytes(entry.sizeBytes)}`
    else status = '存在'
  }
  return (
    <div className="settings-runtime__row">
      <span className="settings-runtime__label">{label}</span>
      <div className="settings-runtime__value">
        <code className="settings-runtime__path" data-tip={entry.path}>
          {entry.path || '—'}
        </code>
        <span className={`settings-runtime__state ${entry.exists ? '' : 'settings-runtime__state--missing'}`}>
          {status}
          {hint ? ` · ${hint}` : ''}
        </span>
      </div>
    </div>
  )
}

/** 键值行：与 PathRow 同一条标签列，纯文本事实（端口/版本/资源等）用它对齐成表。 */
function FactRow({ label, children }: { label: string; children: ReactNode }) {
  return (
    <div className="settings-runtime__row">
      <span className="settings-runtime__label">{label}</span>
      <div className="settings-runtime__value">
        <span className="settings-runtime__line">{children}</span>
      </div>
    </div>
  )
}

/**
 * 运行环境 Tab：当前进程的 Java/OS 信息 + 数据库、记忆文件、上传目录、本地命令目录、
 * 日志目录、技能目录、MCP 配置的真实绝对路径，并支持切换日志输出目录与开机自启。
 *
 * <p>只读为主：除日志目录和开机自启外都只展示（路径由 env/SQLite 决定，改在这里反而容易误配）。
 */
export default function SettingsRuntimeTab() {
  const [info, setInfo] = useState<RuntimeInfo | null>(null)
  const [loadError, setLoadError] = useState<string | null>(null)
  const [logDraft, setLogDraft] = useState('')
  const [busy, setBusy] = useState(false)
  const [msg, setMsg] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [autoStart, setAutoStart] = useState<AutoStartStatus | null>(null)
  const [asBusy, setAsBusy] = useState(false)
  const [asMsg, setAsMsg] = useState<string | null>(null)
  const [asError, setAsError] = useState<string | null>(null)
  const [network, setNetwork] = useState<NetworkStatus | null>(null)
  const [netBusy, setNetBusy] = useState(false)
  const [netMsg, setNetMsg] = useState<string | null>(null)
  const [netError, setNetError] = useState<string | null>(null)
  /** Agent 参数（PLAN-MEDIA-UI R3）：四档温度草稿 + 研究预算草稿 */
  const [tuning, setTuning] = useState<AgentTuningDto | null>(null)
  const [tempDraft, setTempDraft] = useState<Record<string, string>>({})
  const [maxSearchesDraft, setMaxSearchesDraft] = useState('')
  /** 工具轮数预算草稿（PLAN-LONG-TASK）+ 自动续跑开关草稿 */
  const [chatRoundTripsDraft, setChatRoundTripsDraft] = useState('')
  const [researchRoundTripsDraft, setResearchRoundTripsDraft] = useState('')
  const [autoResumeDraft, setAutoResumeDraft] = useState(false)
  /** 采样惩罚草稿（''=不设置不透传，走上游默认；OpenAI 兼容协议有效） */
  const [freqPenaltyDraft, setFreqPenaltyDraft] = useState('')
  const [presPenaltyDraft, setPresPenaltyDraft] = useState('')
  /** 意图分类模型档案草稿（''=跟随 default 档案）+ 档案清单供下拉 */
  const [classifyProfileDraft, setClassifyProfileDraft] = useState('')
  /** 图片识别模型档案草稿（''=跟随当前会话模型） */
  const [visionProfileDraft, setVisionProfileDraft] = useState('')
  const [profileOptions, setProfileOptions] = useState<{ id: string; name: string; model?: string }[]>([])
  /** 默认推理强度草稿（''=不设置，走上游默认） */
  const [defaultEffortDraft, setDefaultEffortDraft] = useState('')
  /** 分类器思考强度草稿（''=不设置，走模型默认） */
  const [classifyEffortDraft, setClassifyEffortDraft] = useState('')
  const [tuningBusy, setTuningBusy] = useState(false)
  const [tuningMsg, setTuningMsg] = useState<string | null>(null)
  const [tuningError, setTuningError] = useState<string | null>(null)

  const load = useCallback(async () => {
    const data = await fetchRuntimeInfo()
    if (!data) {
      setLoadError('加载失败：无法连接后端服务')
      return
    }
    setLoadError(null)
    setInfo(data)
    setLogDraft(data.paths.logs.dir)
    const as = await fetchAutoStartStatus()
    setAutoStart(as)
    const ns = await fetchNetworkStatus()
    setNetwork(ns)
    const t = await fetchAgentTuning()
    if (t) {
      setTuning(t)
      setMaxSearchesDraft(String(t.researchMaxSearches))
      setChatRoundTripsDraft(String(t.chatRoundTrips))
      setResearchRoundTripsDraft(String(t.researchRoundTrips))
      setAutoResumeDraft(t.autoResume)
      setFreqPenaltyDraft(t.frequencyPenalty == null ? '' : String(t.frequencyPenalty))
      setPresPenaltyDraft(t.presencePenalty == null ? '' : String(t.presencePenalty))
      setClassifyProfileDraft(t.classifyProfileId ?? '')
      setVisionProfileDraft(t.visionProfileId ?? '')
      setDefaultEffortDraft(t.defaultReasoningEffort ?? '')
      setClassifyEffortDraft(t.classifyReasoningEffort ?? '')
      setTempDraft((prev) => {
        const next = { ...prev }
        for (const k of Object.keys(t.temperatures)) {
          if (next[k] === undefined) next[k] = String(t.temperatures[k].value)
        }
        return next
      })
    }
    // 意图分类模型下拉的档案清单（加载失败静默，下拉仅显示默认项）
    try {
      const r = await fetchModelProfiles()
      if (r?.profiles?.length) {
        setProfileOptions(r.profiles.map((p) => ({ id: p.id, name: p.name, model: p.model })))
      }
    } catch { /* 静默 */ }
  }, [])

  useEffect(() => {
    void load()
  }, [load])

  /** 保存 Agent 参数（PLAN-MEDIA-UI R3）：温度 + 研究预算，下一轮对话/研究生效。 */
  const saveTuning = async () => {
    if (tuningBusy || !tuning) return
    setTuningBusy(true)
    setTuningError(null)
    try {
      const temperatures: Record<string, number> = {}
      for (const k of Object.keys(tuning.temperatures)) {
        const v = tempDraft[k]
        if (v !== undefined && v.trim() !== '') {
          temperatures[k] = Number(v)
        }
      }
      const body: Record<string, unknown> = { temperatures }
      if (maxSearchesDraft.trim() !== '') {
        body.researchMaxSearches = Number(maxSearchesDraft)
      }
      if (chatRoundTripsDraft.trim() !== '') {
        body.chatRoundTrips = Number(chatRoundTripsDraft)
      }
      if (researchRoundTripsDraft.trim() !== '') {
        body.researchRoundTrips = Number(researchRoundTripsDraft)
      }
      body.autoResume = autoResumeDraft
      // 采样惩罚：空串 = 显式清除（落空串记录，不透传）；数值须 -2.0~2.0
      body.frequencyPenalty = freqPenaltyDraft.trim() === '' ? null : Number(freqPenaltyDraft)
      body.presencePenalty = presPenaltyDraft.trim() === '' ? null : Number(presPenaltyDraft)
      body.classifyProfileId = classifyProfileDraft
      body.visionProfileId = visionProfileDraft
      body.defaultReasoningEffort = defaultEffortDraft
      body.classifyReasoningEffort = classifyEffortDraft
      const next = await putAgentTuning(body)
      setTuning(next)
      const d: Record<string, string> = {}
      for (const k of Object.keys(next.temperatures)) d[k] = String(next.temperatures[k].value)
      setTempDraft(d)
      setMaxSearchesDraft(String(next.researchMaxSearches))
      setChatRoundTripsDraft(String(next.chatRoundTrips))
      setResearchRoundTripsDraft(String(next.researchRoundTrips))
      setAutoResumeDraft(next.autoResume)
      setFreqPenaltyDraft(next.frequencyPenalty == null ? '' : String(next.frequencyPenalty))
      setPresPenaltyDraft(next.presencePenalty == null ? '' : String(next.presencePenalty))
      setClassifyProfileDraft(next.classifyProfileId ?? '')
      setVisionProfileDraft(next.visionProfileId ?? '')
      setDefaultEffortDraft(next.defaultReasoningEffort ?? '')
      setClassifyEffortDraft(next.classifyReasoningEffort ?? '')
      setTuningMsg('Agent 参数已保存，下一轮对话/研究生效')
    } catch (e) {
      setTuningError(e instanceof Error ? e.message : '保存失败')
    } finally {
      setTuningBusy(false)
    }
  }

  const saveLogDir = async (next?: string) => {
    const target = next ?? logDraft
    setBusy(true)
    setMsg(null)
    setError(null)
    const r = await setLogDir(target.trim())
    setBusy(false)
    if (r.ok) {
      setMsg(r.message || '日志目录已切换')
      await load()
    } else {
      setError(r.error || '切换失败')
    }
  }

  const toggleAutoStart = async () => {
    if (asBusy || !autoStart?.supported) return
    setAsBusy(true)
    setAsMsg(null)
    setAsError(null)
    const next = !autoStart.enabled
    const r = await setAutoStartEnabled(next)
    setAsBusy(false)
    if (!r.ok) {
      setAsError(r.error || '切换失败')
      return
    }
    setAsMsg(next ? '已开启：下次开机将静默启动并驻留系统托盘' : '已关闭：不再开机自启')
    await load()
  }

  /** 切换服务监听范围：绑定地址重启后生效；仅本机方向的回环过滤保存即生效 */
  const toggleNetworkMode = async () => {
    if (netBusy || !network) return
    setNetBusy(true)
    setNetMsg(null)
    setNetError(null)
    const next = network.mode === 'lan' ? 'local' : 'lan'
    const r = await setNetworkMode(next)
    setNetBusy(false)
    if (!r.ok) {
      setNetError(r.error || '切换失败')
      return
    }
    setNetMsg(r.restartRequired ? '已保存；重启 HiMate 后生效' : r.message || '已保存')
    await load()
  }

  if (loadError) {
    return (
      <div className="settings-tab settings-runtime">
        <p className="settings-error">{loadError}</p>
        <button type="button" className="settings-btn" onClick={() => void load()}>
          重试
        </button>
      </div>
    )
  }

  if (!info) {
    return <p className="settings-hint">加载中…</p>
  }

  const { app, java, os, env, paths } = info
  const logDirDirty = logDraft.trim() !== paths.logs.dir

  return (
    <div className="settings-tab settings-runtime">
      <div className="settings-memory__card">
        <div className="settings-memory__head">
          <span className="settings-memory__title">应用</span>
          <span className="settings-memory__meta">{app.name} v{app.version}</span>
        </div>
        <FactRow label="端口">{app.port}</FactRow>
        <FactRow label="已运行">{formatUptime(app.uptimeSeconds)}</FactRow>
        <FactRow label="进程 PID">{app.pid}</FactRow>
        {app.profile && <FactRow label="profile">{app.profile}</FactRow>}
        <FactRow label="构建">
          {app.buildTime ? app.buildTime : '源码运行（未打包，版本为占位值）'}
        </FactRow>
      </div>

      <DependencyHealthCard />

      <StoragePathCard />

      <div className="settings-memory__card">
        <div className="settings-memory__head">
          <span className="settings-memory__title">服务监听</span>
          <span className="settings-memory__meta">
            {network
              ? `端口 ${network.port} · ${network.mode === 'lan' ? '局域网' : '仅本机'}${network.source === 'db' ? ' · 界面已设置' : ''}`
              : '不可用'}
          </span>
        </div>
        {network ? (
          <>
            <div className="settings-shell__switch-row">
              <button
                type="button"
                role="switch"
                aria-checked={network.mode === 'lan'}
                aria-label="允许局域网访问"
                className={`settings-switch ${network.mode === 'lan' ? 'settings-switch--on' : ''}`}
                disabled={netBusy}
                onClick={() => void toggleNetworkMode()}
              >
                <span className="settings-switch__track">
                  <span className="settings-switch__thumb" />
                </span>
              </button>
              <span className="settings-memory__meta">
                允许局域网访问（绑定 0.0.0.0）：A2A 协作、指标采集等外部集成的入口；关闭时仅本机可访问（127.0.0.1）
              </span>
            </div>
            {network.mode === 'lan' && (
              <p className="settings-hint">
                注意：局域网内任何设备都能调用全部接口（含本地命令、文件与模型配置），当前版本无鉴权，请仅在可信网络开启。
              </p>
            )}
            {network.restartRequired && (
              <p className="settings-hint">
                配置为{network.mode === 'lan' ? '局域网' : '仅本机'}（{network.address}），
                重启 HiMate 后生效；当前仍监听 {network.activeAddress}
              </p>
            )}
            {netMsg && <p className="settings-ok">{netMsg}</p>}
            {netError && <p className="settings-error">{netError}</p>}
          </>
        ) : (
          <p className="settings-hint">当前后端版本不支持服务监听配置</p>
        )}
      </div>

      <div className="settings-memory__card">
        <div className="settings-memory__head">
          <span className="settings-memory__title">开机自启</span>
          <span className="settings-memory__meta">
            {autoStart?.supported ? (autoStart.enabled ? '已开启' : '未开启') : '不可用'}
          </span>
        </div>
        <div className="settings-shell__switch-row">
          <button
            type="button"
            role="switch"
            aria-checked={!!autoStart?.enabled}
            aria-label="开机自启"
            className={`settings-switch ${autoStart?.enabled ? 'settings-switch--on' : ''}`}
            disabled={asBusy || !autoStart?.supported}
            onClick={() => void toggleAutoStart()}
          >
            <span className="settings-switch__track">
              <span className="settings-switch__thumb" />
            </span>
          </button>
          <span className="settings-memory__meta">
            {autoStart?.supported
              ? '登录系统后自动启动 HiMate，静默驻留系统托盘（不弹窗）'
              : '仅桌面安装版支持（当前环境未检测到安装目录）'}
          </span>
        </div>
        {autoStart?.supported && autoStart.exePath && (
          <p className="settings-hint" data-tip={autoStart.exePath}>
            注册对象：{autoStart.exePath}
          </p>
        )}
        {asMsg && <p className="settings-ok">{asMsg}</p>}
        {asError && <p className="settings-error">{asError}</p>}
      </div>

      <div className="settings-memory__card">
        <div className="settings-memory__head">
          <span className="settings-memory__title">Java 运行时</span>
          <span className="settings-memory__meta">{java.version}</span>
        </div>
        <FactRow label="虚拟机">{java.vendor} · {java.vmName}</FactRow>
        <FactRow label="资源">
          {java.availableProcessors} 核 · 堆 {java.usedMemoryMb}MB / {java.maxMemoryMb}MB · 编码 {java.charset || '—'}
        </FactRow>
        <PathRow label="JAVA_HOME" entry={{ path: java.home, exists: true }} />
        <PathRow label="临时目录" entry={{ path: java.tmpDir, exists: true }} />
      </div>

      <div className="settings-memory__card">
        <div className="settings-memory__head">
          <span className="settings-memory__title">系统</span>
          <span className="settings-memory__meta">{os.arch}</span>
        </div>
        <FactRow label="版本">{os.name} {os.version}</FactRow>
        <FactRow label="用户">{os.userName}</FactRow>
        <PathRow label="用户目录" entry={{ path: os.userHome, exists: true }} />
        <PathRow label="工作目录" entry={{ path: os.userDir, exists: true }} />
      </div>

      <div className="settings-memory__card">
        <div className="settings-memory__head">
          <span className="settings-memory__title">子进程环境</span>
          <span className="settings-memory__meta">
            PATH {env.pathEntries} 条（父进程 {env.parentPathEntries} 条）
          </span>
        </div>
        <p className="settings-runtime__line">
          本地命令与 MCP stdio 子进程使用合并后的用户环境
          （Windows 注册表机器级 + 用户级 / macOS paths 追加），登录后新装的工具无需重启应用即可用。
        </p>
        {env.pathAdded.length > 0 && (
          <p className="settings-runtime__line settings-runtime__line--wrap">
            相对父进程新增 {env.pathAdded.length} 条：{env.pathAdded.join(' ; ')}
          </p>
        )}
        <details className="settings-runtime__files">
          <summary>完整 PATH（{env.pathEntries} 条）</summary>
          <p className="settings-runtime__line settings-runtime__line--wrap">
            <code>{env.path}</code>
          </p>
        </details>
      </div>

      <div className="settings-memory__card">
        <div className="settings-memory__head">
          <span className="settings-memory__title">数据库与文件</span>
        </div>
        <PathRow label="SQLite 库" entry={paths.db} hint="会话/配置/档案/执行历史" />
        <PathRow label="记忆目录" entry={paths.memoryDir} />
        <PathRow label="用户画像" entry={paths.userProfile} hint="USER.md" />
        <PathRow label="长期记忆" entry={paths.longTermMemory} hint="MEMORY.md" />
        <PathRow label="上传目录" entry={paths.storage} hint="文档问答/图片/生成产物" />
      </div>

      <div className="settings-memory__card">
        <div className="settings-memory__head">
          <span className="settings-memory__title">本地命令</span>
          <span className="settings-memory__meta">
            {paths.shell.allowed ? `已开启 · ${paths.shell.mode}` : '未开启'}
          </span>
        </div>
        <PathRow label="默认工作目录" entry={{ path: paths.shell.defaultCwd, exists: true }} />
        {paths.shell.dirs.length > 0 && (
          <p className="settings-runtime__line settings-runtime__line--wrap">
            允许目录：{paths.shell.dirs.join(' ; ')}
          </p>
        )}
      </div>

      <div className="settings-memory__card">
        <div className="settings-memory__head">
          <span className="settings-memory__title">日志</span>
          <span className="settings-memory__meta">
            {paths.logs.source === 'db' ? '界面已设置' : '来自环境变量/默认'}
          </span>
        </div>
        <div className="settings-field">
          <span>输出目录（支持 ~ 前缀；留空=恢复默认）</span>
          <div className="settings-runtime__input">
            <input
              value={logDraft}
              onChange={(e) => setLogDraft(e.target.value)}
              placeholder={paths.logs.defaultDir}
            />
            <button
              type="button"
              className="settings-btn settings-btn--primary"
              disabled={busy || (!logDirDirty && logDraft.trim() !== '')}
              onClick={() => void saveLogDir()}
            >
              {busy ? '切换中…' : '保存'}
            </button>
            <button type="button" className="settings-btn" disabled={busy} onClick={() => void saveLogDir('')}>
              恢复默认
            </button>
          </div>
          <p className="settings-path">默认：{paths.logs.defaultDir}</p>
        </div>
        <PathRow label="himate.log" entry={paths.logs.main} hint="全量日志" />
        <PathRow label="himate-error.log" entry={paths.logs.error} hint="仅 ERROR" />
        {paths.logs.files.length > 0 && (
          <details className="settings-runtime__files">
            <summary>目录内 {paths.logs.files.length} 个文件（含历史滚动）</summary>
            <ul>
              {paths.logs.files.map((f) => (
                <li key={f.path}>
                  <code data-tip={f.path}>{f.path.split(/[\\/]/).pop()}</code>
                  <span className="settings-memory__meta">{formatBytes(f.sizeBytes)}</span>
                </li>
              ))}
            </ul>
          </details>
        )}
        {msg && <p className="settings-ok">{msg}</p>}
        {error && <p className="settings-error">{error}</p>}
      </div>

      {/* Agent 参数（PLAN-MEDIA-UI R3）：改完下一轮对话/研究生效 */}
      {tuning && (
        <div className="settings-memory__card">
          <div className="settings-memory__head">
            <span className="settings-memory__title">Agent 参数</span>
            <span className="settings-memory__meta">保存后下一轮对话/研究即生效，无需重启</span>
          </div>
          {/* 采样温度 */}
          <div className="settings-agent__group">
            <p className="settings-agent__group-title">采样温度</p>
            <div className="settings-agent__grid">
              {Object.entries(tuning.temperatures).map(([key, t]) => (
                <label className="settings-field settings-agent__field" key={key}>
                  <span className="settings-agent__name">
                    {TEMP_LABEL[key] ?? key}
                    {t.source !== 'db' && <em className="settings-agent__tag">出厂默认</em>}
                  </span>
                  <input
                    type="number"
                    min={0}
                    max={2}
                    step={0.1}
                    value={tempDraft[key] ?? String(t.value)}
                    onChange={(e) => setTempDraft({ ...tempDraft, [key]: e.target.value })}
                    disabled={tuningBusy}
                  />
                </label>
              ))}
            </div>
          </div>

          {/* 预算 */}
          <div className="settings-agent__group">
            <p className="settings-agent__group-title">预算</p>
            <div className="settings-agent__grid">
              <label className="settings-field settings-agent__field">
                <span className="settings-agent__name">
                  研究搜索预算
                  {tuning.researchMaxSearchesSource !== 'db' && <em className="settings-agent__tag">出厂默认</em>}
                </span>
                <span className="settings-input-wrap">
                  <input
                    className="settings-input"
                    type="number"
                    min={1}
                    max={50}
                    value={maxSearchesDraft}
                    onChange={(e) => setMaxSearchesDraft(e.target.value)}
                    disabled={tuningBusy}
                  />
                  <span className="settings-input-unit" aria-hidden="true">次/会话</span>
                </span>
                <span className="settings-hint settings-agent__hint">每会话最多联网搜索次数</span>
              </label>
              <label className="settings-field settings-agent__field">
                <span className="settings-agent__name">
                  聊天工具轮数
                  {tuning.chatRoundTripsSource !== 'db' && <em className="settings-agent__tag">出厂默认</em>}
                </span>
                <input
                  type="number"
                  min={1}
                  max={999}
                  value={chatRoundTripsDraft}
                  onChange={(e) => setChatRoundTripsDraft(e.target.value)}
                  disabled={tuningBusy}
                />
                <span className="settings-hint settings-agent__hint">模型与工具往返上限，耗尽后可发「继续」接着做</span>
              </label>
              <label className="settings-field settings-agent__field">
                <span className="settings-agent__name">
                  研究工具轮数
                  {tuning.researchRoundTripsSource !== 'db' && <em className="settings-agent__tag">出厂默认</em>}
                </span>
                <input
                  type="number"
                  min={1}
                  max={999}
                  value={researchRoundTripsDraft}
                  onChange={(e) => setResearchRoundTripsDraft(e.target.value)}
                  disabled={tuningBusy}
                />
                <span className="settings-hint settings-agent__hint">多步调研的轮数需求更大</span>
              </label>
            </div>
          </div>

          {/* 意图分类 */}
          <div className="settings-agent__group">
            <p className="settings-agent__group-title">意图分类</p>
            <div className="settings-agent__grid">
              <label className="settings-field settings-agent__field">
                <span className="settings-agent__name">意图分类模型</span>
                <select
                  value={classifyProfileDraft}
                  disabled={tuningBusy}
                  onChange={(e) => setClassifyProfileDraft(e.target.value)}
                >
                  <option value="">跟随默认档案</option>
                  {profileOptions.map((p) => (
                    <option key={p.id} value={p.id}>
                      {p.name}
                      {p.model ? ` · ${p.model}` : ''}
                    </option>
                  ))}
                </select>
                <span className="settings-hint settings-agent__hint">无工具的单轮小请求，用轻量非推理档可省主模型 prefill</span>
              </label>
              <label className="settings-field settings-agent__field">
                <span className="settings-agent__name">分类器思考强度</span>
                <select
                  value={classifyEffortDraft}
                  disabled={tuningBusy}
                  onChange={(e) => setClassifyEffortDraft(e.target.value)}
                >
                  <option value="">不设置（走模型默认）</option>
                  <option value="none">关闭思考</option>
                  <option value="minimal">极低</option>
                  <option value="low">低</option>
                  <option value="medium">中</option>
                  <option value="high">高</option>
                </select>
                <span className="settings-hint settings-agent__hint">分类只需意图标签，关闭思考可省 1-2 秒</span>
              </label>
            </div>
          </div>

          {/* 图片识别 */}
          <div className="settings-agent__group">
            <p className="settings-agent__group-title">图片识别</p>
            <div className="settings-agent__grid">
              <label className="settings-field settings-agent__field">
                <span className="settings-agent__name">图片识别模型</span>
                <select
                  value={visionProfileDraft}
                  disabled={tuningBusy}
                  onChange={(e) => setVisionProfileDraft(e.target.value)}
                >
                  <option value="">跟随当前会话模型</option>
                  {profileOptions.map((p) => (
                    <option key={p.id} value={p.id}>
                      {p.name}
                      {p.model ? ` · ${p.model}` : ''}
                    </option>
                  ))}
                </select>
                <span className="settings-hint settings-agent__hint">loadImage 读图用；需支持视觉，当前会话模型不看图时在此指定</span>
              </label>
            </div>
          </div>

          {/* 推理与采样 */}
          <div className="settings-agent__group">
            <p className="settings-agent__group-title">推理与采样</p>
            <div className="settings-agent__grid">
              <label className="settings-field settings-agent__field">
                <span className="settings-agent__name">默认推理强度</span>
                <select
                  value={defaultEffortDraft}
                  disabled={tuningBusy}
                  onChange={(e) => setDefaultEffortDraft(e.target.value)}
                >
                  <option value="">不设置（走上游默认）</option>
                  <option value="none">关闭思考</option>
                  <option value="minimal">极低</option>
                  <option value="low">低</option>
                  <option value="medium">中</option>
                  <option value="high">高</option>
                </select>
                <span className="settings-hint settings-agent__hint">会话未显式选择时生效</span>
              </label>
              <label className="settings-field settings-agent__field">
                <span className="settings-agent__name">
                  采样惩罚 · frequency
                  {(tuning.frequencyPenaltySource ?? '') !== 'db' && <em className="settings-agent__tag">未设置</em>}
                </span>
                <input
                  type="number"
                  min={-2}
                  max={2}
                  step={0.1}
                  placeholder="-2.0 ~ 2.0，留空不设置"
                  value={freqPenaltyDraft}
                  onChange={(e) => setFreqPenaltyDraft(e.target.value)}
                  disabled={tuningBusy}
                />
                <span className="settings-hint settings-agent__hint">惩罚重复 token，降低复读概率；改后需重启生效</span>
              </label>
              <label className="settings-field settings-agent__field">
                <span className="settings-agent__name">
                  采样惩罚 · presence
                  {(tuning.presencePenaltySource ?? '') !== 'db' && <em className="settings-agent__tag">未设置</em>}
                </span>
                <input
                  type="number"
                  min={-2}
                  max={2}
                  step={0.1}
                  placeholder="-2.0 ~ 2.0，留空不设置"
                  value={presPenaltyDraft}
                  onChange={(e) => setPresPenaltyDraft(e.target.value)}
                  disabled={tuningBusy}
                />
                <span className="settings-hint settings-agent__hint">抑制已出现过的 token，与 frequency 互补</span>
              </label>
            </div>
          </div>

          <div className="settings-shell__switch-row">
            <div className="settings-agent__switch-text">
              <div>长任务自动续跑</div>
              <span className="settings-memory__meta">
                预算耗尽后自动补发「继续」接着做（最多 5 段）；关闭时提示手动继续。保存后下次预算耗尽生效
              </span>
            </div>
            <button
              type="button"
              className={`settings-switch ${autoResumeDraft ? 'settings-switch--on' : ''}`}
              aria-pressed={autoResumeDraft}
              disabled={tuningBusy}
              onClick={() => setAutoResumeDraft(!autoResumeDraft)}
            >
              <span className="settings-switch__track">
                <span className="settings-switch__thumb" />
              </span>
            </button>
          </div>
          <div className="settings-shell__switch-row">
            <button
              type="button"
              className="settings-btn settings-btn--primary"
              disabled={tuningBusy}
              onClick={() => void saveTuning()}
            >
              {tuningBusy ? '保存中…' : '保存参数'}
            </button>
            <button
              type="button"
              className="settings-btn"
              disabled={tuningBusy}
              onClick={() => {
                const d: Record<string, string> = {}
                for (const k of Object.keys(tuning.temperatures)) d[k] = String(tuning.temperatures[k].value)
                setTempDraft(d)
                setMaxSearchesDraft(String(tuning.researchMaxSearches))
              }}
            >
              还原显示
            </button>
          </div>
          {tuningMsg && <p className="settings-ok">{tuningMsg}</p>}
          {tuningError && <p className="settings-error">{tuningError}</p>}
          <p className="settings-hint">
            温度控制回答随机度：日常对话高一些、意图分类建议 0；研究预算限制单次深度调研最多联网搜索次数。
          </p>
        </div>
      )}

      <div className="settings-memory__card">
        <div className="settings-memory__head">
          <span className="settings-memory__title">技能与 MCP</span>
          <span className="settings-memory__meta">
            技能 {paths.skills.active}/{paths.skills.total} 启用
          </span>
        </div>
        {paths.skills.dirs.map((dir) => (
          <PathRow key={dir} label="技能目录" entry={{ path: dir, exists: true }} />
        ))}
        {Object.entries(paths.mcp).map(([key, value]) => (
          <PathRow key={key} label={`MCP ${key}`} entry={{ path: value, exists: true }} />
        ))}
      </div>
    </div>
  )
}