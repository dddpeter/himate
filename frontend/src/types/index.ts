/** 消息角色 */
export type Role = 'user' | 'assistant'

/** 消息内容类型 */
export type MessageType = 'text' | 'file' | 'image' | 'audio' | 'ppt'

/**
 * 场景卡（PLAN-MEITUAN-COUPON 场景信封协议）：工具返回 {"copy","scene":{type,data}} 信封时，
 * 后端发 scene SSE 事件写入消息；随消息 JSON 持久化（localStorage + 服务端 blob），
 * 刷新/换窗/观看窗口都能重新渲染卡片。type 形如 "coupon.claimed"，data 由场景自定义。
 */
export interface ScenePayload {
  type: string
  data: Record<string, unknown>
}

/** 工具调用状态 */
export type ToolStatus = 'running' | 'completed' | 'error'

/** 待用户确认的危险操作（工具在服务端阻塞等待回执） */
export interface ConfirmRequest {
  confirmId: string
  /** 给人看的操作说明，如「覆盖敏感文件：xxx/package.json」 */
  description: string
  /** 原始命令/目标（shell 类卡片展示用；SSE 事件可能缺省） */
  command?: string
  /** 操作类别：write_file / edit_file / shell */
  kind: string
  /** 确认截止时刻（epoch ms；服务端对账时刷新，倒计时以它为准） */
  deadlineAt?: number
  /** 用户是否已回执（回执后按钮变为处理中，防止重复点击） */
  settled?: boolean
}

/** 单条工具调用记录 */
export interface ToolCall {
  id: string
  name: string
  input: string
  output?: string
  status: ToolStatus
  /** 发生时的 agent 轮次（tool_call 事件携带） */
  round?: number
  /** 执行耗时毫秒（tool_result 事件携带） */
  durationMs?: number
  /** 工具在等待用户确认时存在 */
  confirm?: ConfirmRequest
}

/** 一轮 LLM 调用完成的小计（round_stat SSE 事件；token 上游未返回时缺省） */
export interface RoundStat {
  round: number
  inputTokens?: number
  outputTokens?: number
  durationMs?: number
}

/** 搜索/抓取预算进度（progress SSE 事件；-1 = 该预算不在本链路生效，不展示） */
export interface ToolProgress {
  searchUsed: number
  searchMax: number
  fetchUsed: number
  fetchMax: number
  /** 工具轮数预算进度（-1 = 不生效；PLAN-LONG-TASK 轮 X/Y chip） */
  roundsUsed: number
  roundsMax: number
}

/** 模型思考片段（reasoning 模型 think 标签内内容） */
export interface ThinkingStep {
  id: string
  text: string
}

/** 单轮回复的 token 用量（SSE usage 事件；cachedTokens/contextWindow/contextTokens 服务端拿不到时不带） */
export interface UsageInfo {
  model: string
  /** 提供商名（徽章展示；服务端无档案/未迁移时缺省） */
  provider?: string
  /** 提供商品牌色（徽章圆点） */
  providerColor?: string
  inputTokens?: number
  outputTokens?: number
  cachedTokens?: number
  contextWindow?: number
  /**
   * 本轮结束时模型实际看到的上下文体量（服务端记忆窗口展示水位：真实用量锚点优先，legacy 估算兜底）。
   * inputTokens 是一轮内多次模型调用（工具循环）的累计值，带工具轮次时远大于真实上下文，
   * "上下文占用"只能按 contextTokens 算。
   */
  contextTokens?: number
  /** 本回合累计 token（各跳 input+output 累加，成本视角；与 contextTokens 占用口径分开） */
  turnCumulativeTokens?: number
  /** 本次回复的 agent 轮数（LLM 调用次数，含最终作答轮；done 前的 usage 事件携带权威终值） */
  rounds?: number
  /** 整条流的总耗时毫秒（首轮请求到完成） */
  durationMs?: number
}

/** 上下文自动压缩进度（notice 事件 type=compacting/compacted/compaction_failed） */
export interface CompactionNotice {
  /** compacting/compacted/compaction_failed=摘要压缩；degraded=工具输出占位降级；budget_*=轮数预算水位提醒；plan_saved=plan 模式计划已存档；llm_retry=上游瞬态故障自动重试 */
  type: 'compacting' | 'compacted' | 'compaction_failed' | 'degraded' | 'budget_half' | 'budget_low' | 'plan_saved' | 'llm_retry'
  /** plan_saved：存档文件绝对路径 */
  planPath?: string
  /** llm_retry：第几次重试 / 最多几次 / 等待毫秒数 / 上游错误分类（RATE_LIMIT、SERVER、TRANSPORT…） */
  attempt?: number
  attemptsMax?: number
  backoffMs?: number
  errorCode?: string
  /** 压缩前的消息条数 / 展示水位（真实用量锚点优先，legacy 估算兜底） */
  messageCount?: number
  estTokens?: number
  /** 压缩后保留的消息条数 / 展示水位 */
  keptCount?: number
  estTokensAfter?: number
  /** 本次归档的检查点序号（失败时为 0） */
  checkpointSeq?: number
  /** 本次折叠区字符数（degraded/failed 为 0）：纯数据体量口径，非 token 换算 */
  incrementTokens?: number
  /** 模型档案窗口 token（0=未配窗口） */
  contextWindow?: number
  /** 恒 0（增长门已废弃，字段保留兼容） */
  gateTokens?: number
  /** 触发原因：token-line=真实用量达线 / count-line=条数越线 / context-overflow=模型报超窗 / manual=手动 */
  reason?: 'growth-gate' | 'token-line' | 'count-line' | 'context-overflow' | 'manual'
  /** budget_* 事件：当前轮数与预算上限 */
  round?: number
  roundsMax?: number
  /** 本地接收时刻（兜底过期用） */
  receivedAt: number
}

