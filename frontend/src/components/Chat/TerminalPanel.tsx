import { useEffect, useRef, useState } from 'react'
import { Terminal } from '@xterm/xterm'
import { FitAddon } from '@xterm/addon-fit'
import '@xterm/xterm/css/xterm.css';
import { resolveTheme, useThemeStore } from '../../stores/themeStore'
import { useUiStore } from '../../stores/uiStore'
import './TerminalPanel.scss';

/** 从当前主题 token 读 xterm 配色（ANSI 16 色先用 xterm 默认，逐主题精调属后续打磨）。 */
function readTerminalTheme(): Record<string, string> {
  const css = getComputedStyle(document.documentElement)
  const v = (name: string, fallback: string) => css.getPropertyValue(name).trim() || fallback
  return {
    background: v('--color-bg', '#101418'),
    foreground: v('--color-text', '#e6e9ef'),
    cursor: v('--color-primary', '#4a7dff'),
    selectionBackground: `${v('--color-primary', '#4a7dff')}55`,
  }
}

type Phase = 'connecting' | 'ready' | 'exited' | 'error'

interface TerminalPanelProps {
  /** 当前会话 id：后端据此把 shell 落在会话归属项目的工作目录（无项目则全局默认） */
  sessionId: string
}

/** 单标签状态（上报给容器，bar 上只渲染激活标签的状态） */
interface TabStatus {
  phase: Phase
  errorText: string
}

/**
 * 内嵌终端标签（多标签重构 2026-12-08）：一个实例 = 一条 WS = 一个 PTY 会话。
 *
 * <p>全部标签<b>同时挂载</b>，非激活标签仅 CSS 隐藏——卸载即断 WS 杀 PTY，切标签
 * 必须保会话；隐藏期间 PTY 输出照常写入 xterm 缓冲（滚回不丢）。容器尺寸从
 * display:none 恢复时 ResizeObserver 重新触发 fit。
 *
 * <p>xterm 键盘输入 → WS input 帧；PTY 输出 → data 帧增量写入；面板尺寸变化 debounce
 * 后 fit 并同步 PTY winSize。鉴权走首条 auth 帧（浏览器 WS API 无法带 Authorization
 * header，token 从 localStorage 取）。
 *
 * <p><b>稳定性备注</b>：不用 WebGL 渲染 addon——面板频繁开关会反复创建/销毁 WebGL
 * 上下文，WebKitGTK 上上下文丢失回调可能抛异常炸掉整棵 React 树（曾经白屏 bug），
 * 300px 高的终端用默认 canvas 渲染绰绰有余。初始化整体 try/catch：任何异常都落到
 * 面板内错误提示，绝不向上抛（外层另有 PanelErrorBoundary 兜底）。
 */
