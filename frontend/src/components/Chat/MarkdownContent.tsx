import React, { useMemo } from 'react'
import ReactMarkdown from 'react-markdown'
import remarkGfm from 'remark-gfm'
import SyntaxHighlighter from 'react-syntax-highlighter'
import { atelierForestDark, atelierForestLight } from 'react-syntax-highlighter/dist/esm/styles/hljs'
import { useThemeStore, resolveTheme } from '../../stores/themeStore'
import { MermaidBlock, SvgBlock } from './DiagramBlock'

/**
 * 共享 Markdown 渲染组件：聊天气泡（MessageItem）与文件预览（FilePreview）共用
 * 同一套管线——remark-gfm + CodeBlock 拦截（mermaid/svg 代码块内联渲染成图，
 * 其余语法高亮）。排版样式消费 .message-text 下的既有 CSS，明暗随主题 token。
 */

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
  // 高亮配色与代码块底色随生效主题（底色 var(--color-codeblock-bg) 在 index.css 分主题定义）
  const themePref = useThemeStore((s) => s.themePref)
  const systemDark = useThemeStore((s) => s.systemDark)
  const lightMode = resolveTheme(themePref, systemDark).startsWith('light')

  // 结构图直接渲染成图（mermaid 走官方渲染器；svg 带预览/源码切换），失败回落源码
  if (language === 'mermaid') return <MermaidBlock code={codeString} lightMode={lightMode} />
  if (language === 'svg') return <SvgBlock code={codeString} lightMode={lightMode} />

  return (
    <SyntaxHighlighter
      style={lightMode ? atelierForestLight : atelierForestDark}
      language={language || 'text'}
      PreTag="div"
      customStyle={{
        margin: '6px 0',
        borderRadius: '8px',
        fontSize: '13px',
        background: 'var(--color-codeblock-bg)',
        border: '1px solid var(--color-border)',
      }}
      codeTagProps={{ style: { textShadow: 'none' } }}
    >
      {codeString}
    </SyntaxHighlighter>
  )
}

/** react-markdown components 覆盖表（pre 拦截 → CodeBlock；code 仅行内）。 */
export function useMarkdownComponents() {
  return useMemo(() => ({
    // 块级代码：拦截 pre，提取内层 code 的 props 交给高亮器
    pre: ({ children }: { children?: React.ReactNode }) => {
      const child = React.Children.toArray(children)[0] as React.ReactElement<{
        className?: string
        children?: React.ReactNode
      }> | undefined
      if (!child || child.type !== 'code') {
        return <pre>{children}</pre>
      }
      return <CodeBlock className={child.props.className}>{child.props.children}</CodeBlock>
    },
    // 行内代码（块级已被 pre 拦截，不会到达这里）
    code: ({ children }: { children?: React.ReactNode }) => (
      <code className="inline-code">{children}</code>
    ),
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
      <ReactMarkdown remarkPlugins={[remarkGfm]} components={components}>
        {text}
      </ReactMarkdown>
    </div>
  )
}
