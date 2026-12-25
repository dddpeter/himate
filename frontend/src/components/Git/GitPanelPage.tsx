import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import {
  fetchGitPanel,
  fetchGitDiff,
  generateGitCommitMessage,
  gitStageFiles,
  gitCommitStaged,
  gitPushBranch,
} from '../../api/client'
import type { GitActionResult, GitDiffData, GitFileEntry, GitPanelData } from '../../types'
import './GitPanelPage.scss'

/**
 * Git 面板页（PLAN-GIT-PANEL）：工作区状态 / 提交历史 / diff 预览的常驻视图。
 *
 * <p>入口在聊天顶栏的终端图标之后，只有会话归属目录是 git 仓库时才出现（后端 {@code /git/repo} 探测）。
 *
 * <p><b>安全口径</b>：写操作由用户在本页模态窗口里亲手触发，窗口即人工确认闸；
 * 硬拒条件（敏感文件、大文件、二进制、空暂存区、路径穿越）全在后端拦，前端只负责把
 * 拒绝原因原样显示出来，不自己判一遍——两处各判一份迟早不一致。
 *
 * <p><b>数据流</b>：面板一次拉齐（branch + 三组文件 + 提交历史）；diff 点开某个文件才拉。
 * 会话归属项目时后端按项目目录定位仓库，未归属则用全局默认目录。
 */

interface Props {
  /** 当前会话 id：后端据此解析项目目录（未归属项目时用全局默认） */
  sessionId?: string
  /** 嵌入右侧 dock 的紧凑形态：去页头/装饰线、分组降级为标题行 + 分隔线、圆角只剩两层。
   *  整页形态（默认）一行未改——diff 在窄栏里几乎不可读，整页仍作为「展开」出口保留。 */
  embedded?: boolean
  /** 整页形态的侧栏开关（embedded 形态不需要） */
  onToggleSidebar?: () => void
  sidebarToggleLabel?: string
  /** embedded 形态的「展开到整页」出口 */
  onExpand?: () => void
}

/** 文件状态字母 → 语义类名（着色用）：增绿、删红、改琥珀、其余中性。 */
function statusClass(status: string): string {
  switch (status) {
    case 'A':
      return 'git-file__status--add'
    case 'D':
      return 'git-file__status--del'
    case 'M':
      return 'git-file__status--mod'
    case 'R':
    case 'C':
      return 'git-file__status--move'
    case 'U':
      return 'git-file__status--conflict'
    default:
      return 'git-file__status--other'
  }
}

/** 取文件路径的最后一段（界面窄，完整路径放 title 里）。 */
function baseName(path: string): string {
  const i = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'))
  return i >= 0 ? path.slice(i + 1) : path
}

/**
 * git 的 `%ar` 是英文相对时间（"2 days ago" / "3 weeks ago"），直接塞进 300px 的窄栏
 * 会吃掉大半个标题。这里压成中文短格式，长度稳定在 2-5 个字。
 *
 * 只做展示压缩，排序与语义仍由 git 决定；无法识别的输入原样返回，不猜。
 */
function shortWhen(when: string): string {
  const m = when.trim().match(/^(\d+)\s+(second|minute|hour|day|week|month|year)s?\s+ago$/i)
  if (!m) {
    // 特例：git 对刚提交的显示 "now"
    if (/^now$/i.test(when.trim())) return '刚刚'
    return when
  }
  const n = Number(m[1])
  switch (m[2].toLowerCase()) {
    case 'second':
      return '刚刚'
    case 'minute':
      return `${n} 分钟前`
    case 'hour':
      return `${n} 小时前`
    case 'day':
      return `${n} 天前`
    case 'week':
      return `${n} 周前`
    case 'month':
      return `${n} 个月前`
    default:
      return `${n} 年前`
  }
}

/** 取文件所在目录（末尾带 /），根目录文件返回空串。 */
function dirName(path: string): string {
  const i = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'))
  return i > 0 ? path.slice(0, i + 1) : ''
}