/**
 * 回复过程时间线段（按 SSE 事件到达顺序追加，思考/解说/工具/技能按真实时序交替）。
 * tool 段的 id = toolCall.id，渲染时回查 message.toolCalls 取详情；
 * text 段 = 模型在两次工具调用之间输出的旁白（useSSE 在下一个 tool_call 到达时按
 * 正文游标切出），只进时间线不覆盖最终回答——正文气泡仍保留全文，最终回答也不进时间线。
 */
export interface TurnSegment {
  kind: 'thinking' | 'text' | 'tool' | 'skill' | 'subagent'
  /** thinking/text/skill 段自身 id；tool 段为 toolCall id；subagent 段为子代理 id */
  id: string
  /** thinking 段累积文本 / text 段本次旁白原文 */
  text?: string
  /** tool 段冗余工具名 / skill 段技能名（渲染免回查） */
  name?: string
  /** subagent 段：子代理 id（= id，冗余以便渲染层直接查详情） */
  workerId?: string
}

/**
 * 子代理过程明细（PLAN-SUBAGENT-VISUAL）。
 *
 * <p>子代理在自己的线程里跑，工具调用与模型轮次经后端桥转发到主会话 SSE。
 * 数据按子代理分组存放，主会话时间线只放一个 `kind='subagent'` 段占位——
 * 展开后看 turns（模型每轮输出）与 tools（工具调用明细）。
 */
export interface SubagentRun {
  /** 子代理 id（scout-/worker- 前缀） */
  id: string
  /** 档位：scout=只读侦察，worker=可写执行 */
  tier: string
  /** running=进行中，done/failed/timeout=终态 */
  status: string
  /** 模型轮次输出（按轮次序号） */
  turns?: { round: number; text: string }[]
  /** 工具调用明细 */
  tools?: {
    toolId: string
    toolName: string
    input?: string
    output?: string
    durationMs?: number
    done?: boolean
  }[]
}

/** 插话票据（interjection_undelivered 事件载荷项）：id 与 interjected 事件同源，前端按 id 对账 */
export interface InterjectionTicket {
  id?: string
  text: string
}

/** 聊天消息 */
export interface Message {
  id: string
  role: Role
  type: MessageType
  content: string
  fileName?: string
  fileUrl?: string
  /** 附件在服务端的路径（存储相对名或绝对路径）：点击文件行打开通用预览 */
  filePath?: string
  /** 多附件（新版字段）：旧单附件消息由 loadMessages 迁移为单元素数组 */
  files?: { name: string; path: string; url?: string; kind: 'image' | 'doc' }[]
  timestamp: number
  toolCalls?: ToolCall[]
  thinking?: ThinkingStep[]
  /** 回复过程时间线（思考/工具/技能按时序交替；useSSE 事件到达时写入，随消息持久化） */
  timeline?: TurnSegment[]
  /** 子代理过程明细（PLAN-SUBAGENT-VISUAL）：按子代理 id 分组，展开折叠组时读取 */
  subagents?: Record<string, SubagentRun>
  isStreaming?: boolean
  /** 本轮 token 用量（done 前由 usage 事件写入，气泡头部行尾展示） */
  usage?: UsageInfo
  /** 流式过程中的错误信息 */
  error?: string
  /** 错误码（SESSION_BUSY/FILE_PARSE/IMAGE_INVALID/UPSTREAM_PARAM_ERROR/UPSTREAM_FAIL/INTERNAL） */
  errorCode?: string
  /** 排队中（观看端发件箱 R3 + SESSION_BUSY 转排队 PLAN-SESSION-BUSY-QUEUE）：会话忙
   *  （另一窗口生成中 / 本端余热收尾 / 媒体生成占锁）时气泡挂「排队中」徽章，锁空自动发出 */
  queued?: boolean
  /** 上游原始错误 body（错误事件的 detail，折叠展示用于排障） */
  errorDetail?: string
  /** 该气泡已重试过（点重试清错保留过程后置位；气泡尾部挂「已重试」标记，随消息持久化） */
  retried?: boolean
  /** 场景卡（scene SSE 事件写入；随消息持久化，多窗口同步） */
  scene?: ScenePayload
  /** 本条消息用户指定的技能（用户气泡展示 chips；随消息持久化） */
  skills?: string[]
  /** 本轮已加载的技能名（skill SSE 事件与 loadSkill 工具调用写入；助手气泡技能卡） */
  skillsLoaded?: string[]
  /**
   * agent 轮数（LLM 调用次数，含最终作答轮）：round SSE 事件流式写入实时值，
   * usage 事件的 rounds 在 done 前给权威终值。无工具的普通回复为 1，UI 不展示。
   */
  agentRounds?: number
  /** 每轮 LLM 调用的小计（round_stat 事件；时序化气泡后不再按轮渲染小计，字段保留） */
  roundStats?: RoundStat[]
  /** 搜索/抓取预算进度（progress 事件；TurnProcess 组头 chips） */
  progress?: ToolProgress
  /** 生成中插话的用户消息（不打断注入下一轮；气泡带「已插话」→「已注入」标记） */
  interjected?: boolean
  /** 插话票据 id（服务端 interject 受理时生成）：consumed / undelivered 一律按它对账，同文本多条不误配 */
  interjectionId?: string
  /** 插话发出时服务端所在轮（round 事件到达该轮后标记为「已注入 · 第 N 轮」） */
  interjectedRound?: number
  /** 该插话是否已被模型看到（round 事件到达 interjectedRound 后置位） */
  interjectedConsumed?: boolean
  /** 插话未被模型看到（最终作答轮注入，无下一轮；interjection_undelivered 事件确认）——气泡标「未送达」，前端自动补发 */
  interjectionUndelivered?: boolean
  /** 自动续跑段号（BUDGET_EXHAUSTED 后自动补发「继续」的消息；用户气泡带弱样式段号标签） */
  autoResumeSegment?: number
  /** 用户停止（AbortError 收尾置位；TurnProcess 头部显示「已停止」，随消息持久化） */
  stopped?: boolean
}

