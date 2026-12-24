import { memo, useEffect, useRef, useState } from 'react'
import { usePreviewStore, type DockView } from '../../stores/previewStore'
import { useUiStore } from '../../stores/uiStore'
import { useChatStore } from '../../stores/chatStore'
import { fetchPreview, PreviewBody } from './FilePreview'
import { Icon } from './Sidebar'
import { DockTabIcon } from './dockTabIcon'
import type { PreviewFetch } from './FilePreview'
import GitPanelPage from '../Git/GitPanelPage'
import TopicTimeline from './TopicTimeline'
import './FileDock.scss';

/**
 * 聊天侧边文件预览 dock（复刻 Octop 的 ChatDockPanel，单 agent 简化版）：
 * 多 tab（按路径去重）+ keep-alive body（切 tab 不丢滚动与加载态）+
 * right/bottom 两态 + 右侧可拖宽（拖拽直写 DOM，pointerup 才落 store/localStorage，
 * 不重渲染聊天树）。窄屏（≤768px）降级为覆盖层。
 *
 * tab 内容的获取与渲染复用 FilePreview 的共享件（同一后端预览端点 + kind 分发）。
 * 刷新页面：视图快照（tabs/激活项/开合）按会话标签落盘，会话号就绪后匹配还原，
 * 还原后的 tab 走正常拉取链路重新加载内容。
 */

/** 单个文件 tab 的内容视图：拉取 + 下载 URL，挂载期与 store 解耦（keep-alive 不重拉）。
 *  memo 隔离（2026-12-09 KNOWN-ISSUE）：props（path/filename 字符串）不变即整体跳过——
 *  dock 重渲染时已挂载 tab 的大文件 SyntaxHighlighter 子树不再被连带重跑。 */
const DockFileView = memo(function DockFileView({ path, filename }: { path: string; filename: string }) {
  const [data, setData] = useState<PreviewFetch | null>(null)
  const [downloadUrl, setDownloadUrl] = useState('')
  const blobUrlRef = useRef<string | null>(null)

  useEffect(() => {
    let cancelled = false
    setData(null)
    setDownloadUrl('')
    fetchPreview(path, filename)
      .then((d) => {
        if (cancelled) {
          if (d.objectUrl) URL.revokeObjectURL(d.objectUrl)
          return
        }
        if (d.objectUrl) blobUrlRef.current = d.objectUrl
        // 对象 URL 只喂给需要字节的渲染分支（image 的 src / docx 的渲染器）；
        // 下载按钮不再用端点直连 URL（带不上鉴权头必 401），它自己带鉴权现取字节
        setDownloadUrl(d.objectUrl ?? '')
        setData(d)
      })
      .catch((err) => {
        // 评审 A4：网络异常/请求抛错（区别于 HTTP 非 2xx，那条路已返回 error 结构）
        // 不兜底会变 unhandled rejection，tab 永久停在「加载中…」
        // 易用性：原始异常字符串（如 "TypeError: Failed to fetch"）对用户无信息量，转人话
        if (!cancelled) {
          const msg = err instanceof TypeError
            ? '无法连接后端服务，请确认 HiMate 已启动'
            : String(err)
          // path 一并带上：错误面板里的下载/另存为按钮靠它重新取字节（网络恢复后仍可拿真文件）
          setData({ kind: 'binary', path, filename, error: msg })
        }
      })
    return () => {
      cancelled = true
      if (blobUrlRef.current) {
        URL.revokeObjectURL(blobUrlRef.current)
        blobUrlRef.current = null
      }
    }
  }, [path, filename])

  if (!data) return <div className="file-preview__loading">加载中…</div>
  return <PreviewBody data={data} downloadUrl={downloadUrl} />
})

/** 视图段的三个选项：文件是内容实例，Git / 话题是工具视图——刻意分成两个维度，
 *  不跟文件 tab 混在同一条 tablist 里（混排会让人以为点 Git 会关掉文件）。 */
const VIEWS: Array<{ key: DockView; label: string; tip: string }> = [
  { key: 'files', label: '文件', tip: '已打开的文件预览' },
  { key: 'git', label: 'Git', tip: '工作区状态、diff 与提交' },
  { key: 'topic', label: '话题', tip: '这段对话聊过哪些话题、何时压缩过上下文' },
]

