import { describe, expect, it } from 'vitest'
import { comboLabel, isInTextInput, parseCombo } from '../../../utils/shortcuts'

describe('parseCombo', () => {
  it('解析修饰键与单键', () => {
    expect(parseCombo('ctrl+z')).toEqual({ ctrl: true, meta: false, alt: false, shift: false, key: 'z' })
  })

  it('支持 mod / cmd / alt 等别名', () => {
    const p = parseCombo('mod+shift+k')
    // mod 在非 mac 环境展开成 ctrl，在 mac 展开成 meta——两者必居其一
    expect(p.shift).toBe(true)
    expect(p.key).toBe('k')
    expect(p.ctrl || p.meta).toBe(true)
  })

  it('大小写与空白不敏感', () => {
    expect(parseCombo('  Ctrl + Z  ').key).toBe('z')
  })

  it('命名键落到小写 key', () => {
    expect(parseCombo('ctrl+arrowdown').key).toBe('arrowdown')
    expect(parseCombo('ctrl+escape').key).toBe('escape')
  })

  it('无修饰键的单键也能解析（如 F1）', () => {
    const p = parseCombo('f1')
    expect(p.key).toBe('f1')
    expect(p.ctrl || p.meta || p.alt || p.shift).toBe(false)
  })
})

describe('isInTextInput', () => {
  it('null 不算输入控件', () => {
    expect(isInTextInput(null)).toBe(false)
  })
})

describe('comboLabel', () => {
  it('组合键转成可读文案（含 Shift 与末位字母）', () => {
    const label = comboLabel('ctrl+shift+k')
    expect(label).toContain('Shift')
    expect(label.toUpperCase()).toContain('K')
  })

  it('单字符键保留原字符', () => {
    expect(comboLabel('ctrl+/')).toContain('/')
  })

  it('Escape 显示为 Esc', () => {
    expect(comboLabel('escape')).toBe('Esc')
  })
})