function TerminalTab({ tabId, sessionId, active, collapsed, onStatus }: {
  tabId: number
  sessionId: string
  active: boolean
  collapsed: boolean
  onStatus: (tabId: number, status: TabStatus) => void
}) {
  const hostRef = useRef<HTMLDivElement | null>(null)
  const termRef = useRef<Terminal | null>(null)
  const fitRef = useRef<FitAddon | null>(null)
  const wsRef = useRef<WebSocket | null>(null)
  const sessionRef = useRef(sessionId)
  sessionRef.current = sessionId
  const [phase, setPhase] = useState<Phase>('connecting')
  const [errorText, setErrorText] = useState('')
  /** 会话代次：重连 = runId+1 → effect 重跑，旧 WS/终端由 cleanup 完整回收 */
  const [runId, setRunId] = useState(0)

  // 状态变化上报容器（bar 只显示激活标签的状态）
  useEffect(() => {
    onStatus(tabId, { phase, errorText })
  }, [tabId, phase, errorText, onStatus])

  useEffect(() => {
    const host = hostRef.current
    if (!host) return
    setPhase('connecting')
    setErrorText('')

    try {
      const term = new Terminal({
        fontFamily: "'JetBrains Mono', 'Cascadia Code', Consolas, 'Courier New', monospace",
        fontSize: 13,
        cursorBlink: true,
        scrollback: 5000,
        theme: readTerminalTheme(),
      })
      termRef.current = term
      const fit = new FitAddon()
      fitRef.current = fit
      term.loadAddon(fit)
      term.open(host)
      try {
        fit.fit()
      } catch {
        // 容器尺寸未就绪（首帧/隐藏态）时跳过，ResizeObserver 会再触发
      }
      term.onData((data) => {
        const ws = wsRef.current
        if (ws && ws.readyState === WebSocket.OPEN) {
          ws.send(JSON.stringify({ type: 'input', data }))
        }
      })

      const proto = location.protocol === 'https:' ? 'wss' : 'ws'
      const ws = new WebSocket(`${proto}://${location.host}/api/v1/himate/terminal/ws`)
      wsRef.current = ws

      let cols = 80
      let rows = 24
      const syncSize = () => {
        try {
          fit.fit()
        } catch {
          return
        }
        if (term.cols === cols && term.rows === rows) return
        cols = term.cols
        rows = term.rows
        if (ws.readyState === WebSocket.OPEN) {
          ws.send(JSON.stringify({ type: 'resize', cols, rows }))
        }
      }
      // 拖拽窗口/折叠侧栏/切标签（display none↔block 尺寸变化）时触发，合并到动画帧执行
      const ro = new ResizeObserver(() => requestAnimationFrame(syncSize))
      ro.observe(host)

      ws.onopen = () => {
        ws.send(JSON.stringify({
          type: 'auth',
          token: localStorage.getItem('himate.auth.token'),
          sessionId: sessionRef.current,
        }))
      }
      ws.onmessage = (ev) => {
        let frame: { type?: string; data?: string; ok?: boolean; error?: string }
        try {
          frame = JSON.parse(ev.data as string)
        } catch {
          return
        }
        if (frame.type === 'auth') {
          if (frame.ok) {
            setPhase('ready')
            // ack 后再同步一次真实尺寸（open 时容器可能还没排版完）
            syncSize()
            if (active) term.focus()
          } else {
            setPhase('error')
            setErrorText(frame.error || '终端连接被拒绝')
            ws.close()
          }
        } else if (frame.type === 'data' && frame.data != null) {
          term.write(frame.data)
        } else if (frame.type === 'exit') {
          setPhase('exited')
        }
      }
      ws.onclose = () => {
        // 正常退出或连接断开都置为已结束；error 态（鉴权失败）不被 onclose 覆盖
        setPhase((prev) => (prev === 'error' ? prev : 'exited'))
      }

      return () => {
        ro.disconnect()
        ws.onclose = null
        ws.close()
        try {
          term.dispose()
        } catch {
          // dispose 链路（渲染器/textarea 回收）在个别 WebKit 版本上抛错，忽略——连接已断
        }
        termRef.current = null
        fitRef.current = null
        wsRef.current = null
      }
      // eslint-disable-next-line react-hooks/exhaustive-deps
    } catch (e) {
      // 初始化失败（如渲染器创建异常）只塌面板，不炸整个应用
      setPhase('error')
      setErrorText(e instanceof Error ? e.message : '终端初始化失败')
      return undefined
    }
  }, [runId])

  // 切到本标签：容器尺寸已恢复（RO 触发 fit），把焦点还给终端
  useEffect(() => {
    if (!active) return
    const id = requestAnimationFrame(() => {
      try {
        fitRef.current?.fit()
      } catch {
        // 尺寸未就绪时跳过
      }
      termRef.current?.focus()
    })
    return () => cancelAnimationFrame(id)
  }, [active, collapsed])

  // 主题切换时只重映射 xterm 配色，不断开 PTY 会话（resolved 主题由 pref+系统深浅色推导）
  const themePref = useThemeStore((s) => s.themePref)
  const systemDark = useThemeStore((s) => s.systemDark)
  const resolvedTheme = resolveTheme(themePref, systemDark)
  useEffect(() => {
    if (termRef.current) {
      termRef.current.options.theme = readTerminalTheme()
    }
  }, [resolvedTheme])

  return (
    <div className={`terminal-tab ${active && !collapsed ? '' : 'terminal-tab--hidden'}`}>
      <div
        ref={hostRef}
        className={`terminal-tab__host ${phase === 'ready' ? '' : 'terminal-panel__host--dim'}`}
        role="tabpanel"
        aria-label={`终端 ${tabId}`}
      />
      {phase === 'exited' && (
        <div className="terminal-tab__exited">
          <span className="terminal-tab__exited-text">会话已结束</span>
          <button
            type="button"
            className="settings-btn"
            onClick={() => setRunId((n) => n + 1)}
          >
            重新连接
          </button>
        </div>
      )}
    </div>
  )
}

/**
 * 底部内嵌终端面板（PLAN-TERMINAL 拍板 Q1=B 底部折叠面板；2026-12-08 多标签化）。
 *
 * <p>顶栏终端图标重复点击 = 新建标签（uiStore.openTerminalTab）；面板内保留整面板
 * 收起（所有 PTY 保持）与关闭全部（X）。单标签关闭在标签条 × 上。会话退出/鉴权
 * 失败等状态只针对激活标签展示在 bar 上。
 */
