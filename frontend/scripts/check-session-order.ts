/**
 * 侧栏排序规则自检（无框架：node frontend/scripts/check-session-order.ts）
 * 钉住两条口径：
 *  1) 正在运行的会话恒排分区最前
 *  2) 其余按 updatedAt 倒序（点开会话上浮仍生效）
 */
import assert from 'node:assert/strict'
import { sortSessionsByRecency } from '../src/utils/sessionOrder.ts'

const s = (id: string, updatedAt: number) => ({ id, updatedAt })

// running 恒在最前，即使它的 updatedAt 最旧
{
  const out = sortSessionsByRecency(
    [s('old', 100), s('running', 1), s('new', 200)],
    new Set(['running']),
  )
  assert.deepEqual(out.map((x) => x.id), ['running', 'new', 'old'])
}

// 没有 running 时就是纯 updatedAt 倒序
{
  const out = sortSessionsByRecency([s('a', 1), s('b', 3), s('c', 2)], new Set())
  assert.deepEqual(out.map((x) => x.id), ['b', 'c', 'a'])
}

// 多个 running 之间仍按 updatedAt 倒序
{
  const out = sortSessionsByRecency(
    [s('r1', 5), s('x', 9), s('r2', 7)],
    new Set(['r1', 'r2']),
  )
  assert.deepEqual(out.map((x) => x.id), ['r2', 'r1', 'x'])
}

// 不改原数组
{
  const input = [s('a', 1), s('b', 2)]
  sortSessionsByRecency(input, new Set(['b']))
  assert.deepEqual(input.map((x) => x.id), ['a', 'b'])
}

console.log('sessionOrder 自检通过')
