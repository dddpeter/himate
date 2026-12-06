import { useEffect, useRef, useState } from 'react'
import SyntaxHighlighter from 'react-syntax-highlighter'
import { atelierForestDark, atelierForestLight } from 'react-syntax-highlighter/dist/esm/styles/hljs'

/**
 * 结构图渲染块：消息里的 ```mermaid 与 ```svg 代码块不再裸展示源码，直接渲染成图。
 *
 * <p>mermaid 按需动态 import（包体 ~1MB，不进主 chunk）；渲染失败回落源码展示。
 * svg 为模型产出——不可信输入，渲染前剥 script/事件属性/javascript: 协议；
 * mermaid 走 securityLevel:'strict'（内置 sanitize）。
 */

/** mermaid 单例加载（首个 mermaid 块出现时才拉包）。 */
let mermaidLoader: Promise<typeof import('mermaid')['default']> | null = null
function loadMermaid() {
  mermaidLoader ??= import('mermaid').then((m) => m.default)
  return mermaidLoader
}

/** 渲染序号（mermaid.render 要求文档内唯一 id）。 */
let diagramSeq = 0

function DiagramSkeleton({ label }: { label: string }) {
  return (
    <div className="diagram-block diagram-block--loading">
      <span className="diagram-block__tag">{label}</span>
      <span>渲染中…</span>
    </div>
  )
}

function DiagramError({ label, code, lightMode }: { label: string; code: string; lightMode: boolean }) {
  return (
    <div className="diagram-block diagram-block--error">
      <span className="diagram-block__tag">{label} · 渲染失败，展示源码</span>
      <SyntaxHighlighter
        style={lightMode ? atelierForestLight : atelierForestDark}
        language="text"
        PreTag="div"
        customStyle={{ margin: 0, background: 'transparent', border: 'none' }}
        codeTagProps={{ style: { textShadow: 'none' } }}
      >
        {code}
      </SyntaxHighlighter>
    </div>
  )
}

function DiagramHeader({ label, showSource, onToggle }: { label: string; showSource: boolean; onToggle: () => void }) {
  return (
    <div className="diagram-block__bar">
      <span className="diagram-block__tag">{label}</span>
      <button type="button" className="diagram-block__toggle" onClick={onToggle}>
        {showSource ? '看图' : '源码'}
      </button>
    </div>
  )
}

/** ```mermaid 块：异步渲染成 SVG；失败/加载中回落源码。 */
export function MermaidBlock({ code, lightMode }: { code: string; lightMode: boolean }) {
  const [svg, setSvg] = useState('')
  const [failed, setFailed] = useState(false)
  const [showSource, setShowSource] = useState(false)
  const seq = useRef(++diagramSeq)

  useEffect(() => {
    let cancelled = false
    setSvg('')
    setFailed(false)
    ;(async () => {
      try {
        const mermaid = await loadMermaid()
        mermaid.initialize({
          startOnLoad: false,
          securityLevel: 'strict',
          theme: lightMode ? 'default' : 'dark',
          fontFamily: 'Segoe UI, PingFang SC, Microsoft YaHei, sans-serif',
        })
        const { svg: out } = await mermaid.render(`himate-mmd-${seq.current}`, code)
        if (!cancelled) setSvg(out)
      } catch {
        // 语法错误/渲染异常：回落源码（不吞——用户能看到原始 mermaid 自己排查）
        if (!cancelled) setFailed(true)
      }
    })()
    return () => {
      cancelled = true
    }
  }, [code, lightMode])

  if (failed) return <DiagramError label="Mermaid" code={code} lightMode={lightMode} />
  if (!svg) return <DiagramSkeleton label="Mermaid" />

  return (
    <div className="diagram-block">
      <DiagramHeader label="Mermaid" showSource={showSource} onToggle={() => setShowSource((v) => !v)} />
      {showSource ? (
        <SyntaxHighlighter
          style={lightMode ? atelierForestLight : atelierForestDark}
          language="mermaid"
          PreTag="div"
          customStyle={{ margin: 0, background: 'transparent', border: 'none' }}
          codeTagProps={{ style: { textShadow: 'none' } }}
        >
          {code}
        </SyntaxHighlighter>
      ) : (
        <div className="diagram-block__canvas" dangerouslySetInnerHTML={{ __html: svg }} />
      )}
    </div>
  )
}

/**
 * 模型产出的 SVG 不可信：剥 <script>、on* 事件属性与 javascript: 协议。
 * 本地 WebView2 场景下脚本注入即本机执行，渲染前必须过这层正则兜底
 * （不为此单引 DOMPurify 依赖）。
 */
function sanitizeSvg(code: string): string {
  return code
    .replace(/<script[\s\S]*?<\/script>/gi, '')
    .replace(/<script[^>]*\/?>/gi, '')
    .replace(/\son\w+\s*=\s*("[^"]*"|'[^']*'|[^\s>]+)/gi, '')
    .replace(/(href|xlink:href)\s*=\s*("|')\s*javascript:[^"']*\2/gi, '')
}

/** ```svg 块：直接渲染图形预览，可切源码。 */
export function SvgBlock({ code, lightMode }: { code: string; lightMode: boolean }) {
  const [showSource, setShowSource] = useState(false)
  const safe = sanitizeSvg(code)

  return (
    <div className="diagram-block">
      <DiagramHeader label="SVG 预览" showSource={showSource} onToggle={() => setShowSource((v) => !v)} />
      {showSource ? (
        <SyntaxHighlighter
          style={lightMode ? atelierForestLight : atelierForestDark}
          language="svg"
          PreTag="div"
          customStyle={{ margin: 0, background: 'transparent', border: 'none' }}
          codeTagProps={{ style: { textShadow: 'none' } }}
        >
          {code}
        </SyntaxHighlighter>
      ) : (
        <div className="diagram-block__canvas" dangerouslySetInnerHTML={{ __html: safe }} />
      )}
    </div>
  )
}
