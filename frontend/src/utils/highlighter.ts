/**
 * hljs 按需注册（2026-12-21 桌面版性能 P0）。
 *
 * react-syntax-highlighter 默认入口打包全部 197 种语言；此处改用 Light 入口，
 * 只注册实际会用到的子集。未注册语言由 lowlight 回落 plaintext（纯文本，不高亮）。
 *
 * 新增语言：在 LANGUAGES 里加一行即可，不要回退到全量 import。
 */
import type { ComponentType } from 'react'
import SyntaxHighlighter from 'react-syntax-highlighter/dist/esm/light'
import java from 'react-syntax-highlighter/dist/esm/languages/hljs/java'
import typescript from 'react-syntax-highlighter/dist/esm/languages/hljs/typescript'
import javascript from 'react-syntax-highlighter/dist/esm/languages/hljs/javascript'
import json from 'react-syntax-highlighter/dist/esm/languages/hljs/json'
import xml from 'react-syntax-highlighter/dist/esm/languages/hljs/xml'
import yaml from 'react-syntax-highlighter/dist/esm/languages/hljs/yaml'
import bash from 'react-syntax-highlighter/dist/esm/languages/hljs/bash'
import markdown from 'react-syntax-highlighter/dist/esm/languages/hljs/markdown'
import python from 'react-syntax-highlighter/dist/esm/languages/hljs/python'
import sql from 'react-syntax-highlighter/dist/esm/languages/hljs/sql'
import css from 'react-syntax-highlighter/dist/esm/languages/hljs/css'
import scss from 'react-syntax-highlighter/dist/esm/languages/hljs/scss'
import go from 'react-syntax-highlighter/dist/esm/languages/hljs/go'
import rust from 'react-syntax-highlighter/dist/esm/languages/hljs/rust'
import kotlin from 'react-syntax-highlighter/dist/esm/languages/hljs/kotlin'
import powershell from 'react-syntax-highlighter/dist/esm/languages/hljs/powershell'
import diff from 'react-syntax-highlighter/dist/esm/languages/hljs/diff'
import ini from 'react-syntax-highlighter/dist/esm/languages/hljs/ini'
import dockerfile from 'react-syntax-highlighter/dist/esm/languages/hljs/dockerfile'
import plaintext from 'react-syntax-highlighter/dist/esm/languages/hljs/plaintext'

const LANGUAGES: Record<string, unknown> = {
  java,
  typescript,
  tsx: typescript,
  javascript,
  js: javascript,
  json,
  xml,
  html: xml,
  svg: xml,
  yaml,
  yml: yaml,
  bash,
  sh: bash,
  shell: bash,
  markdown,
  md: markdown,
  python,
  sql,
  css,
  scss,
  go,
  rust,
  kotlin,
  kt: kotlin,
  powershell,
  ps1: powershell,
  diff,
  ini,
  toml: ini,
  dockerfile,
  docker: dockerfile,
  plaintext,
  text: plaintext,
}

for (const [name, def] of Object.entries(LANGUAGES)) {
  SyntaxHighlighter.registerLanguage(name, def as never)
}

export default SyntaxHighlighter

/** 与 SyntaxHighlighter 同源的样式表类型（供调用方传 style 时保持类型一致）。 */
export type HighlightStyle = ComponentType<{ children?: React.ReactNode }>
