import { useState } from 'react'

/** 可预览的文件类工具（与后端 FileTools 的 @Tool 方法名对齐） */
const PREVIEWABLE_TOOLS = new Set(['readFile', 'writeFile', 'editFile'])

/** 可预览扩展名（与后端 FilePreviewController.kindOf 对齐） */
const PREVIEWABLE_EXTS = new Set([
  'md', 'markdown', 'html', 'htm', 'svg', 'png', 'jpg', 'jpeg', 'gif', 'webp', 'bmp', 'ico',
  'docx', 'txt', 'log', 'json', 'xml', 'yml', 'yaml', 'csv', 'ini', 'conf',
  'java', 'kt', 'ts', 'tsx', 'js', 'jsx', 'py', 'go', 'rs', 'c', 'h', 'cpp',
  'cs', 'sh', 'bat', 'ps1', 'sql', 'css', 'toml', 'properties', 'gradle',
])

/** 从文件类工具的 input JSON 里取可预览的 path；不可预览返回 null */
export function previewablePathOf(name: string, input?: string): string | null {
  if (!input || !PREVIEWABLE_TOOLS.has(name)) return null
  try {
    const parsed = JSON.parse(input) as { path?: unknown }
    if (typeof parsed.path !== 'string' || !parsed.path) return null
    const dot = parsed.path.lastIndexOf('.')
    const ext = dot < 0 ? '' : parsed.path.slice(dot + 1).toLowerCase()
    return PREVIEWABLE_EXTS.has(ext) ? parsed.path : null
  } catch {
    return null
  }
}

// ==================== edit 类工具的红绿 diff 视图（借鉴 pi：diff 只进 UI 不回模型） ====================

interface EditPair {
  oldText: string
  newText: string
}

/** 从 editFile（扁平 old_text/new_text）与 editFileBatch（edits_json 数组）的 input 里解析替换对 */
export function editDiffPairsOf(name: string, input?: string): EditPair[] {
  if (!input) return []
  try {
    const parsed = JSON.parse(input) as { old_text?: unknown; new_text?: unknown; edits_json?: unknown }
    if (name === 'editFile' && typeof parsed.old_text === 'string') {
      return [{ oldText: parsed.old_text, newText: typeof parsed.new_text === 'string' ? parsed.new_text : '' }]
    }
    if (name === 'editFileBatch' && typeof parsed.edits_json === 'string') {
      const arr = JSON.parse(parsed.edits_json) as Array<{ old_text?: unknown; new_text?: unknown }>
      return arr
        .filter((e) => typeof e?.old_text === 'string')
        .map((e) => ({ oldText: e.old_text as string, newText: typeof e.new_text === 'string' ? e.new_text : '' }))
    }
    return []
  } catch {
    return []
  }
}

/** 逐行着色的 diff 块：旧内容红删、新内容绿加 */
export function EditDiff({ name, input }: { name?: string; input?: string }) {
  const pairs = editDiffPairsOf(name ?? '', input)
  return (
    <div className="turn-process__diff" role="region" aria-label="修改内容 diff">
      {pairs.map((pair, i) => (
        <div key={i} className="turn-process__diff-pair">
          {pairs.length > 1 && <span className="turn-process__diff-no">第 {i + 1} 处</span>}
          {pair.oldText.split('\n').map((line, j) => (
            <div key={`d${j}`} className="turn-process__diff-line turn-process__diff-line--del">{line || ' '}</div>
          ))}
          {pair.newText.split('\n').map((line, j) => (
            <div key={`a${j}`} className="turn-process__diff-line turn-process__diff-line--add">{line || ' '}</div>
          ))}
        </div>
      ))}
    </div>
  )
}

/** git diff 的 unified diff 输出解析：识别 `=== 已暂存（staged）===` 段头与 hunk/file 头，逐行分类。
 *  只需要着色，不需要精确行号——按首字符判类型足够，且能容忍 git 输出被截断。 */
export type GitDiffLineKind = 'file' | 'hunk' | 'add' | 'del' | 'meta'

