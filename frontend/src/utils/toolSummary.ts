/**
 * 工具调用的一行人话摘要：按工具名映射动词 + 提取关键参数（query/url/path/command 等），
 * 给回复过程折叠组（TurnProcess）的工具行摘要用。解析失败/未知工具回退为截断的原始参数。
 */

/** 工具名 → 展示动词（未列出的用工具名原文） */
const VERBS: Record<string, string> = {
  webSearch: '联网搜索',
  web_fetch: '抓取网页',
  readFile: '读取文件',
  writeFile: '写入文件',
  editFile: '修改文件',
  listDir: '查看目录',
  grep: '检索文件',
  parseDocument: '解析文档',
  generateImage: '生成图片',
  polishPrompt: '润色提示词',
  generatePpt: '生成 PPT',
  textToSpeech: '文本转语音',
  loadSkill: '加载技能',
  readSkillResource: '读取技能文件',
  runCommand: '执行命令',
  executeCommand: '执行命令',
  shell: '执行命令',
  saveMemory: '保存记忆',
  recallMemory: '检索记忆',
  saveSharedMemory: '保存共享记忆',
  recallSharedMemory: '检索共享记忆',
  rewriteMemory: '整理长期记忆',
  saveUserProfile: '更新用户画像',
  recallHistory: '检索历史归档',
  claimCoupon: '领取外卖券',
  queryCouponHistory: '查询领券记录',
  checkCouponAuth: '检查美团认证',
  startCouponLogin: '发送验证码',
  verifyCouponLogin: '提交验证码',
  resendCouponSms: '重发验证码',
}

/** 工具名 → 行内显示名（TurnProcess 行首的等宽标签）。
 *  只收「原名太长」的：executeCommand 这类长标识在窄行里挤占摘要空间，
 *  缩短为 exec 后与 command 参数摘要并列更清爽。未列出的用原名。 */
const DISPLAY_NAMES: Record<string, string> = {
  executeCommand: 'exec',
  executeCommandBackground: 'exec-bg',
  checkJob: 'job',
}

/** 取工具的行内显示名（未映射的返回原名） */
export function toolDisplayName(name: string): string {
  return DISPLAY_NAMES[name] ?? name
}

/** 各工具的关键参数键（按优先级取第一个非空值） */
const KEY_KEYS: Record<string, string[]> = {
  webSearch: ['query', 'searchTerms', 'keyword'],
  web_fetch: ['url'],
  readFile: ['path', 'filePath', 'file'],
  writeFile: ['path', 'filePath', 'file'],
  editFile: ['path', 'filePath', 'file'],
  listDir: ['path', 'dir', 'directory'],
  grep: ['pattern', 'regex', 'query'],
  parseDocument: ['path', 'filePath'],
  loadSkill: ['name', 'skill'],
  readSkillResource: ['path', 'file', 'resource'],
  runCommand: ['command', 'cmd'],
  executeCommand: ['command', 'cmd'],
  shell: ['command', 'cmd'],
  saveSharedMemory: ['content', 'memory', 'info'],
  recallSharedMemory: ['query', 'keyword'],
  recallHistory: ['query', 'question'],
  startCouponLogin: ['phone'],
  verifyCouponLogin: ['code'],
  generateImage: ['prompt', 'description'],
  polishPrompt: ['request', 'prompt'],
  generatePpt: ['topic', 'title', 'prompt'],
  textToSpeech: ['text'],
}

/** 从工具入参 JSON 里提取一行摘要（如「联网搜索：小米 SU7 续航」）；解析失败回退截断原文。 */
export function summarizeToolCall(name: string, input: string | undefined, maxLen = 64): string {
  const verb = VERBS[name] ?? name
  let detail = ''
  if (input) {
    try {
      const args = JSON.parse(input) as Record<string, unknown>
      for (const key of KEY_KEYS[name] ?? []) {
        const value = args[key]
        if (typeof value === 'string' && value.trim()) {
          detail = value.trim()
          break
        }
      }
      if (!detail) {
        // 无映射键：取第一个字符串值兜底
        for (const value of Object.values(args)) {
          if (typeof value === 'string' && value.trim()) {
            detail = value.trim()
            break
          }
        }
      }
    } catch {
      detail = input.trim()
    }
  }
  if (!detail) return verb
  if (detail.length > maxLen) detail = detail.slice(0, maxLen) + '…'
  // 单行化：参数里的换行压成空格
  detail = detail.replace(/\s+/g, ' ')
  return `${verb}：${detail}`
}

/** 工具执行的友好耗时（毫秒 → 1.2s / 840ms） */
export function formatToolDuration(ms: number | undefined): string | null {
  if (ms == null || ms < 0) return null
  return ms >= 1000 ? `${(ms / 1000).toFixed(1)}s` : `${ms}ms`
}
