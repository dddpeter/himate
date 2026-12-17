import { useCallback, useEffect, useRef, useState } from 'react'
import { fetchSkills, installSkill, rescanSkills, setDefaultSkills, setSkillEnabled } from '../../api/client'
import { Icon } from '../Chat/Sidebar'
import type { SkillItem } from '../../types'

/**
 * Skill Tab（PLAN-V3 R4）：列出已安装技能，逐个开关启停，支持重新扫描目录。
 *
 * <p>技能清单由后端每请求注入 system prompt，改动保存后下一轮对话生效；
 * 这里只做状态展示与写操作，不做本地缓存（重扫/启停后都回读服务端结果）。
 */
export default function SettingsSkillTab() {
  const [skills, setSkills] = useState<SkillItem[] | null>(null)
  const [loadError, setLoadError] = useState<string | null>(null)
  const [busy, setBusy] = useState<string | null>(null)
  const [msg, setMsg] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [overwrite, setOverwrite] = useState(false)
  const [installing, setInstalling] = useState(false)
  const [installRoot, setInstallRoot] = useState<string | null>(null)
  const [defaults, setDefaults] = useState<string[]>([])
  const [defaultQuery, setDefaultQuery] = useState('')
  const fileRef = useRef<HTMLInputElement | null>(null)

  /** 默认技能列表未搜索时的预览条数（全量列表太长，靠搜索触达其余） */
  const DEFAULTS_PREVIEW_LIMIT = 12

  const load = useCallback(async () => {
    const data = await fetchSkills()
    if (!data) {
      setLoadError('加载失败：无法连接后端服务')
      setSkills([])
      return
    }
    setLoadError(null)
    setSkills(data.skills)
    setDefaults(data.defaults ?? [])
    if (data.roots?.length) {
      const hit = data.roots.find((r) => r.replace(/\\/g, '/').endsWith('.himate/skills'))
      if (hit) setInstallRoot(hit)
    }
  }, [])

  useEffect(() => {
    void load()
  }, [load])

  const toggle = async (skill: SkillItem) => {
    if (busy) return
    setBusy(skill.name)
    setError(null)
    setMsg(null)
    const r = await setSkillEnabled(skill.name, !skill.enabled)
    setBusy(null)
    if (!r.ok) {
      setError(r.error || '操作失败')
      return
    }
    // 用服务端返回的启停状态局部更新，其余字段保持不变
    setSkills((prev) => (prev || []).map((s) =>
      s.name === skill.name ? { ...s, enabled: r.enabled ?? !skill.enabled } : s))
    setMsg(r.message || '已更新')
  }

  const rescan = async () => {
    if (busy) return
    setBusy('__rescan__')
    setError(null)
    setMsg(null)
    const r = await rescanSkills()
    setBusy(null)
    if (!r.ok) {
      setError(r.error || '重扫失败')
      return
    }
    if (r.skills) setSkills(r.skills)
    setMsg(r.message || '已重新扫描')
  }

  const upload = async (file: File | null) => {
    if (!file || installing) return
    setInstalling(true)
    setError(null)
    setMsg(null)
    const r = await installSkill(file, overwrite)
    setInstalling(false)
    if (fileRef.current) fileRef.current.value = ''
    if (!r.ok) {
      setError(r.error || '安装失败')
      return
    }
    if (r.skills) setSkills(r.skills)
    if (r.installRoot) setInstallRoot(r.installRoot)
    const name = r.installed?.name
    const files = r.installed?.files?.length ?? 0
    setMsg(name ? `已安装技能「${name}」${files ? `（${files} 个文件）` : ''}，下一轮对话生效` : r.message || '已安装')
  }

  const activeCount = (skills || []).filter((s) => s.enabled).length

  /** 搜索过滤：名称或描述包含关键字（不区分大小写）的启用技能 */
  const enabledSkills = (skills || []).filter((s) => s.enabled)
  const q = defaultQuery.trim().toLowerCase()
  const filteredSkills = q
    ? enabledSkills.filter((s) =>
        s.name.toLowerCase().includes(q) || (s.description || '').toLowerCase().includes(q))
    : enabledSkills
  // 未搜索时只预览前一段，技能太多避免整屏铺满；其余靠搜索触达
  const previewSkills = q ? filteredSkills : filteredSkills.slice(0, DEFAULTS_PREVIEW_LIMIT)
  const hiddenCount = filteredSkills.length - previewSkills.length

  /** 勾选/取消默认技能：即时保存（服务端持久化，下一轮对话生效） */
  const toggleDefault = async (name: string) => {
    if (busy) return
    setBusy('__default__')
    setError(null)
    setMsg(null)
    const next = defaults.includes(name) ? defaults.filter((d) => d !== name) : [...defaults, name]
    const r = await setDefaultSkills(next)
    setBusy(null)
    if (!r.ok) {
      setError(r.error || '保存失败')
      return
    }
    setDefaults(r.defaults ?? next)
    setMsg(r.message || '已更新默认技能')
  }

  return (
    <div className="settings-tab settings-skill">
      <div className="settings-skill__bar">
        <span className="settings-memory__meta">
          {skills === null
            ? '加载中…'
            : `共 ${skills.length} 个 · 启用 ${activeCount} 个`}
        </span>
        <button
          type="button"
          className="settings-btn"
          disabled={busy !== null}
          onClick={() => void rescan()}
        >
          {busy === '__rescan__' ? '扫描中…' : '重新扫描'}
        </button>
      </div>
      <p className="settings-hint">
        目录：~/.agents/skills、~/.himate/skills。禁用的技能不进入对话提示，也不可被模型加载；保存后下一轮对话生效。
      </p>

      <div className="settings-skill__defaults">
        <p className="settings-skill__defaults-title">
          默认技能（新会话自动套用）{defaults.length > 0 && ` · 已选 ${defaults.length}`}
        </p>
        <p className="settings-hint">
          勾选后，用户发送消息<b>未指定技能</b>时自动注入这些技能全文；用户显式指定技能时以指定为准。
          勾选即时保存，下一轮对话生效。
        </p>
        {defaults.length > 0 && (
          <div className="settings-skill__defaults-selected">
            {defaults.map((name) => (
              <button
                key={name}
                type="button"
                className="settings-mcp__badge settings-mcp__badge--on"
                data-tip="点击移除该默认技能"
                disabled={busy !== null}
                onClick={() => void toggleDefault(name)}
              >
                {name} <Icon.X />
              </button>
            ))}
          </div>
        )}
        <input
          type="search"
          className="settings-skill__defaults-search"
          placeholder="搜索技能名称或描述…"
          value={defaultQuery}
          onChange={(e) => setDefaultQuery(e.target.value)}
        />
        <div className="settings-skill__defaults-list">
          {previewSkills.map((s) => {
            const on = defaults.includes(s.name)
            return (
              <button
                key={s.name}
                type="button"
                className={`settings-skill-card${on ? ' settings-skill-card--on' : ''}`}
                data-tip={s.description || s.name}
                disabled={busy !== null}
                onClick={() => void toggleDefault(s.name)}
              >
                <span className="settings-skill-card__name">{on && <><Icon.Check /> </>}{s.name}</span>
                {s.description && (
                  <span className="settings-skill-card__desc">{s.description}</span>
                )}
              </button>
            )
          })}
          {skills && enabledSkills.length > 0 && !filteredSkills.length && (
            <span className="settings-hint">没有匹配「{defaultQuery.trim()}」的启用技能。</span>
          )}
          {hiddenCount > 0 && (
            <span className="settings-hint settings-skill__defaults-more">
              还有 {hiddenCount} 个技能未展示，输入关键字搜索…
            </span>
          )}
          {skills && !enabledSkills.length && (
            <span className="settings-hint">暂无启用中的技能可勾选。</span>
          )}
        </div>
      </div>

      <div className="settings-skill__install">
        <input
          ref={fileRef}
          type="file"
          accept=".zip,.md,.markdown"
          className="settings-skill__file"
          disabled={installing}
          onChange={(e) => void upload(e.target.files?.[0] || null)}
        />
        <button
          type="button"
          className="settings-btn settings-btn--primary"
          disabled={installing || busy !== null}
          onClick={() => fileRef.current?.click()}
        >
          {installing ? '安装中…' : '上传安装'}
        </button>
        <label className="settings-mcp__check">
          <input
            type="checkbox"
            checked={overwrite}
            disabled={installing}
            onChange={(e) => setOverwrite(e.target.checked)}
          />
          覆盖同名技能
        </label>
      </div>
      <p className="settings-hint settings-skill__install-hint">
        支持技能目录打包的 <code>.zip</code>（含 SKILL.md，可带 references/scripts）或单个 <code>SKILL.md</code>；
        安装到 {installRoot ? <code>{installRoot}</code> : <code>~/.himate/skills</code>} 后立即重扫生效。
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
        {(skills || []).map((s) => (
          // 描述不再内联铺开（太长）：整行 hover 由 title tooltip 显示全文
          <li
            key={s.name}
            className={`settings-skill__item ${s.enabled ? '' : 'settings-skill__item--off'}`}
            data-tip={s.description || '（无描述）'}
          >
            <div className="settings-skill__head">
              <span className="settings-skill__name">{s.name}</span>
              <span className="settings-skill__source">{s.source}</span>
              <button
                type="button"
                role="switch"
                aria-checked={s.enabled}
                aria-label={`${s.name} 技能开关`}
                className={`settings-switch settings-switch--sm ${s.enabled ? 'settings-switch--on' : ''}`}
                disabled={busy !== null}
                onClick={() => void toggle(s)}
              >
                <span className="settings-switch__track">
                  <span className="settings-switch__thumb" />
                </span>
                <span className="settings-switch__label">
                  {busy === s.name ? '…' : s.enabled ? '启用' : '禁用'}
                </span>
              </button>
            </div>
          </li>
        ))}
        {skills && !skills.length && !loadError && (
          <li className="settings-hint">
            暂无技能。把含 SKILL.md 的目录放进 ~/.agents/skills 或 ~/.himate/skills 后点「重新扫描」。
          </li>
        )}
      </ul>
    </div>
  )
}