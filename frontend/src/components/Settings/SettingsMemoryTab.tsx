import { useCallback, useEffect, useRef, useState } from 'react'
import type { Dispatch, SetStateAction } from 'react'
import {
  deleteSharedMemory,
  fetchMemoryFile,
  fetchModelProfiles,
  fetchSharedMemoryConfig,
  getConfig,
  putConfig,
  saveMemoryFile,
  saveSharedMemoryConfig,
  searchSharedMemories,
  testSharedMemory,
} from '../../api/client'
import type {
  MemoryFileState,
  SharedMemoryConfig,
  SharedMemoryConfigInput,
  SharedMemoryConfigResult,
  SharedMemoryHit,
} from '../../types'

type FileKind = 'user' | 'longterm'

/** 单个记忆文件的编辑器状态：baseline 为服务端已保存内容，draft 为编辑中内容。 */
interface FileEditor {
  loaded: boolean
  /** 加载失败原因（网络/后端不可达）；非 null 时禁编辑并提示重试，与"文件不存在"区分。 */
  error: string | null
  exists: boolean
  maxBytes: number
  baseline: string
  draft: string
}

const NEW_EDITOR: FileEditor = { loaded: false, error: null, exists: false, maxBytes: 0, baseline: '', draft: '' }
const LOAD_FAILED: FileEditor = {
  loaded: true,
  error: '加载失败：无法连接后端服务',
  exists: false,
  maxBytes: 0,
  baseline: '',
  draft: '',
}

function utf8Bytes(s: string): number {
  return new TextEncoder().encode(s).length
}

function formatBytes(n: number): string {
  return n >= 1024 ? `${(n / 1024).toFixed(1)}KB` : `${n}B`
}

/** 共享记忆连接表单（apiKey 不回显：留空表示沿用已保存密钥）。 */
interface CfgDraft {
  baseUrl: string
  apiKey: string
  sessionPrefix: string
  searchLimit: number
}

const EMPTY_CFG: CfgDraft = { baseUrl: '', apiKey: '', sessionPrefix: 'himate', searchLimit: 5 }

/** 折叠摘要模型 db 键（与后端 AssistantRegistry.SUMMARY_PROFILE_DB_KEY 一致）。 */
const SUMMARY_PROFILE_KEY = 'agent.memory.summary-profile-id'