/** 模型档案协议 */
export type ModelProtocol = 'openai' | 'anthropic' | 'hqai' | 'demo'

/** 用户自定义模型档案（服务端 SQLite model_providers 表存储） */
export interface ModelProfile {
  id?: string
  name: string
  protocol: ModelProtocol
  baseUrl?: string
  apiKey?: string
  /** HQAI 凭证 keyId（hqai 协议；留空保留原值或回退 env） */
  keyId?: string
  /** HQAI 凭证 secretKey（hqai 协议；留空保留原值或回退 env） */
  secretKey?: string
  model: string
  maxTokens?: number
  /** 流式开关（默认 true；个别兼容网关不支持时关掉） */
  streaming?: boolean
  /** 推理模型（输出 think/reasoning 内容） */
  reasoning?: boolean
  /** 是否支持图片输入（视觉） */
  vision?: boolean
  /** 图片直注开关：开启后图片以 image_url part 直注（网关压平的档案别开）；默认关闭走路径标签 */
  visionPassthrough?: boolean
  /** 上下文窗口（token） */
  contextWindow?: number
  /** 保存后设为默认 */
  setDefault?: boolean
  /** 挂靠的提供商 id；留空时服务端按凭证指纹 find-or-create 自动归组 */
  providerId?: string
}

/** 列表接口返回的档案（apiKey 脱敏） */
export interface ModelProfileView {
  id: string
  name: string
  protocol: ModelProtocol
  baseUrl?: string
  model?: string
  maxTokens?: number
  apiKeyMasked?: string
  hasApiKey?: boolean
  /** HQAI 凭证 keyId（脱敏回显） */
  keyIdMasked?: string
  /** HQAI 凭证是否已配置（档案自带或 env 兜底） */
  hasKeyId?: boolean
  isDefault?: boolean
  streaming?: boolean
  reasoning?: boolean
  /** 是否支持图片输入（视觉） */
  vision?: boolean
  /** 图片直注开关（默认关闭走路径标签） */
  visionPassthrough?: boolean
  /** 是否启用（关闭后不进选择器、不参与默认回退） */
  enabled?: boolean
  contextWindow?: number
  /** 挂靠提供商（徽章展示用；服务端 JOIN 回填） */
  providerId?: string
  providerName?: string
  providerColor?: string
}

/** OpenAI 兼容端点发现的模型 */
export interface DiscoveredModel {
  id: string
  ownedBy?: string
  /** 端点自报的上下文窗口（部分网关不返回，此时为空，可在设置里手填） */
  contextWindow?: number
  /** 端点自报的最大输出 tokens（多数网关不返回） */
  maxTokens?: number
}

/** 端点模型发现响应 */
export interface DiscoverResult {
  ok: boolean
  baseUrl?: string
  models?: DiscoveredModel[]
  error?: string
}

/** 模型档案列表响应 */
export interface ModelProfilesResponse {
  profiles: ModelProfileView[]
  defaultId: string
  /** 提供商列表（同响应携带，选择器一次拉齐） */
  providers?: ModelProviderDto[]
}

/** 模型提供商（llm_providers 表；凭证收归提供商，模型档案挂靠） */
export interface ModelProviderDto {
  id: string
  name: string
  protocol: ModelProtocol
  baseUrl?: string
  apiKeyMasked?: string
  hasApiKey?: boolean
  keyIdMasked?: string
  hasKeyId?: boolean
  hasSecretKey?: boolean
  /** 品牌色（徽章圆点，如 #4D6BFE） */
  color?: string
  /** 挂靠在提供商下的模型档案数 */
  modelCount?: number
}

/** 同步聊天请求 */
export interface ChatRequest {
  message: string
  sessionId?: string
  filePath?: string
  fileType?: string
  /** 多附件列表（单附件时同时写旧 filePath/fileType，升级窗口期对旧后端仍可用） */
  attachments?: { name: string; path: string; type: string }[]
  /** 前端生成的用户消息 id（观看端复用同一 id，多窗口合并去重） */
  clientUserMessageId?: string
  /** 前端生成的 assistant 消息 id（用途同上） */
  clientAssistantId?: string
  /** 模型档案 id（空/未知走服务端默认模型） */
  modelId?: string
  /** 推理强度（minimal/low/medium/high；空=模型默认，会话级选择） */
  reasoningEffort?: string
  /** 用户指定的技能名（发送时在输入区主动选择；服务端强制注入全文） */
  skills?: string[]
  /** 自动续跑段号（BUDGET_EXHAUSTED 自动续跑时透传；后端据此继承任务链目标，不重新立目标） */
  autoResumeSegment?: number
  /** 入发件箱时刻（毫秒）：SESSION_BUSY 转排队时写入，drainOutbox 出箱守卫据此判定
   *  叫停/超时；纯前端字段，随 body 上行后端按未知字段忽略（clientAssistantId 先例） */
  _enqueuedAt?: number
  /** 断点续跑的回合 id（中断横幅「从断点继续」时透传；后端校验后按存档家族直派，绕过意图重分类） */
  resumeTurnId?: string
  /** 自动续跑的回合锚（error 载荷下发 resumeTurnId，续跑请求原样回传；后端据此精确抢占续跑权，
   *  与断点续跑的 resumeTurnId 语义不同） */
  autoResumeTurnId?: string
  /** 对话模式（ask=只答不干 / plan=只出计划 / craft=自由执行；空=沿用会话粘滞值，显式传入即写回粘滞） */
  chatMode?: string
}

/** 同步聊天响应 */
export interface ChatResponse {
  content: string
  fileUrl?: string
  mediaType?: string
  sessionId: string
}