export interface GitDiffLine {
  kind: GitDiffLineKind
  text: string
}

export interface GitDiffSection {
  /** 段标题（如「已暂存（staged）」）；单段输出为 null */
  title: string | null
  lines: GitDiffLine[]
}

export function parseGitDiff(output?: string): GitDiffSection[] {
  if (!output || !output.trim()) return []
  const sections: GitDiffSection[] = []
  let current: GitDiffSection = { title: null, lines: [] }
  let sawDiffMarker = false
  for (const raw of output.split('\n')) {
    const line = raw.replace(/\r$/, '')
    const header = /^===\s*(.+?)\s*===$/.exec(line)
    if (header) {
      if (current.lines.length > 0) sections.push(current)
      current = { title: header[1], lines: [] }
      continue
    }
    if (line === '') continue
    let kind: GitDiffLineKind = 'meta'
    if (line.startsWith('+++') || line.startsWith('---')) kind = 'file'
    else if (line.startsWith('@@')) kind = 'hunk'
    else if (line.startsWith('+')) kind = 'add'
    else if (line.startsWith('-')) kind = 'del'
    if (kind !== 'meta') sawDiffMarker = true
    current.lines.push({ kind, text: line })
  }
  if (current.lines.length > 0) sections.push(current)
  // 没有任何 diff 特征（文件头/hunk 头/增删行）就说明这不是 diff——
  // 报错提示、「没有变更」之类纯文本必须原样交回上层走普通 IO 折叠，不能被着色成 diff。
  if (!sawDiffMarker) return []
  return sections
}

/** 该工具的输出是否值得用 git diff 视图展示（避免把报错/空结果渲染成空 diff 块）。 */
export function hasGitDiffOutput(name: string, output?: string): boolean {
  if (name !== 'gitDiff' || !output) return false
  return parseGitDiff(output).length > 0
}

/** git 工具卡的 diff 视图：复用 EditDiff 的红绿口径，但按 unified diff 的语义着色。
 *  仅在工具有 diff 内容时渲染；空输出（无变更/报错）交回上层走普通 IO 折叠。 */
export function GitDiffView({ output }: { output?: string }) {
  const sections = parseGitDiff(output)
  if (sections.length === 0) return null
  return (
    <div className="turn-process__diff" role="region" aria-label="git 变更内容">
      {sections.map((section, i) => (
        <div key={i} className="turn-process__diff-pair">
          {section.title && <span className="turn-process__diff-no">{section.title}</span>}
          {section.lines.map((line, j) => (
            <div
              key={j}
              className={
                line.kind === 'add'
                  ? 'turn-process__diff-line turn-process__diff-line--add'
                  : line.kind === 'del'
                    ? 'turn-process__diff-line turn-process__diff-line--del'
                    : line.kind === 'hunk' || line.kind === 'file'
                      ? 'turn-process__diff-line turn-process__diff-line--head'
                      : 'turn-process__diff-line'
              }
            >
              {line.text || ' '}
            </div>
          ))}
        </div>
      ))}
    </div>
  )
}

/** 原始输入/输出折叠块：短文本直接展开，长文本默认收起（点按展开），排障时看全量。 */
export function CollapsibleIO({ kind, text }: { kind: 'in' | 'out'; text: string }) {
  const [expanded, setExpanded] = useState(text.length <= 400)
  if (!expanded) {
    return (
      <button
        type="button"
        className={`turn-process__io-toggle turn-process__io-toggle--${kind}`}
        onClick={() => setExpanded(true)}
      >
        {kind === 'in' ? '展开原始输入' : '展开原始输出'}（{text.length} 字符）
      </button>
    )
  }
  return (
    <>
      <pre className={`turn-process__io turn-process__io--${kind}`}>{text}</pre>
      {text.length > 400 && (
        <button type="button" className="turn-process__io-toggle" onClick={() => setExpanded(false)}>
          收起
        </button>
      )}
    </>
  )
}