export default function GitPanelPage({
  sessionId,
  embedded = false,
  onToggleSidebar,
  sidebarToggleLabel,
  onExpand,
}: Props) {
  const [panel, setPanel] = useState<GitPanelData | null>(null)
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState<string | null>(null)
  /** 勾选的文件（key=staged|unstaged 前缀 + 路径，避免同名文件在两组里冲突） */
  const [checked, setChecked] = useState<Set<string>>(new Set())
  /** 展开中的文件 → 其 diff（点开才拉） */
  const [expanded, setExpanded] = useState<string | null>(null)
  const [diffData, setDiffData] = useState<GitDiffData | null>(null)
  const [diffLoading, setDiffLoading] = useState(false)
  /** diff 请求序号：只认最后一次发出的响应，防连点时旧响应覆盖新内容 */
  const diffSeq = useRef(0)
  /** 面板刷新序号：同上，防切会话/连点刷新时旧仓库数据回填 */
  const loadSeq = useRef(0)
  /** 模态：commit / push；null=不显示 */
  const [modal, setModal] = useState<'commit' | 'push' | null>(null)
  const [commitMessage, setCommitMessage] = useState('')
  /** 自动生成提交信息进行中（独立于 busy：不阻塞其它按钮，也不影响关闭模态的判定） */
  const [genLoading, setGenLoading] = useState(false)
  const [busy, setBusy] = useState(false)
  const [toast, setToast] = useState<{ kind: 'ok' | 'err'; text: string } | null>(null)

  const load = useCallback(
    async (keepExpanded = false) => {
      const seq = ++loadSeq.current
      setLoading(true)
      const data = await fetchGitPanel(sessionId)
      // 会话切换 / 连点刷新时，先发的请求可能后到：只认最后一次，否则面板会闪现上一个仓库的数据
      if (seq !== loadSeq.current) return
      setPanel(data)
      setError(data.ok ? null : (data.error ?? '读取仓库失败'))
      setLoading(false)
      if (!keepExpanded) {
        setExpanded(null)
        setDiffData(null)
      }
      // 勾选状态随文件清单刷新：已不存在的条目要摘掉，否则提交时会带上无效路径
      setChecked((prev) => {
        if (prev.size === 0) return prev
        const alive = new Set<string>()
        for (const e of data.staged) alive.add(`staged:${e.path}`)
        for (const e of data.unstaged) alive.add(`unstaged:${e.path}`)
        for (const p of data.untracked) alive.add(`unstaged:${p}`)
        const next = new Set<string>()
        for (const k of prev) if (alive.has(k)) next.add(k)
        return next
      })
    },
    [sessionId],
  )

  useEffect(() => {
    void load()
  }, [load])

  /**
   * 模态的键盘出口：ESC 关闭、打开时把焦点送进对话框。
   * 项目里所有模态都这么写（DirectoryPickerDialog / Lightbox），没有键盘出口对
   * 纯键盘用户等于关不掉的遮罩。busy 期间不给关——请求在飞，关掉只会让人以为没执行。
   */
  const commitInputRef = useRef<HTMLTextAreaElement | null>(null)
  useEffect(() => {
    if (!modal) return
    if (modal === 'commit') commitInputRef.current?.focus()
    const onKey = (e: KeyboardEvent) => {
      if (e.key !== 'Escape') return
      if (busy) return
      setModal(null)
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [modal, busy])

  /** toast 自动消失（3.5s）：不打断操作，但要让结果看得见。 */
  const toastTimer = useRef<number | null>(null)
  const showToast = useCallback((kind: 'ok' | 'err', text: string) => {
    setToast({ kind, text })
    if (toastTimer.current) window.clearTimeout(toastTimer.current)
    toastTimer.current = window.setTimeout(() => setToast(null), 3500)
  }, [])
  useEffect(
    () => () => {
      if (toastTimer.current) window.clearTimeout(toastTimer.current)
    },
    [],
  )

  /** 暂存区条目（已暂存组）；未暂存组 = unstaged + untracked 合并展示。 */
  const stagedCount = panel?.staged.length ?? 0
  const workingFiles = useMemo<GitFileEntry[]>(() => {
    if (!panel) return []
    const list: GitFileEntry[] = [...panel.unstaged]
    for (const p of panel.untracked) list.push({ path: p, status: '?' })
    return list
  }, [panel])
  const conflictCount = panel?.conflicts.length ?? 0
  const newCount = panel?.untracked.length ?? 0

  const toggleCheck = (group: 'staged' | 'unstaged', path: string) => {
    const key = `${group}:${path}`
    setChecked((prev) => {
      const next = new Set(prev)
      if (next.has(key)) next.delete(key)
      else next.add(key)
      return next
    })
  }

  const checkAll = (group: 'staged' | 'unstaged', paths: string[], on: boolean) => {
    setChecked((prev) => {
      const next = new Set(prev)
      for (const p of paths) {
        const key = `${group}:${p}`
        if (on) next.add(key)
        else next.delete(key)
      }
      return next
    })
  }

  /** 该分组已勾选数量（批量按钮上的计数与禁用态）。 */
  const checkedIn = (group: 'staged' | 'unstaged') =>
    [...checked].filter((k) => k.startsWith(`${group}:`)).length

  /** 该分组是否整组已勾选（决定「全选 / 取消全选」文案）。 */
  const allChecked = (group: 'staged' | 'unstaged', paths: string[]) =>
    paths.length > 0 && paths.every((p) => checked.has(`${group}:${p}`))

  /**
   * 反选：组内已勾选的取消、未勾选的勾上。
   *
   * <p>只在该组文件集合内翻转，集合外的选择（另一组、已消失的文件）原样保留——
   * 反选是「把这批文件倒过来」，不是「清空重来」。
   */
  const invertCheck = (group: 'staged' | 'unstaged', paths: string[]) => {
    setChecked((prev) => {
      const next = new Set(prev)
      for (const p of paths) {
        const key = `${group}:${p}`
        if (next.has(key)) next.delete(key)
        else next.add(key)
      }
      return next
    })
  }

  /**
   * 点开文件才拉 diff：同一文件再点收起。scope 由它所在的分组决定。
   *
   * <p>响应必须对号入座：连点两个文件时，先发的请求可能后到，直接 setDiffData 会让 A 的内容
   * 显示在 B 的标题下。用请求序号做闸，只认最后一次发出的那次响应。
   */
  const toggleDiff = async (group: 'staged' | 'unstaged', path: string) => {
    const key = `${group}:${path}`
    if (expanded === key) {
      setExpanded(null)
      setDiffData(null)
      return
    }
    const seq = ++diffSeq.current
    setExpanded(key)
    setDiffData(null)
    setDiffLoading(true)
    const data = await fetchGitDiff(sessionId, path, group)
    if (seq !== diffSeq.current) return
    setDiffData(data)
    setDiffLoading(false)
  }

  /** 勾选文件 → 暂存 / 取消暂存。 */
  const applyStage = async (mode: 'stage' | 'unstage') => {
    const group = mode === 'stage' ? 'unstaged' : 'staged'
    const files = [...checked]
      .filter((k) => k.startsWith(`${group}:`))
      .map((k) => k.slice(group.length + 1))
    if (files.length === 0) {
      showToast('err', mode === 'stage' ? '先勾选要暂存的文件' : '先勾选要取消暂存的文件')
      return
    }
    setBusy(true)
    const res = await gitStageFiles(sessionId, files, mode)
    setBusy(false)
    if (res.ok) {
      showToast('ok', mode === 'stage' ? `已暂存 ${files.length} 个文件` : `已取消暂存 ${files.length} 个文件`)
      setChecked(new Set())
      await load()
    } else {
      showToast('err', res.error ?? '操作失败')
    }
  }

  /** 提交（模态窗口里的按钮）。 */
  const doCommit = async () => {
    if (!commitMessage.trim()) {
      showToast('err', '提交信息不能为空')
      return
    }
    setBusy(true)
    const res: GitActionResult = await gitCommitStaged(sessionId, commitMessage.trim())
    setBusy(false)
    if (res.ok) {
      setModal(null)
      setCommitMessage('')
      showToast('ok', `已提交 ${res.sha ?? ''}`.trim())
      await load()
    } else {
      showToast('err', res.error ?? '提交失败')
    }
  }

  /** 自动生成提交信息：后端读暂存区交给默认模型写一条；失败仅提示，不覆盖已写内容。 */
  const autoMessage = async () => {
    setGenLoading(true)
    const res = await generateGitCommitMessage(sessionId)
    setGenLoading(false)
    if (res.ok && res.message) {
      setCommitMessage(res.message)
    } else {
      showToast('err', res.error ?? '生成提交信息失败')
    }
  }

  /** 提交并推送：先提交，再把提交结果告诉人后推送；提交成功但推送失败时拆开说清楚。 */
  const doCommitPush = async () => {
    if (!commitMessage.trim()) {
      showToast('err', '提交信息不能为空')
      return
    }
    setBusy(true)
    const res = await gitCommitStaged(sessionId, commitMessage.trim())
    if (!res.ok) {
      setBusy(false)
      showToast('err', res.error ?? '提交失败')
      return
    }
    const push = await gitPushBranch(sessionId)
    setBusy(false)
    setModal(null)
    setCommitMessage('')
    if (push.ok) {
      showToast('ok', `已提交 ${res.sha ?? ''} 并推送 ${push.branch ?? ''} → ${push.remote ?? 'origin'}`.trim())
    } else {
      // 提交已经进了历史：推送失败不是整体失败，文案必须把两件事拆开
      showToast('err', `已提交 ${res.sha ?? ''}，但推送失败：${push.error ?? '未知原因'}`)
    }
    await load()
  }

  /** 推送（模态窗口里的按钮）。 */
  const doPush = async () => {
    setBusy(true)
    const res = await gitPushBranch(sessionId)
    setBusy(false)
    if (res.ok) {
      setModal(null)
      showToast('ok', `已推送 ${res.branch ?? ''} → ${res.remote ?? 'origin'}`.trim())
      await load()
    } else {
      showToast('err', res.error ?? '推送失败')
    }
  }

  // ==================== 渲染 ====================

  const header = embedded ? (
    /* embedded：dock 已有视图切换段，这里只留一排动作，不再重复标题与侧栏开关 */
    <header className="git-page__header git-page__header--embedded">
      <span className="git-page__embedded-label" data-tip={panel?.repoPath}>
        {panel?.branch || (loading ? '读取中…' : 'Git')}
      </span>
      <div className="git-page__actions">
        <button
          type="button"
          className={`git-iconbtn${loading ? ' git-iconbtn--busy' : ''}`}
          onClick={() => void load()}
          disabled={loading}
          title="刷新仓库状态"
          aria-label="刷新仓库状态"
        >
          <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
            <path d="M21 12a9 9 0 1 1-2.6-6.4" />
            <polyline points="21 3 21 9 15 9" />
          </svg>
        </button>
        {onExpand && (
          <button
            type="button"
            className="git-iconbtn"
            onClick={onExpand}
            title="展开到整页"
            aria-label="展开到整页"
          >
            <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
              <path d="M9 4H4v5" />
              <path d="M15 20h5v-5" />
              <path d="M20 9V4h-5" />
              <path d="M4 15v5h5" />
            </svg>
          </button>
        )}
        <button
          type="button"
          className="git-btn"
          onClick={() => setModal('push')}
          disabled={!panel?.ok || !panel?.branch}
          data-tip={!panel?.branch ? '游离 HEAD 或未读到分支' : '推送当前分支'}
        >
          推送{panel?.ahead ? ` ↑${panel.ahead}` : ''}
        </button>
        <button
          type="button"
          className="git-btn git-btn--primary"
          onClick={() => setModal('commit')}
          disabled={stagedCount === 0}
          data-tip={stagedCount === 0 ? '暂存区为空' : '提交暂存区'}
        >
          提交{stagedCount > 0 ? ` (${stagedCount})` : ''}
        </button>
      </div>
    </header>
  ) : (
    <>
      <header className="git-page__header">
        <button
          type="button"
          className="chat-header__menu"
          onClick={onToggleSidebar}
          data-tip={sidebarToggleLabel}
          aria-label={sidebarToggleLabel}
        >
          <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round">
            <line x1="3" y1="6" x2="21" y2="6" /><line x1="3" y1="12" x2="21" y2="12" /><line x1="3" y1="18" x2="21" y2="18" />
          </svg>
        </button>
        <h1 className="git-page__title">Git</h1>
        <div className="git-page__actions">
          <button
            type="button"
            className={`git-iconbtn${loading ? ' git-iconbtn--busy' : ''}`}
            onClick={() => void load()}
            disabled={loading}
            title="刷新仓库状态"
            aria-label="刷新仓库状态"
          >
            <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
              <path d="M21 12a9 9 0 1 1-2.6-6.4" />
              <polyline points="21 3 21 9 15 9" />
            </svg>
          </button>
          <button
            type="button"
            className="git-btn"
            onClick={() => setModal('push')}
            disabled={!panel?.ok || !panel?.branch}
            data-tip={!panel?.branch ? '游离 HEAD 或未读到分支' : '推送当前分支'}
          >
            推送{panel?.ahead ? ` ↑${panel.ahead}` : ''}
          </button>
          <button
            type="button"
            className="git-btn git-btn--primary"
            onClick={() => setModal('commit')}
            disabled={stagedCount === 0}
            data-tip={stagedCount === 0 ? '暂存区为空' : '提交暂存区'}
          >
            提交{stagedCount > 0 ? ` (${stagedCount})` : ''}
          </button>
        </div>
      </header>
      <div className="git-page__rule" />
    </>
  )

  return (
    <div className={`git-page${embedded ? ' git-page--embedded' : ''}`}>
      {header}

      <div className="git-page__body">
        {loading && !panel && <div className="git-hint">正在读取仓库…</div>}

        {!loading && error && (
          <div className="git-empty">
            <svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.7" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
              <circle cx="6" cy="6" r="2.2" />
              <circle cx="6" cy="18" r="2.2" />
              <circle cx="18" cy="9" r="2.2" />
              <path d="M6 8.2v7.6" />
              <path d="M18 11.2v1.3a3.5 3.5 0 0 1-3.5 3.5H8.2" />
            </svg>
            <p className="git-empty__title">{error}</p>
            <small>
              会话归属项目时按项目目录定位仓库；未归属则用「设置 → 本地工具」的默认目录。
              也可以直接告诉会话要操作哪个仓库。
            </small>
          </div>
        )}

        {panel?.ok && (
          <>
            {/* 仓库概览：分支 / 上游 / 领先落后 / 变更统计 / 路径 */}
            <section className="git-overview" aria-label="仓库概览">
              <div className="git-overview__row">
                <span className="git-overview__branch">
                  <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
                    <circle cx="6" cy="6" r="2.2" />
                    <circle cx="6" cy="18" r="2.2" />
                    <circle cx="18" cy="9" r="2.2" />
                    <path d="M6 8.2v7.6" />
                    <path d="M18 11.2v1.3a3.5 3.5 0 0 1-3.5 3.5H8.2" />
                  </svg>
                  <span className="git-branch__name">{panel.branch ?? '(游离 HEAD)'}</span>
                </span>
                {panel.upstream && <span className="git-branch__upstream">→ {panel.upstream}</span>}
                {!!panel.ahead && <span className="git-chip git-chip--ai">领先 {panel.ahead}</span>}
                {!!panel.behind && <span className="git-chip git-chip--warn">落后 {panel.behind}</span>}
                <span className="git-branch__path" title={panel.repoPath}>{panel.repoPath}</span>
              </div>
              <div className="git-overview__row git-overview__row--stats">
                <span className="git-stat git-stat--staged"><b>{stagedCount}</b> 已暂存</span>
                <span className="git-stat"><b>{panel.unstaged.length}</b> 已修改</span>
                <span className="git-stat git-stat--new"><b>{newCount}</b> 新文件</span>
                {conflictCount > 0 && (
                  <span className="git-stat git-stat--conflict"><b>{conflictCount}</b> 冲突</span>
                )}
              </div>
            </section>

            <div className="git-columns">
              <div className="git-col">
                {conflictCount > 0 && (
                  <section className="git-section">
                    <div className="git-section__head">
                      <h2 className="git-section__title">冲突</h2>
                      <span className="git-section__count">{conflictCount}</span>
                      <span className="git-section__note">需先手动解决再提交</span>
                    </div>
                    {panel.conflicts.map((f) => (
                      <FileRow
                        key={`c:${f.path}`}
                        file={f}
                        checked={false}
                        onCheck={() => undefined}
                        selectable={false}
                        expanded={expanded === `unstaged:${f.path}`}
                        onToggleDiff={() => void toggleDiff('unstaged', f.path)}
                        diff={expanded === `unstaged:${f.path}` ? diffData : null}
                        diffLoading={expanded === `unstaged:${f.path}` && diffLoading}
                      />
                    ))}
                  </section>
                )}

                {/* 已暂存 */}
                <section className="git-section">
                  <div className="git-section__head">
                    <h2 className="git-section__title">已暂存</h2>
                    <span className="git-section__count">{stagedCount}</span>
                    {stagedCount > 0 && (
                      <div className="git-section__tools">
                        <button
                          type="button"
                          className="git-linkbtn"
                          onClick={() =>
                            checkAll('staged', panel.staged.map((f) => f.path),
                              !allChecked('staged', panel.staged.map((f) => f.path)))
                          }
                        >
                          {allChecked('staged', panel.staged.map((f) => f.path)) ? '取消全选' : '全选'}
                        </button>
                        <button
                          type="button"
                          className="git-linkbtn"
                          onClick={() => invertCheck('staged', panel.staged.map((f) => f.path))}
                        >
                          反选
                        </button>
                        <button
                          type="button"
                          className="git-linkbtn git-linkbtn--strong"
                          onClick={() => applyStage('unstage')}
                          disabled={busy || checkedIn('staged') === 0}
                        >
                          取消暂存{checkedIn('staged') > 0 ? ` (${checkedIn('staged')})` : ''}
                        </button>
                      </div>
                    )}
                  </div>
                  {stagedCount === 0 ? (
                    <div className="git-hint">暂存区为空</div>
                  ) : (
                    panel.staged.map((f) => (
                      <FileRow
                        key={`s:${f.path}`}
                        file={f}
                        checked={checked.has(`staged:${f.path}`)}
                        onCheck={() => toggleCheck('staged', f.path)}
                        selectable
                        expanded={expanded === `staged:${f.path}`}
                        onToggleDiff={() => void toggleDiff('staged', f.path)}
                        diff={expanded === `staged:${f.path}` ? diffData : null}
                        diffLoading={expanded === `staged:${f.path}` && diffLoading}
                      />
                    ))
                  )}
                </section>

                {/* 未暂存 + 未跟踪 */}
                <section className="git-section">
                  <div className="git-section__head">
                    <h2 className="git-section__title">工作区改动</h2>
                    <span className="git-section__count">{workingFiles.length}</span>
                    {workingFiles.length > 0 && (
                      <div className="git-section__tools">
                        <button
                          type="button"
                          className="git-linkbtn"
                          onClick={() =>
                            checkAll('unstaged', workingFiles.map((f) => f.path),
                              !allChecked('unstaged', workingFiles.map((f) => f.path)))
                          }
                        >
                          {allChecked('unstaged', workingFiles.map((f) => f.path)) ? '取消全选' : '全选'}
                        </button>
                        <button
                          type="button"
                          className="git-linkbtn"
                          onClick={() => invertCheck('unstaged', workingFiles.map((f) => f.path))}
                        >
                          反选
                        </button>
                        <button
                          type="button"
                          className="git-linkbtn git-linkbtn--strong"
                          onClick={() => applyStage('stage')}
                          disabled={busy || checkedIn('unstaged') === 0}
                        >
                          加入暂存区{checkedIn('unstaged') > 0 ? ` (${checkedIn('unstaged')})` : ''}
                        </button>
                      </div>
                    )}
                  </div>
                  {workingFiles.length === 0 ? (
                    <div className="git-hint">工作区干净</div>
                  ) : (
                    workingFiles.map((f) => (
                      <FileRow
                        key={`u:${f.path}`}
                        file={f}
                        checked={checked.has(`unstaged:${f.path}`)}
                        onCheck={() => toggleCheck('unstaged', f.path)}
                        selectable
                        expanded={expanded === `unstaged:${f.path}`}
                        onToggleDiff={() => void toggleDiff('unstaged', f.path)}
                        diff={expanded === `unstaged:${f.path}` ? diffData : null}
                        diffLoading={expanded === `unstaged:${f.path}` && diffLoading}
                      />
                    ))
                  )}
                </section>
              </div>

              {/* 提交历史：右栏（窄容器折到下方） */}
              <aside className="git-col git-col--side">
                <section className="git-section">
                  <div className="git-section__head">
                    <h2 className="git-section__title">最近提交</h2>
                    <span className="git-section__count">{panel.commits.length}</span>
                  </div>
                  {panel.commits.length === 0 ? (
                    <div className="git-hint">还没有提交</div>
                  ) : (
                    <ul className="git-commits">
                      {panel.commits.map((c) => (
                        <li key={c.sha} className="git-commit" title={`${c.sha} · ${c.author} · ${c.when}\n${c.subject}`}>
                          {/* 一行四项：sha 芯片 → 标题 → 作者 → 时间。
                              分区靠颜色而不是靠换行：sha 用主色芯片、标题用正文色、
                              作者用柔和色、时间用最弱的色，扫视时先抓标题、再定位是谁/多早。 */}
                          <code className="git-commit__sha">{c.sha}</code>
                          <span className="git-commit__subject">{c.subject}</span>
                          <span className="git-commit__author">{c.author}</span>
                          <span className="git-commit__when">{shortWhen(c.when)}</span>
                        </li>
                      ))}
                    </ul>
                  )}
                </section>
              </aside>
            </div>
          </>
        )}
      </div>

      {toast && <div className={`git-toast git-toast--${toast.kind}`}>{toast.text}</div>}

      {/* 提交模态：文件清单 + 提交信息 → 提交（按钮即确认闸） */}
      {modal === 'commit' && panel && (
        <div className="git-modal__backdrop" onClick={() => !busy && setModal(null)}>
          <div className="git-modal" onClick={(e) => e.stopPropagation()} role="dialog" aria-modal="true">
            <h3 className="git-modal__title">提交暂存区</h3>
            <p className="git-modal__hint">
              将提交 {stagedCount} 个已暂存文件。工作区未暂存的改动不会进入这次提交。
            </p>
            <ul className="git-modal__files">
              {panel.staged.map((f) => (
                <li key={f.path} className="git-modal__file">
                  <span className={`git-file__status ${statusClass(f.status)}`}>{f.status}</span>
                  <span className="git-modal__path" title={f.path}>{f.path}</span>
                </li>
              ))}
            </ul>
            <div className="git-modal__labelrow">
              <label className="git-modal__label" htmlFor="git-commit-msg">
                提交信息
              </label>
              <button
                type="button"
                className="git-linkbtn git-linkbtn--gen"
                onClick={() => void autoMessage()}
                disabled={genLoading || busy}
                title="根据暂存区改动让模型写一条提交信息"
              >
                {genLoading ? '生成中…' : '自动生成'}
              </button>
            </div>
            <textarea
              id="git-commit-msg"
              ref={commitInputRef}
              className="git-modal__textarea"
              value={commitMessage}
              onChange={(e) => setCommitMessage(e.target.value)}
              placeholder="fix(scope): 一句话说明这次改了什么"
              rows={3}
              disabled={busy}
            />
            <div className="git-modal__actions">
              <button type="button" className="git-btn" onClick={() => setModal(null)} disabled={busy}>
                取消
              </button>
              <button
                type="button"
                className="git-btn"
                onClick={() => void doCommitPush()}
                disabled={busy || !commitMessage.trim() || !panel.branch}
                data-tip={!panel.branch ? '游离 HEAD 无法推送，只能先提交' : '提交后立刻推送当前分支'}
              >
                {busy ? '处理中…' : '提交并推送'}
              </button>
              <button
                type="button"
                className="git-btn git-btn--primary"
                onClick={() => void doCommit()}
                disabled={busy || !commitMessage.trim()}
              >
                {busy ? '提交中…' : '仅提交'}
              </button>
            </div>
          </div>
        </div>
      )}

      {/* 推送模态：先讲清推什么、推到哪，再由人点 */}
      {modal === 'push' && panel && (
        <div className="git-modal__backdrop" onClick={() => !busy && setModal(null)}>
          <div className="git-modal" onClick={(e) => e.stopPropagation()} role="dialog" aria-modal="true">
            <h3 className="git-modal__title">推送分支</h3>
            <p className="git-modal__hint">
              将把 <strong>{panel.branch}</strong> 推送到 {panel.upstream ?? 'origin（首次推送会设置 upstream）'}。
              推送只搬运已提交的内容，不改工作区、不产生历史，也不会覆盖远端。
            </p>
            {!!panel.ahead && (
              <p className="git-modal__hint">当前领先远端 {panel.ahead} 个提交。</p>
            )}
            {!panel.ahead && panel.upstream && (
              <p className="git-modal__hint">当前与远端一致，推送不会产生变化。</p>
            )}
            <div className="git-modal__actions">
              <button type="button" className="git-btn" onClick={() => setModal(null)} disabled={busy}>
                取消
              </button>
              <button type="button" className="git-btn git-btn--primary" onClick={() => void doPush()} disabled={busy}>
                {busy ? '推送中…' : '推送'}
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  )
}

/** 一行文件：勾选框 + 状态字母 + 路径 + 点开看 diff。 */
function FileRow({
  file,
  checked,
  onCheck,
  selectable,
  expanded,
  onToggleDiff,
  diff,
  diffLoading,
}: {
  file: GitFileEntry
  checked: boolean
  onCheck: () => void
  selectable: boolean
  expanded: boolean
  onToggleDiff: () => void
  diff: GitDiffData | null
  diffLoading: boolean
}) {
  const name = baseName(file.path)
  const dir = dirName(file.path)
  return (
    <div className={`git-file ${expanded ? 'git-file--expanded' : ''}`}>
      <div className="git-file__row">
        {selectable ? (
          <input
            type="checkbox"
            className="git-file__check"
            checked={checked}
            onChange={onCheck}
            aria-label={`选择 ${file.path}`}
          />
        ) : (
          <span className="git-file__check-placeholder" />
        )}
        <button type="button" className="git-file__main" onClick={onToggleDiff} title={file.path}>
          <span className={`git-file__status ${statusClass(file.status)}`}>
            {file.status === '?' ? 'U' : file.status}
          </span>
          <span className="git-file__name">{name}</span>
          {dir && <span className="git-file__dir">{dir}</span>}
          {file.origPath && <span className="git-file__orig">← {file.origPath}</span>}
        </button>
        <span className={`git-file__chev${expanded ? ' git-file__chev--open' : ''}`} aria-hidden>
          <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.4" strokeLinecap="round" strokeLinejoin="round">
            <polyline points="6 9 12 15 18 9" />
          </svg>
        </span>
      </div>
      {expanded && (
        <div className="git-file__diff">
          {diffLoading && <div className="git-hint">正在读取 diff…</div>}
          {!diffLoading && diff && !diff.ok && <div className="git-hint">{diff.error}</div>}
          {!diffLoading && diff?.ok && !diff.diff?.trim() && (
            <div className="git-hint">
              {file.status === '?'
                ? '新文件尚未加入暂存区，没有 diff（加入暂存区后可见完整内容）'
                : '没有差异内容'}
            </div>
          )}
          {!diffLoading && diff?.ok && !!diff.diff?.trim() && (
            <>
              {diff.truncated && <div className="git-hint">内容过大，已截断显示</div>}
              <DiffView text={diff.diff} />
            </>
          )}
        </div>
      )}
    </div>
  )
}

/** unified diff 逐行着色：与对话过程区的 gitDiff 渲染同口径（段头/文件头/hunk/增/删）。 */
function DiffView({ text }: { text: string }) {
  const lines = text.split('\n')
  return (
    <pre className="git-diff">
      {lines.map((line, i) => {
        let cls = 'git-diff__line'
        if (line.startsWith('+++') || line.startsWith('---')) cls += ' git-diff__line--file'
        else if (line.startsWith('@@')) cls += ' git-diff__line--hunk'
        else if (line.startsWith('diff ') || line.startsWith('index ')) cls += ' git-diff__line--meta'
        else if (line.startsWith('+')) cls += ' git-diff__line--add'
        else if (line.startsWith('-')) cls += ' git-diff__line--del'
        return (
          <div key={i} className={cls}>
            {line || ' '}
          </div>
        )
      })}
    </pre>
  )
}