/** 文件上传响应 */
export interface UploadResponse {
  filePath: string
  fileName: string
  fileType: string
}

/** SSE 事件数据载荷 */
export interface SsePayload {
  /** SESSION_BUSY 且挡路的是用户叫停后的余热锁：前端自动排队等收尾后重发 */
  blockedByStopped?: boolean
  content?: string
  id?: string
  name?: string
  input?: string
  output?: string
  type?: string
  fileUrl?: string
  sessionId?: string
  message?: string
  /** done 事件：用户叫停时为 true（订阅端据此落「用户已终止」而非「(回复为空)」空气泡） */
  stopped?: boolean
  /** 错误事件携带的类型化错误码 */
  code?: string
  /** notice(llm_retry)：上游瞬态重试的序号 / 上限 / 等待毫秒数 */
  attempt?: number
  attemptsMax?: number
  backoffMs?: number
  /** 错误事件携带的上游原始错误 body（可缺省，前端折叠展示） */
  detail?: string
  /** interjection_undelivered 事件：从未到达模型的插话文本（前端标记气泡并自动补发） */
  texts?: unknown[]
  /** interjection_undelivered 事件（票据制）：[{id,text}]，id 与 interjected 事件同源 */
  items?: unknown[]
  /** interjected 事件：插话用户原文（观看端上屏气泡用，与插话端本地展示同口径） */
  text?: string
  /** notice(watching)：发起端用户消息 id 与内容（观看端复用） */
  userMessageId?: string
  userMessage?: string
  /** notice(watching)：发起端附件清单（name/path/kind；观看端重建附件气泡，url 前端拼） */
  userFiles?: { name: string; path: string; kind: 'image' | 'doc' }[]
  /** notice(watching)：发起端 assistant 消息 id（观看端复用） */
  assistantId?: string
  /** plan_saved 事件：plan 模式计划存档文件绝对路径（字段名带前缀，勿与将来通用 path 冲突） */
  planPath?: string
  /** usage 事件：本轮 token 用量 */
  model?: string
  inputTokens?: number
  outputTokens?: number
  cachedTokens?: number
  contextWindow?: number
  /** usage 事件：服务端记忆窗口当前的估算 token（上下文占用按它算） */
  contextTokens?: number
  /** usage 事件：本回合累计 token（各跳 input+output 累加） */
  turnCumulativeTokens?: number
  /** usage 事件：本次回复的 agent 轮数（LLM 调用次数，权威终值） */
  rounds?: number
  /** round 事件：agent 循环进入第 N 轮 LLM 调用 */
  round?: number
  /** subagent 事件：子代理 id（scout-/worker- 前缀） */
  workerId?: string
  /** subagent 事件：档位（scout=只读侦察，worker=可写执行） */
  tier?: string
  /** subagent 事件：事件种类（turn=模型轮次输出，tool=工具调用，final=终态） */
  subKind?: string
  /** subagent 事件：子代理 id 内的轮次序号（与 round 同字段，语义为子代理内轮次） */
  subRound?: number
  /** subagent 事件：工具调用 id（call/result 两条事件同 id 配对） */
  toolId?: string
  /** subagent 事件：工具名 */
  toolName?: string
  /** subagent 事件：工具调用是否已结束 */
  done?: boolean
  /** subagent 事件：终态（done/failed/timeout） */
  status?: string
  /** tool_result / usage 事件：耗时毫秒（工具执行 / 整条流总耗时） */
  durationMs?: number
  /** progress 事件：搜索/抓取预算进度（-1 = 不生效）；round_stat 复用上方 inputTokens/outputTokens */
  searchUsed?: number
  searchMax?: number
  fetchUsed?: number
  /** todo 事件：任务清单批次快照（PLAN-TASK-RAIL，整体替换不合并） */
  batches?: TodoBatch[]
  fetchMax?: number
  /** progress 事件：工具轮数预算进度（-1 = 不生效） */
  roundsUsed?: number
  roundsMax?: number
  /** error(BUDGET_EXHAUSTED/UPSTREAM_TRANSIENT/CONTEXT_OVERFLOW/OUTPUT_TRUNCATED)：该会话开启了长任务自动续跑（前端据此自动补发「继续」） */
  autoResume?: boolean
  /** error(BUDGET_EXHAUSTED 等)：任务链目标（截 200 字；自动续跑发「继续当前任务：<goal>」而非裸「继续」） */
  resumeGoal?: string
  /** error(BUDGET_EXHAUSTED 等)：被中断回合的 id（前端续跑时原样回传，服务端据此精确抢占续跑权） */
  resumeTurnId?: string
  /** error(TODOS_PENDING)：完成闸门的续跑文案（服务端拼好、带未完成项明细；有则优先于 resumeGoal 拼接） */
  resumeMessage?: string
  /** notice(compacting/compacted/compaction_failed)：上下文自动压缩进度 */
  messageCount?: number
  keptCount?: number
  estTokens?: number
  estTokensAfter?: number
  checkpointSeq?: number
  /** 触发口径：折叠区字符数 / 恒 0（增长门已废弃保留兼容） / 触发原因；窗口复用上方 usage 事件的 contextWindow */
  incrementTokens?: number
  gateTokens?: number
  reason?: 'growth-gate' | 'token-line' | 'count-line' | 'context-overflow' | 'manual'
  /** confirm_required：危险操作待确认（挂到当前正在运行的工具调用上） */
  confirmId?: string
  /** 操作类别：write_file / edit_file / shell */
  kind?: string
  /** 工具操作说明 / 文件路径 */
  description?: string
  /** scene 事件：场景卡数据（type 复用上面的 type 字段携带场景类型） */
  data?: Record<string, unknown>
  /** skill 事件：本轮加载的技能名列表 */
  names?: string[]
}


