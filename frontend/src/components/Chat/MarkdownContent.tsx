import React, { memo, useEffect, useMemo, useRef, useState } from 'react'
import ReactMarkdown from 'react-markdown'
import remarkGfm from 'remark-gfm'
import SyntaxHighlighter from '../../utils/highlighter'
import { atelierForestLight, vs2015 } from 'react-syntax-highlighter/dist/esm/styles/hljs'
import { copyText } from '../../utils/clipboard'
import { useThemeStore, resolveTheme } from '../../stores/themeStore'
import { openFilePreview } from '../../stores/previewStore'
import { MermaidBlock, SvgBlock } from './DiagramBlock'

/**
 * 共享 Markdown 渲染组件：聊天气泡（MessageItem）与文件预览（FilePreview）共用
 * 同一套管线——remark-gfm + CodeBlock 拦截（mermaid/svg 代码块内联渲染成图，
 * 其余语法高亮）+ 本地文件路径链接化（点击直开预览模态）。
 * 排版样式消费 .message-text 下的既有 CSS，明暗随主题 token。
 */

// ==================== 本地文件路径链接化 ====================
// 模型在回复正文里写「已生成：D:\data\files\xxx.svg」时，裸路径是惰性文本，
// 点击没有任何反应；这里在 remark 阶段把文本节点里的本地路径切成可点击链接，
// 点击走 openFilePreview 直开预览模态（后端端点负责白名单校验与格式分发）。

/** 本地绝对路径识别：盘符路径 / UNC / POSIX 绝对路径（任意前缀，至少两级目录）。
 *  POSIX 分支带 lookbehind：斜杠前面是词字符/冒号/斜杠/点时不认（URL 内部路径、
 *  「1/2/3」日期分数、./相对路径 都不误伤）。路径字符排除空白、引号与中英文标点
 *  （中文无空格，不排除标点会把整句话吞进路径）；允许 CJK 普通字符——中文文件名合法。
 *  盘符分支带 lookbehind（评审 P1-2）：字母前是字母/数字时不认，URL 协议尾
 *  （https:// 的 s:）不会被当成盘符。 */
const LOCAL_PATH_RE = /(?:(?<![A-Za-z0-9])[A-Za-z]:[\\/][^\s"'`<>|，。；：！？（）【】《》「」『’“、…]+|\\\\[^\s"'`<>|，。；：！？（）【】《》「」『’“、…]+|(?<![\w:\/.])\/[^\s"'`<>|，。；：！？（）【】《》「」『’“、…]+\/[^\s"'`<>|，。；：！？（）【】《》「」『’“、…]+)/g

/** POSIX 分支防误伤的兜底：匹配段必须含 ASCII 字母或数字——真路径必含 /home /data 等
 *  系统级 ASCII 目录，纯中文的「启停/手跑/删除」这类顿号斜杠不算路径 */
function posixPlausible(v: string): boolean {
  return !v.startsWith('/') || /[A-Za-z0-9]/.test(v)
}