/** dock 工具栏：视图切换段 + （仅 files 视图）文件 tab 条 + 模式切换/收起 */
function DockChrome() {
  const tabs = usePreviewStore((s) => s.tabs)
  const activeTabId = usePreviewStore((s) => s.activeTabId)
  const dockMode = usePreviewStore((s) => s.dockMode)
  const dockView = usePreviewStore((s) => s.dockView)
  const setDockView = usePreviewStore((s) => s.setDockView)
  const setActiveTab = usePreviewStore((s) => s.setActiveTab)
  const closeTab = usePreviewStore((s) => s.closeTab)
  const closeDock = usePreviewStore((s) => s.closeDock)
  const setDockMode = usePreviewStore((s) => s.setDockMode)

  return (
    <div className="file-dock__chrome">
      <div className="file-dock__chrome-main">
        <div className="file-dock__views" role="group" aria-label="面板视图">
          {VIEWS.map((v) => (
            <button
              key={v.key}
              type="button"
              className={`file-dock__view-btn${dockView === v.key ? ' file-dock__view-btn--active' : ''}`}
              aria-pressed={dockView === v.key}
              data-tip={v.tip}
              onClick={() => setDockView(v.key)}
            >
              {v.label}
            </button>
          ))}
        </div>
        <div className="file-dock__actions">
          <button
            type="button"
            className="file-dock__icon-btn"
            data-tip={dockMode === 'right' ? '切到底部（横向面板）' : '切到右侧'}
            onClick={() => setDockMode(dockMode === 'right' ? 'bottom' : 'right')}
          >
            {dockMode === 'right' ? <Icon.DockPanel /> : <Icon.GridSquare />}
          </button>
          <button type="button" className="file-dock__icon-btn" data-tip="收起面板（内容保留）" aria-label="收起面板" onClick={closeDock}>
            <Icon.X />
          </button>
        </div>
      </div>
      {/* 文件 tab 条只在 files 视图出现：Git / 话题是单实例视图，给它一条空 tab 行只是浪费高度 */}
      {dockView === 'files' && tabs.length > 0 && (
        <div className="file-dock__tabbar" role="tablist">
          {tabs.map((t) => (
            <div
              key={t.id}
              role="tab"
              aria-selected={t.id === activeTabId}
              className={`file-dock__tab ${t.id === activeTabId ? 'file-dock__tab--active' : ''}`}
              data-tip={t.path}
              onClick={() => setActiveTab(t.id)}
            >
              <DockTabIcon path={t.path} />
              <span className="file-dock__tab-name">{t.filename}</span>
              <button
                type="button"
                className="file-dock__tab-close"
                aria-label={`关闭 ${t.filename}`}
                onClick={(e) => {
                  e.stopPropagation()
                  closeTab(t.id)
                }}
              >
                <Icon.X />
              </button>
            </div>
          ))}
        </div>
      )}
    </div>
  )
}