/** 记忆文件状态（USER.md / MEMORY.md，服务端返回） */
export interface MemoryFileState {
  content: string
  exists: boolean
  bytes: number
  maxBytes: number
}

/** 教训候选（蒸馏层产出，等用户确认；PLAN-LESSON-CONFIRM-LITE） */
export interface LessonCandidate {
  /** 数据库行号（采纳/丢弃接口的 id） */
  id: number
  /** 产生时间（epoch ms） */
  ts: number
  sessionId: string
  /** 提案落点：project（项目 docs/lessons）/ global（MEMORY.md） */
  scope: 'project' | 'global'
  title: string
  body: string
  /** 蒸馏置信度 0-1 */
  confidence: number
  /** 采纳时的落盘去向说明（如「已落 …\docs\lessons\….md」） */
  outcome?: string
}

/** 团队共享记忆命中（OpenViking 代理） */
export interface SharedMemoryHit {
  uri: string
  score: number
  abstract: string
}

/** 会话任务清单条目（PLAN-TASK-RAIL：批次结构，id/时间戳随行） */
export interface TodoItem {
  /** 稳定 id（跨次 todo_write 继承身份与计时；legacy 无 id） */
  id?: string
  content: string
  status: 'pending' | 'in_progress' | 'completed'
  priority?: 'high' | 'medium' | 'low'
  /** 进入 in_progress 的 epoch ms（实时计时起点） */
  startedAt?: number
  /** 完成 epoch ms */
  endedAt?: number
  /** 被新清单剔除且批已封批 → 只读冻结显示「已移除」 */
  removedAt?: number
}

/** 任务清单批次（PLAN-TASK-RAIL：当前批在前 closedAt=null，已封批按 closedAt 倒序） */
export interface TodoBatch {
  batchId: string | null
  /** 封批时间 epoch ms；null = 当前活动批 */
  closedAt?: number | null
  items: TodoItem[]
}

/**
 * 会话主题段（PLAN-TOPIC-TIMELINE）：一行 = 一段主题。
 * 同主题延续只延长 endTurn/endAt，真正换题才起新行（seq 会话内递增，1 起）。
 * 历史会话没有轨迹数据时后端返回空数组——不补历史。
 */
export interface SessionTopic {
  /** 会话内序号（1 起，升序即时间顺序） */
  seq: number
  /** 主题名（≤24 字） */
  label: string
  /** 起始回合号（会话内第几轮用户消息，1 起） */
  startTurn: number
  /** 覆盖到的回合号 */
  endTurn: number
  /** 起始时刻 epoch ms */
  startAt: number
  /** 最近一次覆盖时刻 epoch ms */
  endAt: number
}

/**
 * 会话记忆压缩检查点（元数据，不含原文）：上下文压缩/硬裁剪/占位降级时归档。
 * 主题时间轴把它按时间归入对应主题段，回看时能看到「这里压缩过一次」。
 */
export interface MemoryCheckpoint {
  /** 会话内递增序号（1 起） */
  seq: number
  /** 类型：COMPACT 摘要压缩 / HARD_TRIM 超限硬裁剪 / DEGRADE 工具输出降级 / COMPACT_FAIL 压缩失败 */
  kind: string
  /** 归档时刻 epoch ms */
  createdAt: number
  /** 归档的消息条数 */
  messageCount: number
  /** 归档体量（字符数，非 token 换算） */
  estTokens: number
  /** 摘要文本（COMPACT_FAIL 时为失败原因诊断），可空 */
  summary?: string | null
}

/** 检查点详情：元数据 + 归档原文（不透明消息 JSON，由展示侧宽松解析 role/text）。 */
export interface CheckpointDetail {
  checkpoint?: MemoryCheckpoint | null
  messages: unknown[]
}

/**
 * 仓库探测（顶栏 Git 入口的显隐依据）：只看会话当前工作目录是不是 git 仓库。
 * isRepo=false 涵盖「不是仓库 / 不在允许目录 / 本地工具未开启」，都是常态分支。
 */
export interface GitRepoProbe {
  ok: boolean
  isRepo: boolean
  repoPath?: string
}

/**
 * Git 面板数据（PLAN-GIT-PANEL）：一次拉齐分支、三组文件、最近提交。
 * ok=false 时 error 带可操作提示（不是仓库 / 不在允许目录 / 本地工具未开启）。
 */
export interface GitPanelData {
  ok: boolean
  error?: string
  /** 仓库根绝对路径 */
  repoPath?: string
  /** 当前分支；null = 游离 HEAD */
  branch?: string | null
  upstream?: string | null
  ahead?: number
  behind?: number
  staged: GitFileEntry[]
  unstaged: GitFileEntry[]
  untracked: string[]
  conflicts: GitFileEntry[]
  commits: GitCommitEntry[]
}

/** 一个变更文件：status 是 M/A/D/R/C/T/U 单字母，界面据此着色。 */
export interface GitFileEntry {
  path: string
  /** 改名/复制时的原路径 */
  origPath?: string
  status: string
}

/** 一条提交：sha 短 hash、author 作者、when 相对时间、subject 标题。 */
export interface GitCommitEntry {
  sha: string
  author: string
  when: string
  subject: string
}

/** 单文件 diff 响应：truncated=true 表示超限已截断。 */
export interface GitDiffData {
  ok: boolean
  error?: string
  file?: string
  scope?: string
  diff?: string
  truncated?: boolean
}

/** 自动生成提交信息回执：ok=false 时 error 说明原因（暂存区空 / 未配置默认档案 / 模型报错）。 */
export interface GitCommitMessageResult {
  ok: boolean
  message?: string
  error?: string
}

/** 写操作（stage/commit/push）的统一回执。 */
export interface GitActionResult {
  ok: boolean
  error?: string
  /** commit 成功后的短 sha */
  sha?: string
  /** push 成功的分支/远端 */
  branch?: string
  remote?: string
  newUpstream?: boolean
  /** git 原始输出（错误详情或推送摘要） */
  output?: string
  count?: number
}