export default function TerminalPanel({ sessionId }: TerminalPanelProps) {
  const tabs = useUiStore((s) => s.terminalTabs)
  const activeId = useUiStore((s) => s.terminalActiveId)
  const closeTerminalTab = useUiStore((s) => s.closeTerminalTab)
  const setTerminalOpen = useUiStore((s) => s.setTerminalOpen)
  /** 收起：面板折成一条标题栏，所有会话保持连接；展开恢复终端区 */
  const [collapsed, setCollapsed] = useState(false)
  /** 各标签实时状态（TerminalTab 上报），bar 渲染激活标签的状态 */
  const [statusMap, setStatusMap] = useState<Map<number, TabStatus>>(new Map())

  const onStatus = (tabId: number, status: TabStatus) => {
    setStatusMap((prev) => {
      const cur = prev.get(tabId)
      if (cur && cur.phase === status.phase && cur.errorText === status.errorText) return prev
      const next = new Map(prev)
      next.set(tabId, status)
      return next
    })
  }

  // 重启后面板随持久化开关自动打开，但标签是内存态且 PTY 已死——补一个新标签
  // （仅覆盖 tabs 为空的恢复场景；正常开关路径由图标/×驱动）
  useEffect(() => {
    useUiStore.getState().ensureTerminalTab()
  }, [])

  const activeStatus = (activeId != null && statusMap.get(activeId)) || { phase: 'connecting' as Phase, errorText: '' }

  return (
    <section className={`terminal-panel ${collapsed ? 'terminal-panel--collapsed' : ''}`} aria-label="内嵌终端">
      <div className="terminal-panel__bar">
        <div className="terminal-panel__tabs" role="tablist" aria-label="终端标签">
          {tabs.map((id) => (
            <span key={id} className={`terminal-panel__tab ${id === activeId ? 'terminal-panel__tab--active' : ''}`}>
              <button
                type="button"
                role="tab"
                aria-selected={id === activeId}
                className="terminal-panel__tab-name"
                onClick={() => useUiStore.setState({ terminalActiveId: id })}
                data-tip={`终端 ${id}`}
              >
                终端 {id}
              </button>
              <button
                type="button"
                className="terminal-panel__tab-close"
                onClick={() => closeTerminalTab(id)}
                data-tip={`关闭终端 ${id}`}
                aria-label={`关闭终端 ${id}`}
              >
                <svg width="10" height="10" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.4" strokeLinecap="round" aria-hidden="true">
                  <line x1="18" y1="6" x2="6" y2="18" />
                  <line x1="6" y1="6" x2="18" y2="18" />
                </svg>
              </button>
            </span>
          ))}
        </div>
        {activeStatus.phase === 'exited' && (
          <button
            type="button"
            className="settings-btn"
            onClick={() => useUiStore.setState((s) => s)}
            data-tip="重连当前标签"
            style={{ display: 'none' }}
          />
        )}
        {activeStatus.phase === 'error' && <span className="terminal-panel__error">{activeStatus.errorText}</span>}
        {activeStatus.phase === 'ready' && !collapsed && (
          <span className="terminal-panel__hint">会话运行中 · 关闭标签即结束进程</span>
        )}
        <span className="terminal-panel__actions">
          <button
            type="button"
            className="terminal-panel__btn"
            onClick={() => {
              setCollapsed((c) => {
                if (!c) return true
                // 展开后容器恢复排版，ResizeObserver 会触发 fit；顺手把焦点还给激活终端
                requestAnimationFrame(() => {
                  /* RO 已触发 fit，焦点由 TerminalTab 的 active effect 处理 */
                })
                return false
              })
            }}
            data-tip={collapsed ? '展开终端面板' : '收起终端面板'}
            aria-label={collapsed ? '展开终端面板' : '收起终端面板'}
            aria-expanded={!collapsed}
          >
            {collapsed ? (
              <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
                <polyline points="6 15 12 9 18 15" />
              </svg>
            ) : (
              <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
                <polyline points="6 9 12 15 18 9" />
              </svg>
            )}
          </button>
          <button
            type="button"
            className="terminal-panel__btn"
            onClick={() => setTerminalOpen(false)}
            data-tip="关闭全部终端 (Ctrl+`)"
            aria-label="关闭全部终端"
          >
            <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
              <line x1="18" y1="6" x2="6" y2="18" />
              <line x1="6" y1="6" x2="18" y2="18" />
            </svg>
          </button>
        </span>
      </div>
      <div className="terminal-panel__hosts">
        {tabs.map((id) => (
          <TerminalTab
            key={id}
            tabId={id}
            sessionId={sessionId}
            active={id === activeId}
            collapsed={collapsed}
            onStatus={onStatus}
          />
        ))}
      </div>
    </section>
  )
}
