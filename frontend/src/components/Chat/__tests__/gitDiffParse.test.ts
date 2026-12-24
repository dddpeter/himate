import { describe, expect, it } from 'vitest'
import { hasGitDiffOutput, parseGitDiff } from '../ToolCallParts'

/** 后端 gitDiff scope=all 的真实输出形态（两段 + 每段 unified diff）。 */
const ALL_SCOPE = [
  '=== 已暂存（staged）===',
  'diff --git a/a.txt b/a.txt',
  'index 1111111..2222222 100644',
  '--- a/a.txt',
  '+++ b/a.txt',
  '@@ -1 +1 @@',
  '-old',
  '+new',
  '',
  '=== 未暂存（unstaged）===',
  'diff --git a/b.txt b/b.txt',
  '--- a/b.txt',
  '+++ b/b.txt',
  '@@ -1,2 +1,2 @@',
  ' keep',
  '-gone',
  '+here',
].join('\n')

describe('parseGitDiff', () => {
  it('按段头切分 staged / unstaged 两段', () => {
    const sections = parseGitDiff(ALL_SCOPE)
    expect(sections).toHaveLength(2)
    expect(sections[0].title).toBe('已暂存（staged）')
    expect(sections[1].title).toBe('未暂存（unstaged）')
  })

  it('逐行分类增删、文件头与 hunk 头', () => {
    const [staged] = parseGitDiff(ALL_SCOPE)
    const kinds = staged.lines.map((l) => l.kind)
    expect(kinds).toEqual(['meta', 'meta', 'file', 'file', 'hunk', 'del', 'add'])
    expect(staged.lines[5].text).toBe('-old')
    expect(staged.lines[6].text).toBe('+new')
  })

  it('段头自身不进内容行，上下文行归为 meta', () => {
    const sections = parseGitDiff(ALL_SCOPE)
    expect(sections.every((s) => s.lines.every((l) => !l.text.startsWith('===')))).toBe(true)
    expect(sections[1].lines.some((l) => l.text === ' keep' && l.kind === 'meta')).toBe(true)
  })

  it('无段头时整块作为单段（scope=staged 或 unstaged 的输出）', () => {
    const sections = parseGitDiff('diff --git a/c.txt b/c.txt\n--- a/c.txt\n+++ b/c.txt\n@@ -0,0 +1 @@\n+hi')
    expect(sections).toHaveLength(1)
    expect(sections[0].title).toBeNull()
    expect(sections[0].lines.filter((l) => l.kind === 'add')).toHaveLength(1)
  })

  it('空输出与空白输出都返回空数组', () => {
    expect(parseGitDiff(undefined)).toEqual([])
    expect(parseGitDiff('')).toEqual([])
    expect(parseGitDiff('   \n  ')).toEqual([])
  })

  it('报错提示不产生 diff 段（避免把错误渲染成空 diff 块）', () => {
    expect(parseGitDiff('没有变更（scope=all）')).toEqual([])
    expect(parseGitDiff('git diff 执行失败：not a git repository')).toEqual([])
  })

  it('CRLF 输出不会让行尾 \\r 干扰分类', () => {
    const sections = parseGitDiff('diff --git a/a.txt b/a.txt\r\n--- a/a.txt\r\n+++ b/a.txt\r\n@@ -1 +1 @@\r\n-x\r\n+y\r\n')
    expect(sections[0].lines.map((l) => l.kind)).toEqual(['meta', 'file', 'file', 'hunk', 'del', 'add'])
    expect(sections[0].lines[5].text).toBe('+y')
  })

  it('超长 diff 被后端截断后仍能解析已到达的部分', () => {
    const truncated = 'diff --git a/a.txt b/a.txt\n--- a/a.txt\n+++ b/a.txt\n@@ -1,999 +1,999 @@\n-删了一半'
    const sections = parseGitDiff(truncated)
    expect(sections).toHaveLength(1)
    expect(sections[0].lines.at(-1)?.kind).toBe('del')
  })
})

describe('hasGitDiffOutput', () => {
  it('仅 gitDiff 且有可解析内容时为真', () => {
    expect(hasGitDiffOutput('gitDiff', ALL_SCOPE)).toBe(true)
    expect(hasGitDiffOutput('gitStatus', ALL_SCOPE)).toBe(false)
    expect(hasGitDiffOutput('gitDiff', '没有变更（scope=all）')).toBe(false)
    expect(hasGitDiffOutput('gitDiff', undefined)).toBe(false)
  })
})