/** 共享记忆检索响应（enabled=false 或服务不可用时 memories 为空） */
export interface SharedMemoriesResponse {
  enabled: boolean
  memories: SharedMemoryHit[]
}

/**
 * 共享记忆连接配置（服务端回显；apiKey 永不回显，只给 hasApiKey）。
 * source: db=管理界面保存过 / env=环境变量默认值 / fixed=测试模式
 */
export interface SharedMemoryConfig {
  enabled: boolean
  source: string
  baseUrl: string
  sessionPrefix: string
  searchLimit: number
  hasApiKey: boolean
}

/** 配置保存/测试的请求体（apiKey 留空表示沿用已保存密钥） */
export interface SharedMemoryConfigInput {
  enabled?: boolean
  baseUrl: string
  apiKey?: string
  sessionPrefix?: string
  searchLimit?: number
}

/** 配置保存/测试结果：ok=false 时 error 为可读原因 */
export interface SharedMemoryConfigResult {
  ok: boolean
  error?: string
  message?: string
  enabled?: boolean
  source?: string
  baseUrl?: string
  sessionPrefix?: string
  searchLimit?: number
  hasApiKey?: boolean
}

/** 已安装技能（管理界面视图；enabled 反映是否参与对话，isDefault 反映是否为默认技能） */
export interface SkillItem {
  name: string
  description: string
  source: string
  enabled: boolean
  isDefault?: boolean
}

/** 技能列表响应 */
export interface SkillListResponse {
  skills: SkillItem[]
  total: number
  active: number
  /** 扫描根目录（后端实际路径） */
  roots?: string[]
  /** 默认技能名单（新会话未指定技能时自动套用） */
  defaults?: string[]
}

/** 技能上传安装结果 */
export interface SkillInstallResult extends Partial<SkillListResponse> {
  ok: boolean
  error?: string
  message?: string
  installRoot?: string
  installed?: {
    name: string
    dir: string
    files: string[]
    overwritten: boolean
  }
}

/** 技能启停/重扫结果 */
export interface SkillMutationResponse extends Partial<SkillListResponse> {
  ok: boolean
  error?: string
  message?: string
  name?: string
  enabled?: boolean
}

/** 单个 MCP server 状态 */
export interface McpServer {
  name: string
  /** 传输类型：http / sse / stdio */
  type: 'http' | 'sse' | 'stdio'
  url: string
  /** stdio 完整命令行（仅 stdio 类型有值） */
  command?: string
  enabled: boolean
  connected: boolean
  toolCount: number
  tools: string[]
  /** 定义来源文件（user/project 的 mcp.json 或 application.yml） */
  source?: string
  error?: string
}

/** 粘贴导入的解析/动作条目 */
export interface McpImportEntry {
  name: string
  /** 传输类型：http / sse / stdio（解析失败时可能为空） */
  type?: string
  url: string
  action: 'add' | 'replace' | 'skip'
  reason: string
}

/** MCP 启停结果（connected/toolCount 为启停后真实状态） */
export interface McpToggleResult extends Partial<McpOverview> {
  ok: boolean
  error?: string
  message?: string
  name?: string
  enabled?: boolean
  /** 启停后该 server 是否连上（connected 计数仍在 Partial<McpOverview> 里） */
  serverConnected?: boolean
  toolCount?: number
  connectError?: string
}

/** MCP 粘贴导入（预览/执行）结果 */
export interface McpImportResult extends Partial<McpOverview> {
  ok: boolean
  error?: string
  dryRun?: boolean
  target?: string
  configPath?: string
  entries?: McpImportEntry[]
  addCount?: number
  replaceCount?: number
  skipCount?: number
  warnings?: string[]
}

/** MCP 状态总览 */
export interface McpOverview {
  servers: McpServer[]
  total: number
  connected: number
  configPaths: Record<string, string>
  loadedAt: number
  ok?: boolean
  error?: string
  message?: string
}

/** 本地命令待确认项 */
export interface ShellPending {
  id: string
  command: string
  /** 给人看的操作说明（shell 类确认可能缺省，回退展示 command） */
  description?: string | null
  /** 操作类别：write_file / edit_file / shell */
  kind?: string
  /** 归属会话（服务端待确认列表归会话用；旧后端载荷可能缺省） */
  sessionId?: string | null
  createdAt: number
  state: string
  /** 确认截止时刻（epoch ms；0=未登记），倒计时以它为准 */
  deadlineAt?: number
}

/** 本地命令状态总览 */
export interface ShellStatus {
  allowed: boolean
  mode: 'off' | 'auto'
  modes: string[]
  /** 当前允许的工作目录（绝对路径，仅用户配置项；项目目录见 projectDirs） */
  dirs: string[]
  /** 项目工作目录（自动并入允许目录，只读，来源为各项目配置） */
  projectDirs?: string[]
  /** 推荐加入的默认目录（~/.himate 与用户目录），仅展示提示 */
  defaultDirs: string[]
  cwd: string
  maxTimeoutSeconds: number
  confirmTimeoutSeconds: number
  maxOutputBytes: number
  /** Windows shell 选择（auto/bash/powershell/cmd/自定义路径；其他平台恒用 sh） */
  shell?: string
  /** 可选项（后端 ShellSettings.SHELLS） */
  shells?: string[]
  /** auto 探测/降级后实际使用的 shell（展示用，含路径） */
  shellResolved?: string
  pending: ShellPending[]
}

/** 本地命令历史记录 */
export interface ShellHistoryItem {
  id: number
  command: string
  mode: string
  exitCode: number
  durationMs: number
  truncated: boolean
  summary: string
  createdAt: number
}