export default function FileDock() {
  const open = usePreviewStore((s) => s.open)
  const tabs = usePreviewStore((s) => s.tabs)
  const activeTabId = usePreviewStore((s) => s.activeTabId)
  const dockMode = usePreviewStore((s) => s.dockMode)
  const dockView = usePreviewStore((s) => s.dockView)
  const sessionId = useChatStore((s) => s.sessionId)

  // ===== 视图快照：订阅变更写穿 localStorage（带当前会话标签） =====
  // 声明在切会话 effect 之前：会话切换后 clearTabs 的清空态会以新会话标签落盘
  useEffect(() => {
    const unsub = usePreviewStore.subscribe((s, prev) => {
      if (s.tabs === prev.tabs && s.activeTabId === prev.activeTabId && s.open === prev.open) return
      usePreviewStore.getState().saveViewSnapshot(sessionId)
    })
    return unsub
  }, [sessionId])

  // 刷新恢复：会话号首次就绪时，快照属于同一会话才还原 tab/激活项/开合
  // （应用内切回旧会话不还原，Octop 切会话清空语义不变）
  const restoredRef = useRef(false)
  useEffect(() => {
    if (!sessionId || restoredRef.current) return
    restoredRef.current = true
    usePreviewStore.getState().restoreView(sessionId)
  }, [sessionId])

  // 切会话清空 tab（Octop 同款语义）；open 变化不触发重跑
  const prevSessionRef = useRef(sessionId)
  useEffect(() => {
    if (prevSessionRef.current !== sessionId) {
      prevSessionRef.current = sessionId
      usePreviewStore.getState().clearTabs()
    }
  }, [sessionId])

  // ESC 收起面板
  useEffect(() => {
    if (!open) return
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') usePreviewStore.getState().closeDock()
    }
    document.addEventListener('keydown', onKey)
    return () => document.removeEventListener('keydown', onKey)
  }, [open])

  // ===== 拖拽调宽（right 模式）：move 直写 DOM 不重渲染聊天树，up 才落 store =====
  const asideRef = useRef<HTMLElement | null>(null)
  const draggingRef = useRef(false)

  const onResizeStart = (e: React.PointerEvent) => {
    if (dockMode !== 'right') return
    e.preventDefault()
    draggingRef.current = true
    asideRef.current?.setAttribute('data-dock-resizing', 'true')
    const startX = e.clientX
    const startW = asideRef.current?.getBoundingClientRect().width ?? 0
    const onMove = (ev: PointerEvent) => {
      if (!draggingRef.current || !asideRef.current) return
      asideRef.current.style.width = `${startW + (startX - ev.clientX)}px`
    }
    const cleanup = () => {
      draggingRef.current = false
      asideRef.current?.removeAttribute('data-dock-resizing')
      window.removeEventListener('pointermove', onMove)
      window.removeEventListener('pointerup', onUp)
      window.removeEventListener('pointercancel', onCancel)
    }
    const onCancel = () => {
      // 评审 A4：触摸/系统打断拖拽时清理监听与状态，避免悬挂到下一次 pointerup
      cleanup()
    }
    const onUp = () => {
      cleanup()
      const w = asideRef.current?.getBoundingClientRect().width
      if (w) {
        const clamped = Math.min(Math.max(Math.round(w), 280), 1200)
        // 评审 P2-1：state 与 DOM 存同一钳制值，不再依赖读档壳底
        usePreviewStore.getState().setDockWidth(clamped)
        asideRef.current!.style.width = `${clamped}px`
      }
    }
    window.addEventListener('pointermove', onMove)
    window.addEventListener('pointerup', onUp)
    window.addEventListener('pointercancel', onCancel)
  }

  if (!open) return null

  return (
    <aside
      ref={asideRef}
      className={`file-dock file-dock--${dockMode}`}
      style={dockMode === 'right' ? { width: usePreviewStore.getState().dockWidth } : undefined}
      aria-label="右侧面板"
    >
      {dockMode === 'right' && (
        <div className="file-dock__resizer" onPointerDown={onResizeStart} aria-hidden />
      )}
      <div className="file-dock__inner">
        <DockChrome />
        <div className="file-dock__body" data-view={dockView}>
          {/* 三视图常驻挂载，靠 display 切换：切视图不丢文件滚动位置、不丢 Git 已展开的文件行。
              话题视图的数据仍按「每次进入重拉」刷新（轨迹随对话变化），这是有意的 */}
          <div className="file-dock__view" style={{ display: dockView === 'files' ? undefined : 'none' }}>
            {tabs.map((t) => (
              <div key={t.id} className="file-dock__page" style={{ display: t.id === activeTabId ? undefined : 'none' }}>
                <DockFileView path={t.path} filename={t.filename} />
              </div>
            ))}
            {tabs.length === 0 && (
              <div className="file-preview__empty">
                <p>还没有打开文件</p>
                <small>点对话里的文件卡，或用顶栏的文件夹图标选一个目录。</small>
              </div>
            )}
          </div>
          <div className="file-dock__view" style={{ display: dockView === 'git' ? undefined : 'none' }}>
            {/* 窄栏里 diff 读不了，给一个「展开到整页」出口（整页形态与之前完全一致） */}
            <GitPanelPage embedded sessionId={sessionId} onExpand={() => useUiStore.getState().setView('git')} />
          </div>
          <div className="file-dock__view" style={{ display: dockView === 'topic' ? undefined : 'none' }}>
            <TopicTimeline
              variant="dock"
              open={dockView === 'topic'}
              sessionId={sessionId}
              onClose={() => usePreviewStore.getState().closeDock()}
            />
          </div>
        </div>
      </div>
    </aside>
  )
}