/** 路径尾部再削掉的 ASCII 标点（紧跟路径结尾的句号/括号等不算路径一部分） */
const TRAILING_PUNCT_RE = /[.,;:!?"')\]}>】）」』]+$/

/** 整段文本就是一个本地路径（行内代码场景：`D:\data\files\x.svg`）时返回该路径 */
export function localPathOf(text: string): string | null {
  const trimmed = text.trim().replace(TRAILING_PUNCT_RE, '')
  if (!trimmed || trimmed.length > 500) return null
  const m = trimmed.match(new RegExp(`^(?:${LOCAL_PATH_RE.source})$`))
  return m && posixPlausible(trimmed) ? trimmed : null
}

/** 从 markdown 链接的 href 还原本地路径（file:/// 与裸路径两种写法） */
function localHrefOf(href: string | undefined): string | null {
  if (!href) return null
  if (href.startsWith('file:///')) {
    try {
      const p = decodeURIComponent(new URL(href).pathname).replace(/^\/([A-Za-z]:)/, '$1')
      return p || null
    } catch {
      return null
    }
  }
  return localPathOf(href)
}

/** remark 插件：遍历树，把 text 节点里的本地路径替换为带 data 标记的 link 节点 */
function remarkLocalFileLinks() {
  const walk = (node: { children?: Array<Record<string, unknown>> }) => {
    if (!node.children) return
    node.children = node.children.flatMap((child) => {
      if (child.type === 'text' && typeof child.value === 'string') {
        const out: Array<Record<string, unknown>> = []
        let last = 0
        for (const m of child.value.matchAll(LOCAL_PATH_RE)) {
          const value = m[0].replace(TRAILING_PUNCT_RE, '')
          if (!posixPlausible(value)) continue
          const start = m.index ?? 0
          const end = start + value.length
          if (end <= start || end <= last) continue
          if (start > last) out.push({ type: 'text', value: child.value.slice(last, start) })
          // 自定义协议会被 react-markdown 默认 urlTransform 剥掉，路径放 data 里由 a 覆盖读取
          out.push({
            type: 'link',
            url: '#',
            data: { himateLocalFile: value },
            children: [{ type: 'text', value }],
          })
          last = end
        }
        if (out.length > 0) {
          if (last < child.value.length) out.push({ type: 'text', value: child.value.slice(last) })
          return out
        }
        return [child]
      }
      // GFM autolink 已把 http(s)/mailto URL 变成 link 节点；若递归进去，URL 里的路径段
      // （如 -/merge_requests/107）会被 POSIX 正则误判为本地路径，切成 href=# 的预览链接，
      // 导致右键地址变 localhost:5173/#、点击弹预览面板。link 节点整体跳过，外链一律不进预览。
      if (child.type === 'link' || child.type === 'linkReference') return [child]
      walk(child as { children?: Array<Record<string, unknown>> })
      return [child]
    })
  }
  return (tree: { children?: Array<Record<string, unknown>> }) => walk(tree)
}

/** 代码块渲染组件。
 *
 * react-markdown v10 已移除 code 组件的 inline prop（v9 起废弃）：
 * 行内代码与块级代码都只会收到 {node, children, className?}。
 * 因此块级判定改由 pre 拦截完成：MarkdownAsync 渲染块级代码时结构为 pre > code，
 * pre 覆盖组件提取内层 code 的 className/children 渲染高亮器；
 * code 覆盖组件只会再收到行内代码（块级已被 pre 拦截），直接渲染原生 code。
 */
export function CodeBlock({ className, children }: { className?: string; children?: React.ReactNode }) {
  const match = /language-(\w+)/.exec(className || '')
  const language = match ? match[1] : ''
  const codeString = String(children).replace(/\n$/, '')
  const [copied, setCopied] = useState(false)
  // 高亮配色与代码块底色随生效主题（底色 var(--color-codeblock-bg) 在 index.css 分主题定义）
  const themePref = useThemeStore((s) => s.themePref)
  const systemDark = useThemeStore((s) => s.systemDark)
  const lightMode = resolveTheme(themePref, systemDark).startsWith('light')

  // 结构图直接渲染成图（mermaid 走官方渲染器；svg 带预览/源码切换），失败回落源码
  if (language === 'mermaid') return <MermaidBlock code={codeString} lightMode={lightMode} />
  if (language === 'svg') return <SvgBlock code={codeString} lightMode={lightMode} />

  const copy = async () => {
    await copyText(codeString)
    setCopied(true)
    setTimeout(() => setCopied(false), 1500)
  }

  return (
    <div className="code-block">
      <div className="code-block__bar">
        <span className="code-block__lang">{language || 'text'}</span>
        <button type="button" className="code-block__copy" onClick={copy}>
          {copied ? '已复制' : '复制'}
        </button>
      </div>
      <SyntaxHighlighter
        style={lightMode ? atelierForestLight : vs2015}
        language={language || 'text'}
        PreTag="div"
        customStyle={{
          margin: 0,
          borderRadius: '0 0 8px 8px',
          fontSize: '13px',
          background: 'var(--color-codeblock-bg)',
          border: '1px solid var(--color-border)',
          borderTop: 'none',
        }}
        codeTagProps={{ style: { textShadow: 'none' } }}
      >
        {codeString}
      </SyntaxHighlighter>
    </div>
  )
}

/** hover/右键浮出的轻量「复制」按钮：外链/本地文件链接/附件卡共用。
 *  必须挂在 .md-copy-host（relative 定位）容器里，CSS 悬停/pinned 规则驱动浮现。 */
export function CopyButton({ text, label = '复制', pinned = false }: { text: string; label?: string; pinned?: boolean }) {
  const [copied, setCopied] = useState(false)
  const copy = async (e: React.MouseEvent) => {
    e.preventDefault()
    e.stopPropagation()
    await copyText(text)
    setCopied(true)
    setTimeout(() => setCopied(false), 1500)
  }
  return (
    <button
      type="button"
      className={`md-copy-btn${pinned ? ' md-copy-btn--pinned' : ''}`}
      onClick={copy}
    >
      {copied ? '已复制' : label}
    </button>
  )
}

/** 可复制宿主：hover 浮复制按钮；右键弹出并钉住浮层（pinned，点宿主之外任意处收起）——
 *  触屏/触控板长按等手势不产生 hover 态，右键是可靠的替代入口。 */
export function CopyableHost({ text, label, className = '', children }: {
  text: string
  label?: string
  className?: string
  children: React.ReactNode
}) {
  const [pinned, setPinned] = useState(false)
  const hostRef = useRef<HTMLSpanElement>(null)
  // pinned 时全局监听 pointerdown：落在本宿主之外即收起（capture 先于业务 handler 跑）
  useEffect(() => {
    if (!pinned) return
    const onDocPointerDown = (e: PointerEvent) => {
      const el = hostRef.current
      if (!el || (e.target instanceof Node && el.contains(e.target))) return
      setPinned(false)
    }
    window.addEventListener('pointerdown', onDocPointerDown, true)
    return () => window.removeEventListener('pointerdown', onDocPointerDown, true)
  }, [pinned])
  return (
    <span
      ref={hostRef}
      className={`md-copy-host${className ? ` ${className}` : ''}`}
      onContextMenu={(e) => {
        e.preventDefault()
        setPinned(true)
      }}
    >
      {children}
      <CopyButton text={text} label={label} pinned={pinned} />
    </span>
  )
}

/** 可点击的本地文件链接（路径文本/行内代码/markdown 链接共用）：点击直开预览，
 *  hover/右键浮「复制路径」——复制纯路径文本，可直接粘贴到资源管理器/终端。 */
function LocalFileLink({ path, children }: { path: string; children: React.ReactNode }) {
  return (
    <CopyableHost text={path} label="复制路径">
      <a
        href="#"
        className="local-file-link"
        data-tip="点击预览 · 右键可复制路径"
        onClick={(e) => {
          e.preventDefault()
          openFilePreview(path)
        }}
      >
        {children}
      </a>
    </CopyableHost>
  )
}

// ==================== 外链打开与复制 ====================
// 桌面壳 webview 拦 window.open/target=_blank 新窗口：<a target="_blank"> 点击无响应、
// 链接打不开。点击改经壳 IPC open_external 由系统默认浏览器/邮件客户端打开；普通
// 浏览器（网页入口）无 __TAURI__，直接 window.open。mailto:// 双斜杠是模型常见笔误，
// 打开与复制前统一规范化为 mailto:，否则邮件客户端把 // 当域名。
// （window.__TAURI__ 类型声明在 FilePreview.tsx 的全局 interface Window，勿重复声明。）

function normalizeExternalUrl(href: string): string {
  // GFM autolink 会把紧跟 URL 的全角标点/加号吞进 href（…/107）+ → %EF%BC%89+），
  // decode 后裁掉尾部噪声，避免复制和打开时带上不可见编码尾巴。
  let decoded = href
  try {
    decoded = decodeURIComponent(href)
  } catch {
    // 含非法百分号序列时保留原样，不阻断复制/打开
  }
  const cleaned = decoded.replace(/[，。；：！？（）【】《》「」『’+”+、]+$/, '')
  return cleaned.replace(/^mailto:\/\//i, 'mailto:')
}

async function openExternalUrl(href: string): Promise<void> {
  const url = normalizeExternalUrl(href)
  const invoke = window.__TAURI__?.core.invoke
  if (invoke) {
    try {
      await invoke('open_external', { url })
      return
    } catch {
      // 壳侧拒绝/失败（如协议被白名单拦）回落 window.open，浏览器环境由此兜底
    }
  }
  window.open(url, '_blank', 'noopener,noreferrer')
}

/** 外链视图：点击经系统默认应用打开；hover/右键浮出「复制」，一键复制规范化后的真实 URL
 *  （选中链接文字复制只能拿到显示文本，[标题](url) 形式的 markdown 链接尤其如此）。 */
function ExternalLinkView({ href, children }: { href: string; children: React.ReactNode }) {
  return (
    <CopyableHost className="md-ext-link" text={normalizeExternalUrl(href)} label="复制链接">
      <a
        href={normalizeExternalUrl(href)}
        data-tip="系统默认浏览器打开 · 右键可复制链接"
        onClick={(e) => {
          e.preventDefault()
          void openExternalUrl(href)
        }}
      >
        {children}
      </a>
    </CopyableHost>
  )
}

/** react-markdown components 覆盖表（pre 拦截 → CodeBlock；code 仅行内；a 拦截本地路径与外链）。 */
export function useMarkdownComponents() {
  return useMemo(() => ({
    // 块级代码：拦截 pre，提取内层 code 的 props 交给高亮器
    pre: ({ children }: { children?: React.ReactNode }) => {
      const child = React.Children.toArray(children)[0] as React.ReactElement<{
        className?: string
        children?: React.ReactNode
      }> | undefined
      // react-markdown v10 下子元素的 type 是 code 覆盖组件（函数）而非字符串 'code'，
      // 不能用 child.type === 'code' 判块级——只要 pre 里包的是元素就走 CodeBlock
      if (!child || typeof child.type === 'string' && child.type !== 'code') {
        return <pre>{children}</pre>
      }
      return <CodeBlock className={child.props.className}>{child.props.children}</CodeBlock>
    },
    // 行内代码（块级已被 pre 拦截，不会到达这里）：整段是本地路径时变成可点击
    code: ({ children }: { children?: React.ReactNode }) => {
      const text = String(children ?? '')
      const path = localPathOf(text)
      if (path) return <LocalFileLink path={path}>{text}</LocalFileLink>
      return <code className="inline-code">{children}</code>
    },
    // 链接：remarkLocalFileLinks 造的节点（路径在 data 里）与 file:/// 写法直开预览；
    // 其余仅放行 http(s)/mailto/锚点/站内相对路径，别的协议降级为纯文本（防 javascript: 注入）。
    // 锚点/无协议链接（模型常写 [路径](#)）的链接文本本身是本地路径时也直开预览（评审后实测修复：
    // 模型把目录写成 markdown 链接外壳，href=# 判不出路径，目录预览永远不弹）。
    a: ({ node, href, children }: {
      node?: { data?: unknown }
      href?: string
      children?: React.ReactNode
    }) => {
      const data = node?.data as { himateLocalFile?: string } | undefined
      const text = React.Children.toArray(children)
        .map((c) => (typeof c === 'string' ? c : ''))
        .join('')
      const local = data?.himateLocalFile
        ?? localHrefOf(href)
        ?? (href && !/^(https?:\/\/|mailto:)/i.test(href) && text ? localPathOf(text) : null)
      if (local) return <LocalFileLink path={local}>{children}</LocalFileLink>
      // http(s)/mailto：走 ExternalLinkView（桌面壳系统打开 + hover 复制链接）
      if (href && /^(https?:\/\/|mailto:)/i.test(href)) {
        return <ExternalLinkView href={href}>{children}</ExternalLinkView>
      }
      // 锚点/站内相对路径：同页导航，桌面壳与浏览器行为一致，不给 target
      if (href && /^(#|\/)/i.test(href)) return <a href={href}>{children}</a>
      return <span>{children}</span>
    },
  }), [])
}

/** 共享 Markdown 渲染：className 由调用方给（气泡用 message-text，预览用 file-preview__md）。
 *  memo（2026-12-21 切会话卡顿修复）：text 引用不变时跳过 react-markdown+hljs 全量重解析——
 *  切会话冷加载后 20 条消息的 memo 全失效、每条重跑 markdown 解析是首屏大卡的次因；
 *  流式期间其他消息 text 引用不变，memo 同时挡住连带重渲染。
 *  流式节流（2026-12-22）：流式期间 text 每 delta 变一次（SSE 每 100-30ms 一帧），
 *  react-markdown 全量重解析整段文本+重建组件树，长回复越到后面每帧开销越大——
 *  桌面端 WebKitGTK 比 Chromium 慢，体感卡顿。非流式场景（切会话/历史加载）text
 *  只提交一次，此节流不生效、不影响最终态渲染速度。 */
const STREAM_RENDER_INTERVAL_MS = 120

const MarkdownContent = memo(function MarkdownContent({
  text,
  className = 'message-text',
}: {
  text: string
  className?: string
}) {
  const components = useMarkdownComponents()
  const [renderText, setRenderText] = useState(text)
  // 最新 text 的引用锚（timeout 回调里读，不进 deps——text 变化不重排 timer）
  const pendingRef = useRef(text)
  pendingRef.current = text
  const timerRef = useRef<ReturnType<typeof setTimeout> | undefined>(undefined)
  // 上次实际渲染时刻（节流窗口基准；初始 0 使首个 delta 走立即渲染分支）
  const lastRenderAtRef = useRef(0)

  useEffect(() => {
    if (text === renderText) return
    // 与上一帧间隔 < 节流窗口 → 挂延后渲染的定时器；首帧（距上次渲染 > 窗口）立即渲染
    const sinceRender = Date.now() - lastRenderAtRef.current
    if (sinceRender < STREAM_RENDER_INTERVAL_MS) {
      // 定时器已排程：只更新锚值，到点渲染 pendingRef.current（自然合并窗口内的多次 delta）
      if (timerRef.current !== undefined) return
      timerRef.current = setTimeout(() => {
        timerRef.current = undefined
        setRenderText(pendingRef.current)
        lastRenderAtRef.current = Date.now()
      }, STREAM_RENDER_INTERVAL_MS - sinceRender)
      return
    }
    // 首帧立即渲染：流式首字到达不用等节流窗口，观感与原来一致
    lastRenderAtRef.current = Date.now()
    setRenderText(text)
  }, [text, renderText])

  // 卸载时清理挂起的定时器；防抖窗口里的 text 是渲染中间态，丢弃即可
  useEffect(() => () => {
    if (timerRef.current !== undefined) clearTimeout(timerRef.current)
  }, [])

  return (
    <div className={className}>
      <ReactMarkdown
        remarkPlugins={[remarkGfm, remarkLocalFileLinks]}
        // 关掉默认 URL 过滤让 file:/// 能到 a 覆盖；放行白名单在 a 覆盖里自己把守
        urlTransform={(url) => url}
        components={components}
      >
        {renderText}
      </ReactMarkdown>
    </div>
  )
})

export default MarkdownContent