/** 被中断的 Agent 回合（进程重启/崩溃后由服务端启动对账标记），会话中断横幅用 */
export interface InterruptedTurn {
  id: string
  status: 'INTERRUPTED'
  /** 中断前已进行的 agent 轮数 */
  rounds: number
  /** 当时用户的原始消息（一键重发用） */
  userMessage: string
  /** 任务链目标（断点续跑时拼「继续当前任务：…」；空则回退 userMessage） */
  taskGoal: string
  /** 链路家族 chat/research（「从断点继续」按钮的可用性依据；老数据为空串则只保留重发） */
  family: string
  createdAt: number
  updatedAt: number
}

/** 本地命令通用响应 */
export interface ShellResult {
  ok?: boolean
  error?: string
  message?: string
  mode?: string
  enabled?: boolean
  /** 保存后的允许目录列表 */
  dirs?: string[]
  /** 清空历史删除条数 */
  removed?: number
  items?: ShellHistoryItem[]
}

/** 联网工具：网页抓取状态 */
export interface WebFetchStatus {
  enabled: boolean
  jinaEnabled: boolean
  maxFetches: number
  maxContentLength: number
  timeoutSeconds: number
}

/** 联网工具：搜索引擎状态（key 不回传明文，只回是否已配置） */
export interface WebSearchStatus {
  provider: string
  providers: string[]
  tavilyConfigured: boolean
  searxngEnabled: boolean
}

/** 联网工具状态总览（设置 → 联网） */
export interface WebToolsStatus {
  fetch: WebFetchStatus
  search: WebSearchStatus
}

/** 联网工具通用响应 */
export interface WebToolsResult {
  ok?: boolean
  error?: string
  enabled?: boolean
  provider?: string
  tavilyConfigured?: boolean
}

/** 开机自启状态（设置 → 运行环境；supported=false 时 enabled 无意义） */
export interface AutoStartStatus {
  supported: boolean
  enabled: boolean
  exePath?: string
  os?: string
}

/** 开机自启开关响应 */
export interface AutoStartResult {
  ok: boolean
  enabled?: boolean
  error?: string
}

/** 服务监听状态（设置 → 运行环境；mode=期望值，activeMode=本进程启动时生效值） */
export interface NetworkStatus {
  /** 期望监听范围：local=仅本机 127.0.0.1 / lan=局域网 0.0.0.0 */
  mode: 'local' | 'lan'
  address: string
  /** 配置来源：db=界面已设置 / default=env/yml 默认 */
  source: string
  activeMode: 'local' | 'lan'
  activeAddress: string
  /** 绑定地址与生效模式不一致（重启 HiMate 后才会切换） */
  restartRequired: boolean
  port: string
}

/** 服务监听切换响应 */
export interface NetworkModeResult {
  ok: boolean
  mode?: string
  address?: string
  restartRequired?: boolean
  message?: string
  error?: string
}

/** 路径条目：文件/目录的绝对路径与存在性 */
export interface PathEntry {
  path: string
  exists: boolean
  sizeBytes?: number
  fileCount?: number
  chars?: number
  lines?: number
}

/** 运行环境快照 */
export interface RuntimeReadyInfo {
  ready: boolean
  name: string
  version: string
  port: string
  pid: number
  uptimeSeconds: number
}

export interface RuntimeInfo {
  app: {
    name: string
    version: string
    /** 构建时间（yyyy-MM-dd HH:mm:ss）；源码直跑时为空串 */
    buildTime?: string
    profile: string
    port: string
    startedAt: number
    uptimeSeconds: number
    pid: number
  }
  java: {
    version: string
    vendor: string
    vmName: string
    vmVersion: string
    home: string
    tmpDir: string
    availableProcessors: number
    maxMemoryMb: number
    usedMemoryMb: number
    charset: string
  }
  os: {
    name: string
    version: string
    arch: string
    userHome: string
    userDir: string
    userName: string
  }
  /** 子进程环境变量（本地命令与 MCP stdio 实际生效的合并结果） */
  env: {
    /** 合并后的 PATH 完整值（父进程 + Windows 注册表机器级/用户级 / macOS paths 追加） */
    path: string
    /** 合并后 PATH 条目数 */
    pathEntries: number
    /** 父进程 PATH 条目数（对比基准） */
    parentPathEntries: number
    /** 相对父进程新增的 PATH 段（登录后新装工具不用重启即生效的部分） */
    pathAdded: string[]
  }
  paths: {
    db: PathEntry
    memoryDir: PathEntry
    userProfile: PathEntry
    longTermMemory: PathEntry
    storage: PathEntry
    shell: { allowed: boolean; mode: string; defaultCwd: string; dirs: string[] }
    logs: {
      dir: string
      source: string
      defaultDir: string
      main: PathEntry
      error: PathEntry
      files: PathEntry[]
    }
    skills: { dirs: string[]; total: number; active: number }
    mcp: Record<string, string>
  }
}

/** 日志目录切换结果 */
export interface LogDirResult {
  ok?: boolean
  dir?: string
  relocated?: boolean
  message?: string
  error?: string
}

// ==================== 场景：美团领券（PLAN-MEITUAN-COUPON） ====================

/** GET /coupon/status 返回（场景中心面板数据源；authState 为后端内存状态机） */
export interface CouponStatus {
  enabled: boolean
  authState: 'UNAUTHENTICATED' | 'SMS_SENT' | 'VERIFY_REQUIRED' | 'AUTHENTICATED'
  /** 本地 token 文件是否在位（不做网络校验） */
  tokenFileExists: boolean
  /** 今日（Asia/Shanghai）是否已有成功/已领记录 */
  todayClaimed: boolean
  /** 登录流程中的脱敏手机号（无流程为空） */
  pendingPhoneMasked?: string
  /** SMS 安全验证链接（仅 VERIFY_REQUIRED 时携带） */
  redirectUrl?: string
  lastCode?: string
}