/** 记忆 Tab：本机用户画像/长期记忆查看编辑 + 团队共享记忆配置（开关/连通校验）与检索删除。 */
export default function SettingsMemoryTab() {
  const [user, setUser] = useState<FileEditor>(NEW_EDITOR)
  const [longterm, setLongterm] = useState<FileEditor>(NEW_EDITOR)
  const [query, setQuery] = useState('')
  const [hits, setHits] = useState<SharedMemoryHit[]>([])
  const [searching, setSearching] = useState(false)
  const [sharedError, setSharedError] = useState<string | null>(null)
  /** 服务端已保存的共享记忆配置（enabled/hasApiKey 等回显）。 */
  const [sharedCfg, setSharedCfg] = useState<SharedMemoryConfig | null>(null)
  /** 开关的"意图状态"：打开即展开表单，验证保存通过后才真正生效。 */
  const [cfgOn, setCfgOn] = useState(false)
  const [cfgDraft, setCfgDraft] = useState<CfgDraft>(EMPTY_CFG)
  const [cfgBusy, setCfgBusy] = useState(false)
  const [cfgMsg, setCfgMsg] = useState<string | null>(null)
  const [cfgError, setCfgError] = useState<string | null>(null)
  const [saveError, setSaveError] = useState<Record<string, string | null>>({})
  const [savedFlash, setSavedFlash] = useState<Record<string, boolean>>({})
  /** 折叠摘要模型：'' = 跟随会话主模型；profiles 供下拉选择（仅启用档案，停用档案接摘要必败）。 */
  const [summaryProfileId, setSummaryProfileId] = useState('')
  const [summaryProfiles, setSummaryProfiles] = useState<{ id: string; name: string; model?: string }[]>([])
  const [summaryBusy, setSummaryBusy] = useState(false)
  const [summaryFlash, setSummaryFlash] = useState(false)
  const [summaryError, setSummaryError] = useState<string | null>(null)
  /** 已发出的检索序号：响应返回时序号已推进则丢弃（防止旧结果覆盖新结果）。 */
  const searchSeq = useRef(0)
  /** savedFlash 的定时器句柄：连续保存时清掉旧 timer，防止上一轮提前关掉本轮提示。 */
  const flashTimers = useRef<Record<string, ReturnType<typeof setTimeout>>>({})

  const setterOf = (file: FileKind): Dispatch<SetStateAction<FileEditor>> =>
    file === 'user' ? setUser : setLongterm

  const loadFile = useCallback(async (file: FileKind) => {
    const key = file === 'user' ? 'user-profile' : 'longterm'
    const state: MemoryFileState | null = await fetchMemoryFile(key)
    // null = 请求失败（后端不可达），显式标记错误并允许重试，不得伪装成"空文件"
    const patch: FileEditor = state
      ? { loaded: true, error: null, exists: state.exists, maxBytes: state.maxBytes, baseline: state.content, draft: state.content }
      : { ...LOAD_FAILED }
    setterOf(file)(patch)
  }, [])

  useEffect(() => {
    void loadFile('user')
    void loadFile('longterm')
    void fetchSharedMemoryConfig().then((cfg) => {
      if (!cfg) return
      setSharedCfg(cfg)
      setCfgOn(cfg.enabled)
      setCfgDraft({
        baseUrl: cfg.baseUrl,
        apiKey: '',
        sessionPrefix: cfg.sessionPrefix,
        searchLimit: cfg.searchLimit,
      })
    })
    // 折叠摘要模型：db 现值 + 档案清单（加载失败静默，下拉留空即可用主模型）
    void getConfig(SUMMARY_PROFILE_KEY).then((v) => setSummaryProfileId(v ?? ''))
    void fetchModelProfiles().then((r) => {
      if (r?.profiles?.length) {
        // 只列启用档案：停用档案的供应商/key 可能已不可用，选它摘要必败（后端 resolver 同口径过滤）
        setSummaryProfiles(
          r.profiles
            .filter((p) => p.enabled !== false)
            .map((p) => ({ id: p.id, name: p.name, model: p.model })),
        )
      }
    })
  }, [loadFile])

  /** 保存折叠摘要模型：写 app_config（后端 db 优先读取，下一回合生效，无需重启）。 */
  const saveSummaryProfile = async (id: string) => {
    setSummaryBusy(true)
    setSummaryError(null)
    try {
      await putConfig(SUMMARY_PROFILE_KEY, id)
      setSummaryProfileId(id)
      setSummaryFlash(true)
      setTimeout(() => setSummaryFlash(false), 2000)
    } catch (e) {
      setSummaryError(e instanceof Error ? e.message : '保存失败')
    } finally {
      setSummaryBusy(false)
    }
  }

  const retry = (file: FileKind) => {
    setterOf(file)({ ...NEW_EDITOR })
    void loadFile(file)
  }

  const dirty = (e: FileEditor) => e.draft !== e.baseline

  /**
   * 保存：content 取点击时刻的 draft；成功后用函数式 setter 只更新 baseline/exists，
   * 不碰 draft——await 期间用户的后续输入不会被旧闭包整体覆盖（竞态修复）。
   */
  const save = async (file: FileKind, content: string, setter: Dispatch<SetStateAction<FileEditor>>) => {
    const key = file === 'user' ? 'user-profile' : 'longterm'
    setSaveError((p) => ({ ...p, [key]: null }))
    const result = await saveMemoryFile(key, content)
    if (result.ok) {
      setter((prev) => ({ ...prev, baseline: content, exists: true }))
      setSavedFlash((p) => ({ ...p, [key]: true }))
      clearTimeout(flashTimers.current[key])
      flashTimers.current[key] = setTimeout(() => setSavedFlash((p) => ({ ...p, [key]: false })), 2000)
    } else {
      setSaveError((p) => ({ ...p, [key]: result.error || '保存失败' }))
    }
  }

  const runSearch = async () => {
    if (searching) return
    const seq = ++searchSeq.current
    setSearching(true)
    setSharedError(null)
    const r = await searchSharedMemories(query, 8)
    if (seq !== searchSeq.current) return // 期间又发起了新检索，丢弃旧响应
    setSearching(false)
    if (r) {
      setHits(r.memories)
      if (!r.enabled) setSharedError('共享记忆未启用：打开上方开关并填入连接信息后保存。')
    } else {
      setSharedError('无法连接记忆服务（已降级只读）')
    }
  }

  /** 表单 → 请求体；apiKey 留空即沿用服务端已保存密钥。 */
  const cfgInput = (enabled?: boolean): SharedMemoryConfigInput => ({
    enabled,
    baseUrl: cfgDraft.baseUrl.trim(),
    apiKey: cfgDraft.apiKey,
    sessionPrefix: cfgDraft.sessionPrefix.trim(),
    searchLimit: cfgDraft.searchLimit,
  })

  /** 保存成功后：把服务端回显写回状态（apiKey 清空，展示为"已保存"）。 */
  const applySaved = (r: SharedMemoryConfigResult) => {
    const cfg: SharedMemoryConfig = {
      enabled: !!r.enabled,
      source: r.source || 'db',
      baseUrl: r.baseUrl || cfgDraft.baseUrl,
      sessionPrefix: r.sessionPrefix || cfgDraft.sessionPrefix,
      searchLimit: r.searchLimit || cfgDraft.searchLimit,
      hasApiKey: !!r.hasApiKey,
    }
    setSharedCfg(cfg)
    setCfgOn(cfg.enabled)
    setCfgDraft({ baseUrl: cfg.baseUrl, apiKey: '', sessionPrefix: cfg.sessionPrefix, searchLimit: cfg.searchLimit })
  }

  /** 开关：打开只展开表单；关闭立即落库（关闭无需连通验证）。 */
  const toggleShared = async (next: boolean) => {
    setCfgOn(next)
    setCfgMsg(null)
    setCfgError(null)
    if (next) return // 打开＝待填写，保存并启用后才真正生效
    if (!sharedCfg) return
    setCfgBusy(true)
    const r = await saveSharedMemoryConfig(cfgInput(false))
    setCfgBusy(false)
    if (r.ok) {
      applySaved(r)
      setCfgMsg(r.message || '已关闭共享记忆')
    } else {
      setCfgOn(true)
      setCfgError(r.error || '关闭失败')
    }
  }

  /** 保存并启用：服务端先做连通性验证，验证失败不落库。 */
  const saveCfg = async () => {
    if (cfgBusy) return
    setCfgBusy(true)
    setCfgError(null)
    setCfgMsg(null)
    const r = await saveSharedMemoryConfig(cfgInput(true))
    setCfgBusy(false)
    if (r.ok) {
      applySaved(r)
      setCfgMsg(r.message || '已保存并启用')
    } else {
      setCfgError(r.error || '保存失败')
    }
  }

  /** 只测试连通性，不保存。 */
  const testCfg = async () => {
    if (cfgBusy) return
    setCfgBusy(true)
    setCfgError(null)
    setCfgMsg(null)
    const r = await testSharedMemory(cfgInput(false))
    setCfgBusy(false)
    if (r.ok) setCfgMsg(r.message || '连接正常')
    else setCfgError(r.error || '连接失败')
  }

  const remove = async (uri: string) => {
    if (!window.confirm('确定删除这条共享记忆？此操作不可撤销。')) return
    const result = await deleteSharedMemory(uri)
    if (!result.ok) {
      setSharedError(result.error || '删除失败（已降级只读）')
      return
    }
    setHits((prev) => prev.filter((h) => h.uri !== uri))
  }

  const renderEditor = (
    file: FileKind,
    title: string,
    path: string,
    editor: FileEditor,
  ) => {
    const key = file === 'user' ? 'user-profile' : 'longterm'
    const bytes = utf8Bytes(editor.draft)
    const over = editor.maxBytes > 0 && bytes > editor.maxBytes
    return (
      <section className="settings-memory__card">
        <div className="settings-memory__head">
          <span className="settings-memory__title">{title}</span>
          <span className={`settings-memory__meta ${over ? 'settings-memory__meta--over' : ''}`}>
            {editor.error
              ? '加载失败'
              : editor.loaded
                ? `${formatBytes(bytes)} / ${formatBytes(editor.maxBytes)}${dirty(editor) ? ' · 未保存' : ''}`
                : '加载中…'}
          </span>
        </div>
        <p className="settings-memory__path">{path}</p>
        {editor.error ? (
          <p className="settings-error">
            {editor.error}
            <button type="button" className="settings-btn" onClick={() => retry(file)}>重试</button>
          </p>
        ) : (
          <textarea
            className="settings-memory__area"
            value={editor.draft}
            placeholder={file === 'user' ? '用户画像：称呼、职业/角色、语言与交互偏好…' : '长期记忆：每条一行完整自包含的陈述句…'}
            onChange={(e) => setterOf(file)((prev) => ({ ...prev, draft: e.target.value }))}
            disabled={!editor.loaded}
          />
        )}
        {saveError[key] && <p className="settings-error">{saveError[key]}</p>}
        <div className="settings-memory__actions">
          <button
            type="button"
            className="settings-btn settings-btn--primary"
            disabled={!editor.loaded || !!editor.error || !dirty(editor) || over}
            onClick={() => void save(file, editor.draft, setterOf(file))}
          >
            保存
          </button>
          <button
            type="button"
            className="settings-btn"
            disabled={!dirty(editor)}
            onClick={() => setterOf(file)((prev) => ({ ...prev, draft: prev.baseline }))}
          >
            还原
          </button>
          {savedFlash[key] && <span className="settings-ok">已保存，下一轮对话即时生效</span>}
        </div>
      </section>
    )
  }

  return (
    <div className="settings-tab settings-memory">
      <p className="settings-hint">本机记忆在对话中即时注入（每请求读取），此处修改保存后无需重启。</p>
      {renderEditor('user', '用户画像', '~/.himate/USER.md', user)}
      {renderEditor('longterm', '长期记忆', '~/.himate/MEMORY.md', longterm)}

      <section className="settings-memory__card">
        <div className="settings-memory__head">
          <span className="settings-memory__title">折叠摘要模型</span>
          <span className="settings-memory__meta">
            {summaryFlash ? '已保存' : summaryProfileId ? '界面已设置' : '跟随会话主模型'}
          </span>
        </div>
        <p className="settings-memory__path">
          会话记忆折叠（自动压缩）用轻量快模型跑摘要，避免占用会话主模型导致回合卡顿。保存后下一回合生效。
        </p>
        <div className="settings-field">
          <span>摘要模型档案</span>
          <select
            value={summaryProfileId}
            disabled={summaryBusy}
            onChange={(e) => void saveSummaryProfile(e.target.value)}
          >
            <option value="">跟随会话主模型（默认）</option>
            {summaryProfiles.map((p) => (
              <option key={p.id} value={p.id}>
                {p.name}
                {p.model ? ` · ${p.model}` : ''}
              </option>
            ))}
          </select>
        </div>
        {summaryError && <p className="settings-memory__path">⚠ {summaryError}</p>}
      </section>

      <section className="settings-memory__card">
        <div className="settings-memory__head">
          <span className="settings-memory__title">团队共享记忆</span>
          <button
            type="button"
            role="switch"
            aria-checked={cfgOn}
            data-tip={sharedCfg?.enabled ? '已启用（点击可关闭）' : '未启用（点击进入配置）'}
            className={`settings-switch ${cfgOn ? 'settings-switch--on' : ''}`}
            onClick={() => void toggleShared(!cfgOn)}
            aria-label="共享记忆开关"
          >
            <span className="settings-switch__track">
              <span className="settings-switch__thumb" />
            </span>
            <span className="settings-switch__label">
              {cfgBusy
                ? '处理中…'
                : sharedCfg?.enabled
                  ? '已启用'
                  : cfgOn
                    ? '待启用'
                    : '未启用'}
            </span>
          </button>
        </div>
        <p className="settings-memory__path">
          Provider：OpenViking · 配置存于本机 SQLite（{sharedCfg?.source === 'env' ? '当前来自环境变量默认值' : sharedCfg?.source === 'db' ? '当前来自界面保存' : '尚未配置'}）· 保存后立即生效
        </p>

        {cfgOn && (
          <div className="settings-shared__form">
            <label className="settings-field">
              <span>服务地址</span>
              <input
                value={cfgDraft.baseUrl}
                placeholder="http://10.16.11.90:1933"
                onChange={(e) => setCfgDraft((p) => ({ ...p, baseUrl: e.target.value }))}
              />
            </label>
            <label className="settings-field">
              <span>API Key</span>
              <input
                type="password"
                value={cfgDraft.apiKey}
                placeholder={sharedCfg?.hasApiKey ? '已保存（留空表示不修改）' : '无鉴权可留空'}
                onChange={(e) => setCfgDraft((p) => ({ ...p, apiKey: e.target.value }))}
              />
            </label>
            <div className="settings-shared__row">
              <label className="settings-field">
                <span>会话前缀</span>
                <input
                  value={cfgDraft.sessionPrefix}
                  placeholder="himate"
                  onChange={(e) => setCfgDraft((p) => ({ ...p, sessionPrefix: e.target.value }))}
                />
              </label>
              <label className="settings-field settings-field--narrow">
                <span>检索条数</span>
                <input
                  type="number"
                  min={1}
                  max={20}
                  value={cfgDraft.searchLimit}
                  onChange={(e) => setCfgDraft((p) => ({ ...p, searchLimit: Number(e.target.value) || 1 }))}
                />
              </label>
            </div>
            <div className="settings-memory__actions">
              <button type="button" className="settings-btn settings-btn--primary" disabled={cfgBusy || !cfgDraft.baseUrl.trim()} onClick={() => void saveCfg()}>
                {sharedCfg?.enabled ? '保存修改' : '保存并启用'}
              </button>
              <button type="button" className="settings-btn" disabled={cfgBusy || !cfgDraft.baseUrl.trim()} onClick={() => void testCfg()}>
                测试连接
              </button>
            </div>
            {cfgError && <p className="settings-error">{cfgError}</p>}
            {cfgMsg && <p className="settings-ok">{cfgMsg}</p>}
          </div>
        )}

        {!cfgOn && sharedCfg?.enabled && (
          <p className="settings-hint">共享记忆已关闭，打开开关后可继续检索。</p>
        )}

        {cfgOn && sharedCfg?.enabled && (
          <>
            <div className="settings-memory__search">
              <input
                value={query}
                placeholder="检索团队记忆关键词…"
                onChange={(e) => setQuery(e.target.value)}
                onKeyDown={(e) => {
                  // 中文输入法选词确认也是 Enter，isComposing 时不触发检索
                  if (e.key === 'Enter' && !e.nativeEvent.isComposing) void runSearch()
                }}
              />
              <button type="button" className="settings-btn" disabled={!query.trim() || searching} onClick={() => void runSearch()}>
                {searching ? '检索中…' : '检索'}
              </button>
            </div>
            {sharedError && <p className="settings-error">{sharedError}</p>}
            <ul className="settings-memory__hits">
              {hits.map((h) => (
                <li key={h.uri} className="settings-memory__hit">
                  <div className="settings-memory__hit-main">
                    <span className="settings-memory__score">{h.score.toFixed(2)}</span>
                    <span className="settings-memory__abstract">{h.abstract}</span>
                  </div>
                  <button type="button" className="settings-btn settings-btn--danger" onClick={() => void remove(h.uri)}>
                    删除
                  </button>
                </li>
              ))}
              {!hits.length && !searching && !sharedError && (
                <li className="settings-hint">输入关键词检索；服务不可用时自动降级只读。</li>
              )}
            </ul>
          </>
        )}
      </section>
    </div>
  )
}
