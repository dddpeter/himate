import React, { useMemo, useState } from 'react'
import ReactMarkdown from 'react-markdown'
import remarkGfm from 'remark-gfm'
import SyntaxHighlighter from 'react-syntax-highlighter'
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

/** 可点击的本地文件链接（路径文本/行内代码/markdown 链接共用） */
function LocalFileLink({ path, children }: { path: string; children: React.ReactNode }) {
  return (
    <a
      href="#"
      className="local-file-link"
      data-tip="点击预览"
      onClick={(e) => {
        e.preventDefault()
        openFilePreview(path)
      }}
    >
      {children}
    </a>
  )
}

/** react-markdown components 覆盖表（pre 拦截 → CodeBlock；code 仅行内；a 拦截本地路径）。 */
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
      if (href && /^(https?:\/\/|mailto:|#|\/)/i.test(href)) {
        return <a href={href} target={href.startsWith('#') ? undefined : '_blank'} rel="noreferrer">{children}</a>
      }
      return <span>{children}</span>
    },
  }), [])
}

/** 共享 Markdown 渲染：className 由调用方给（气泡用 message-text，预览用 file-preview__md）。 */
export default function MarkdownContent({
  text,
  className = 'message-text',
}: {
  text: string
  className?: string
}) {
  const components = useMarkdownComponents()
  return (
    <div className={className}>
      <ReactMarkdown
        remarkPlugins={[remarkGfm, remarkLocalFileLinks]}
        // 关掉默认 URL 过滤让 file:/// 能到 a 覆盖；放行白名单在 a 覆盖里自己把守
        urlTransform={(url) => url}
        components={components}
      >
        {text}
      </ReactMarkdown>
    </div>
  )
}