/** 单条领券执行记录 */
export interface CouponRecordItem {
  id: number
  claimDate: string
  name: string
  amount: string
  expiry: string
  status: 'SUCCESS' | 'ALREADY' | 'FAILED'
  errorCode?: string
  durationMs?: number
  createdAt: number
}

/** GET /coupon/records 返回 */
export interface CouponRecordsResponse {
  items: CouponRecordItem[]
  days: number
}

/** PUT /coupon/enabled 返回 */
export interface CouponEnabledResult {
  ok: boolean
  enabled?: boolean
  error?: string
}

// ==================== 提示词模板 ====================

/** 服务端持久化的单条模板用户增量：完整条目（自定义或内置覆盖）或隐藏标记 {id, hidden}。
 *  内置模板定义在前端 builtinTemplates.ts，服务端不感知其内容 */
export interface StoredPromptTemplate {
  id: string
  icon?: string
  title?: string
  desc?: string
  prompt?: string
  hidden?: boolean
}

/** GET /prompt-templates 返回 */
export interface PromptTemplatesResponse {
  templates: StoredPromptTemplate[]
}

/** PUT /prompt-templates 返回 */
export interface PromptTemplatesSaveResult {
  ok: boolean
  error?: string
  templates?: StoredPromptTemplate[]
}

// ==================== 媒体 Provider 多实例（PLAN-MEDIA-UI） ====================

/** 媒体 provider 实例（media_providers 表一行一实例；apiKey 回显已打码） */
export interface MediaProviderDto {
  id: string
  type: string
  name: string
  enabled: boolean
  priority: number
  endpoint: string
  apiKey: string
  model: string
  params: Record<string, string>
  createdAt: number
  updatedAt: number
}

export interface MediaProvidersResponse {
  providers: MediaProviderDto[]
  /** 后端支持的厂商类型（type 下拉选项） */
  types: string[]
  /** 当前在册（实际参与路由）的实例 id */
  inUse: string[]
}

/** 媒体能力级设置（设置 → 媒体） */
export interface MediaSettingsDto {
  imageDefaultProvider: string
  imageDefaultProviderSource: string
  downloadToLocal: boolean
}

/** 在线测试结果 */
export interface MediaProviderTestResult {
  success: boolean
  durationMs: number
  location?: string
  error?: string
}

export interface MediaMutationResult {
  ok?: boolean
  error?: string
}

/** SearXNG 连接设置（设置 → 联网；PLAN-MEDIA-UI R3） */
export interface SearxngSettingsDto {
  enabled: boolean
  baseUrl: string
  language: string
  maxResults: number
  enabledSource?: string
  baseUrlSource?: string
  languageSource?: string
  maxResultsSource?: string
}

/** Agent 参数（设置 → 运行环境；PLAN-MEDIA-UI R3） */
export interface AgentTuningDto {
  temperatures: Record<string, { value: number; source: string }>
  researchMaxSearches: number
  researchMaxSearchesSource?: string
  /** 工具轮数预算（PLAN-LONG-TASK）：chat/research 链路的模型↔工具往返上限 */
  chatRoundTrips: number
  chatRoundTripsSource?: string
  researchRoundTrips: number
  researchRoundTripsSource?: string
  /** 预算耗尽后前端自动补发「继续」分段续跑（默认关） */
  autoResume: boolean
  autoResumeSource?: string
  /** 采样惩罚（OpenAI 兼容协议；null=未设置不透传，走上游默认） */
  frequencyPenalty?: number
  frequencyPenaltySource?: string
  presencePenalty?: number
  presencePenaltySource?: string
  /** 意图分类轻量模型档案 id（空=走 default 档案；分类是无工具单轮小请求，主档案 prefill 慢） */
  classifyProfileId: string
  /** loadImage 读图用的视觉模型档案 id（空=跟随当前会话模型） */
  visionProfileId: string
  /** 默认推理强度（空=不设置，走上游默认；会话级下拉显式选值优先） */
  defaultReasoningEffort?: string
  /** 意图分类器推理强度（空=不设置；分类只需意图标签，不需要思考链） */
  classifyReasoningEffort?: string
  /** 复杂任务先规划后执行（PLAN-AUTO-PLAN-EXECUTE；旧版后端不下发这些字段，故均可选） */
  planAutoFirst?: boolean
  planAutoFirstSource?: string
  /** 计划提交后需用户确认才执行 */
  planRequireApproval?: boolean
  planRequireApprovalSource?: string
  /** 执行阶段清单未完成不收尾、自动续跑 */
  planCompletionGate?: boolean
  planCompletionGateSource?: string
  /** 每条任务链完成闸门最多续跑段数 */
  planGateMaxContinuations?: number
  planGateMaxContinuationsSource?: string
  /** 任务清单同时进行中的条目上限 */
  todoMaxInProgress?: number
  todoMaxInProgressSource?: string
  /** 流式请求瞬态故障的原样重试次数 */
  llmTransientRetries?: number
  llmTransientRetriesSource?: string
  /** 瞬态重试退避封顶（毫秒） */
  llmBackoffMaxMs?: number
  llmBackoffMaxMsSource?: string
}

/** hooks.json 状态总览（设置 → Hooks，PLAN-HOOKS） */
export interface HooksStatus {
  eventCount: number
  hookCount: number
  configPaths: string[]
  loadedAt: string
  userConfig: string | null
  projectConfig: string | null
  lastError?: string
}

/** hooks 热重载结果 */
export interface HooksReloadResult {
  ok: boolean
  message?: string
  error?: string
  eventCount?: number
  hookCount?: number
}

/** 单事件干跑结果 */
export interface HooksTestResult {
  ok: boolean
  error?: string
  event?: string
  subject?: string
  rank?: string
  reason?: string
  additionalContext?: string
  continueFalse?: boolean
  durationMs?: number
}
