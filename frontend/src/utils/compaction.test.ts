import { describe, expect, it } from 'vitest'

import { llmRetryText } from './compaction'

/** 上游瞬态重试提示（notice(llm_retry)）：顶栏用短句、横幅带补充说明，二者共用同一份措辞。 */
describe('llmRetryText', () => {
  it('限流：原因、等待秒数与第几次', () => {
    expect(llmRetryText({ attempt: 2, attemptsMax: 4, backoffMs: 1000, errorCode: 'RATE_LIMIT' }))
      .toBe('上游限流，1 秒后自动重试（第 2/4 次）。已生成的内容不受影响')
    expect(llmRetryText({ attempt: 2, attemptsMax: 4, backoffMs: 1000, errorCode: 'RATE_LIMIT' }, true))
      .toBe('上游限流，1 秒后自动重试（第 2/4 次）')
  })

  it('半秒显示为小数，其余服务出错与网络抖动各有措辞', () => {
    expect(llmRetryText({ attempt: 1, attemptsMax: 4, backoffMs: 500, errorCode: 'SERVER' }))
      .toBe('上游服务出错，0.5 秒后自动重试（第 1/4 次）。已生成的内容不受影响')
    expect(llmRetryText({ attempt: 3, attemptsMax: 4, backoffMs: 2000, errorCode: 'TRANSPORT' }, true))
      .toBe('网络连接不稳定，2 秒后自动重试（第 3/4 次）')
    expect(llmRetryText({ errorCode: 'EMPTY_RESPONSE' }, true)).toBe('模型返回了空响应')
  })

  it('未知分类与缺字段不报错也不带多余标点', () => {
    expect(llmRetryText({}, true)).toBe('上游服务波动')
    expect(llmRetryText({ attempt: 1, backoffMs: 4000, errorCode: 'SOMETHING_NEW' }, true))
      .toBe('上游服务波动，4 秒后自动重试（第 1 次）')
  })
})
