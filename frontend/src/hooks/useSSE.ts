import { useCallback, useRef } from 'react'
import { flushMessagePushes, useChatStore, uid, visibleActiveStreams } from '../stores/chatStore'
import { cancelSessionStream, getClientId } from '../api/client'
import { splitThink } from '../utils/splitThink'
import type { ChatRequest, InterjectionTicket, Message, SsePayload, TodoBatch } from '../types'

/** 从 /files/xxx.ext 提取文件名（供 PPT 卡片展示与下载名）。 */
function extractFileName(url: string): string | undefined {
  try {
    const path = url.split('?')[0]
    const name = path.substring(path.lastIndexOf('/') + 1)
    return name || undefined
  } catch {
    return undefined
  }
}

/** 空回复占位文案（模型无文本产出时兜底展示）。 */
const EMPTY_REPLY = '(回复为空)'

/** 清掉某会话残留的「压缩中 / 上游重试中」提示（流被掐断、收不到终态时调用）。 */
function clearStaleCompacting(sessionId: string) {
  const current = useChatStore.getState().compactions[sessionId]
  if (current?.type === 'compacting' || current?.type === 'llm_retry') {
    useChatStore.getState().setCompaction(sessionId, null)
  }
}

/**
 * SSE 流式聊天 Hook。
 *
 * <p>用原生 fetch + ReadableStream（而非 EventSource），因为要携带 POST body。
 * 按 SSE 协议逐行解析 {@code event:}/{@code data:}，按事件类型更新 store。
 */
export function useSSE() {
  // store 动作引用稳定（zustand create 后不变），走 getState() 直取而非 useChatStore()——
  // 全量订阅会把「messages 逐 token 变化」经本 hook 的返回值变化连累宿主组件
  // （InputArea/ChatWindow）跟着重渲染，而动作引用对流式数据毫无兴趣（rerender-defer-reads）
  const {
    addMessage,
    updateMessage,
    addToolCall,
    updateToolCall,
    appendTimelineSegment,
    appendTimelineThinking,
    upsertTimelineText,
    upsertSubagent,
    removeTimelineSegment,
    mergeSkillsLoaded,
    setProcessing,
    setSessionStreaming,
    setCompaction,
    setPlanNotice,
    attachConfirm,
    addSessionConfirm,
    dropMessage,
    consumeInterjection,
  } = useChatStore.getState()

  // 每会话独立的 AbortController（切走会话不影响后台流，可按会话取消）
  const abortRefs = useRef<Map<string, AbortController>>(new Map())
  // streamChat 的最新引用（供观看模式结束后在回调内部重发）
  const streamChatRef = useRef<(req: ChatRequest, targetSid?: string) => Promise<void>>()
  // 撞锁退避时刻表（2026-12-24 排队闪屏修复）：SESSION_BUSY 时记 now+3s，drainOutbox
  // 出箱前查表——未到时刻不出箱，防出箱→撞锁→重入箱→1s probe 再出箱的每秒请求风暴
  const busyRetryAtRef = useRef<Map<string, number>>(new Map())

  /** 取消正在进行的 SSE 请求：会话在跑时取消当前会话的流，否则取消所有（兜底）。
   *  只 abort 不摘 map——所有权清理由 streamChat/watchSession 的 finally 负责，
   *  提前摘除会让 finally 的所有权校验失败、busy 计数永远减不回去（会话永久「生成中」）。 */
  const abort = useCallback(() => {
    const current = useChatStore.getState().sessionId
    const c = abortRefs.current.get(current)
    // 只取消当前会话：无 controller 时的全量兜底会在场景页卸载重建后误杀后台会话流
    if (c) {
      c.abort()
    }
    // 服务端同步取消：脱离 hub 订阅（幂等，无流时空操作）。底层生成继续至自然结束、
    // 锁保留到收尾器释放——取消期间的新请求撞锁会接入观看、流结束后由前端排队重发
    void cancelSessionStream(current)
    // 记录「用户已叫停」：该会话旧活跃流不再驱动侧栏 spinner / 顶栏「正在思考」
    // （后端余热生成是设计内行为，但 UI 不该跟着转）；新起的流 startedAt 更晚，自动恢复显示
    useChatStore.getState().dismissStream(current)
  }, [])

  /**
   * SSE 响应消费：解析事件流并写入 ids.assistantId 指向的消息（路由到会话 sid），
   * 返回是否进入了观看模式。观看模式下 ids.assistantId 由 onWatching 回调创建消息后写入。
   */
  const consumeSSE = async (
    resp: Response,
    sid: string,
    ids: { assistantId: string },
    onWatching?: (payload: SsePayload) => void,
    isAborted?: () => boolean,
    onBusyStopped?: () => void,
    /** 续跑被后端兜底接管（AUTO_RESUME_CLAIMED）：只撤空占位气泡，绝不入发件箱重发——
     *  重发会再撞同一回合的抢占、再失败、再入箱（去重按 clientUserMessageId 判，续跑请求
     *  每次新 uid 挡不住），最终 60s 超时弹一张假的「排队超时」错误卡 */
    onAutoResumeClaimed?: () => void,
    /** 主流标记：streamChat 传 true——流结束感知 abort（done/abort 竞态窗）时标 stopped 保留
     *  气泡；观看流（watchSession）不传，维持原行为（关窗撤除本地影子气泡） */
    markStoppedOnCancel?: boolean,
  ): Promise<boolean> => {
    if (!resp.body) return false
    const reader = resp.body.getReader()
    const decoder = new TextDecoder('utf-8')
    let buffer = ''
    // 观看模式标记：notice(watching) 事件置位
    let watching = false
    // 累积的原始文本（含 think 标签），每次事件全量重拆出思考与正文
    let raw = ''
    // 已归入时间线旁白段的正文游标（字符数）。工具调用到达时把 [游标, 正文末尾)
    // 切成一个 text 段——这段正文正是模型在两次工具之间的解说词，天然按工具边界分块。
    // 最终回答留在正文气泡（没有后续 tool_call 触发切分），不进时间线。
    let narrationCursor = 0
    // 本回合是否已出现过工具调用（2026-12-23 旁白直播）：首个 tool_call 之后的文本增量
    // 无法与最终回答区分（后端无旁白信号），但此时段落在过程区直播的代价远小于落在
    // 气泡（旁白本就该只出现在过程区）——收尾时不是旁白再摘掉段、正文回落气泡即可。
    // 首个 tool_call 之前的文本仍先进气泡（无工具回合的正文若也进过程区，收尾才
    // 跳进气泡，普通问答体验不可接受），tool_call 到达时才确认为旁白段。
    let hasTool = false
    // 当前直播旁白段序号：tool_call 确认上一段后递增，新段用新 id（React key 稳定）
    let liveNarrSeq = 0
    // 原生思考流（thinking SSE 事件，推理模型 reasoning 通道）：与 <think> 内联拆分并列展示
    let nativeThinking = ''
    // 已喂给时间线的 <think> 内联思考文本（splitThink 前缀稳定，长度差即本次增量）
    let prevThink = ''
    // 空回复兜底的排除条件：出过错或产出过媒体附件时不算"回复为空"
    let errored = false
    let hasMedia = false
    let hasScene = false
  // 已出现过的子代理 id（PLAN-SUBAGENT-VISUAL）：时间线占位段只在首次追加，
  // 避免每条子代理事件都触发一次时间线写入与落盘
  const subagentSeen = new Set<string>()
    /**
     * 断线续传自愈（网络闪断 → 断管 → 3s 自动 join 接回）：owner 端流被掐断时
     * streamChat 的 catch 会给气泡打 error/errorCode=INTERNAL，接回后 stream 又把
     * isStreaming 拉回 true——错误卡不解会一直挂在正在输出的气泡上（重试入口也可点）。
     * 收到第一条真实流内容（text/thinking/tool_call）即视为「流还活着」，一次性清错。
     */
    let resumeErrorCleared = false
    const clearResumeError = () => {
      if (resumeErrorCleared || !ids.assistantId) return
      resumeErrorCleared = true
      const sidSource = sid === useChatStore.getState().sessionId
        ? useChatStore.getState().messages
        : (useChatStore.getState().messagesBySession[sid] ?? [])
      const cur = sidSource.find((m) => m.id === ids.assistantId)
      if (!cur?.error) return // 没有残留错误：零写入（updateMessage 会触发落盘+同步）
      updateMessage(ids.assistantId, { error: undefined, errorCode: undefined, errorDetail: undefined }, sid)
    }
    /** 把工具调用前累积的正文切成旁白段（最终回答不调用，留在正文气泡）。
     *  2026-12-23 旁白直播：首个 tool_call 后的段落已由 text 事件逐 delta 直播进
     *  过程区（upsertTimelineText），这里只需递增序号开新段；首个 tool_call 前的
     *  旁白没有直播段（当时无法与最终回答区分），仍走补建确认段的老路径。 */
    const flushNarration = () => {
      if (!ids.assistantId) return
      const { content } = splitThink(raw, false)
      const delta = content.slice(narrationCursor).trim()
      narrationCursor = content.length
      if (!delta) return
      if (hasTool) {
        // 直播段已在过程区且文本正确，就地确认为正式旁白段（不换 id，避免行重挂载）；
        // 递增序号让下一段文本用新 id 直播
        liveNarrSeq++
        return
      }
      appendTimelineSegment(ids.assistantId, {
        kind: 'text',
        id: `${ids.assistantId}-narr-${narrationCursor}`,
        text: delta,
      }, sid)
    }
    /** 流收尾摘掉当前直播旁白段：收尾时它若不是旁白（没有再来的 tool_call），
     *  就是最终回答正文——留在气泡渲染即可；是旁白的情形（tool_call 已确认过）
     *  此时 id 已递增，摘不到，天然只处理「最终回答」这一种。 */
    const settleLiveNarration = () => {
      if (!ids.assistantId || !hasTool) return
      removeTimelineSegment(ids.assistantId, `${ids.assistantId}-narr-live-${liveNarrSeq}`, sid)
    }
    const applySplit = (final: boolean) => {
      if (!ids.assistantId) return null
      const { thinking, content } = splitThink(raw, final)
      // 内联 <think> 通道的思考增量进时间线（与工具调用交替的关键）
      if (thinking.length > prevThink.length) {
        appendTimelineThinking(ids.assistantId, thinking.slice(prevThink.length), sid)
        prevThink = thinking
      }
      const steps: { id: string; text: string }[] = []
      if (thinking) steps.push({ id: `${ids.assistantId}-think`, text: thinking })
      if (nativeThinking) steps.push({ id: `${ids.assistantId}-native`, text: nativeThinking })
      updateMessage(ids.assistantId, { content, thinking: steps }, sid)
      return { thinking, content }
    }
    // 轮次小计按轮 upsert（同一轮只保留最新一条，流式重放不堆积）
    const appendRoundStat = (assistantId: string, stat: NonNullable<Message['roundStats']>[number]) => {
      const msg = useChatStore.getState().messagesBySession[sid]
        ?.find((m) => m.id === assistantId)
        ?? (sid === useChatStore.getState().sessionId
          ? useChatStore.getState().messages.find((m) => m.id === assistantId)
          : undefined)
      const existing = msg?.roundStats ?? []
      const idx = existing.findIndex((s) => s.round === stat.round)
      const next = idx >= 0
        ? existing.map((s, i) => (i === idx ? stat : s))
        : [...existing, stat]
      return next
    }

    // 完整事件可能跨 chunk，按 \n\n 分割
    const handleEvent = (event: string, data: string) => {
      if (!data) return
      let payload: SsePayload
      try {
        payload = JSON.parse(data) as SsePayload
      } catch {
        return
      }
      switch (event) {
        case 'text':
          if (payload.content) {
            clearResumeError()
            raw += payload.content
            const split = applySplit(false)
            // 旁白直播（2026-12-23）：首个 tool_call 之后的文本增量逐 delta 直播进
            // 过程区（气泡正文由渲染层 stripNarration 按时间线剥掉）。首个 tool_call
            // 前的正文仍只进气泡——此时无法与最终回答区分，无工具回合的正文若也进
            // 过程区，收尾才跳进气泡，普通问答体验不可接受。
            if (hasTool && ids.assistantId && split) {
              const live = split.content.slice(narrationCursor).trim()
              if (live) {
                upsertTimelineText(ids.assistantId, {
                  kind: 'text',
                  id: `${ids.assistantId}-narr-live-${liveNarrSeq}`,
                  text: live,
                }, sid)
              }
            }
          }
          break
        case 'tool_call': {
          clearResumeError()
          const toolId = payload.id ?? uid()
          addToolCall(ids.assistantId, {
            id: toolId,
            name: payload.name ?? 'unknown',
            input: payload.input ?? '',
            status: 'running',
            round: typeof payload.round === 'number' ? payload.round : undefined,
          }, sid)
          // 工具调用前先落旁白段：模型在两次工具之间说的话按这个边界天然分块，
          // 时间线上就呈现「解说 → 工具 → 解说 → 工具」的真实时序（截图口径）
          flushNarration()
          // 首个 tool_call 之后文本增量改走旁白直播（text 事件分支）
          hasTool = true
          // 时间线按时序记录工具段（与思考/技能交替渲染的关键）
          if (ids.assistantId) {
            appendTimelineSegment(ids.assistantId, {
              kind: 'tool',
              id: toolId,
              name: payload.name ?? 'unknown',
            }, sid)
          }
          // 技能加载在气泡上显性展示：模型自主调 loadSkill 时解析参数里的技能名
          if (payload.name === 'loadSkill' && payload.input) {
            try {
              const args = JSON.parse(payload.input) as { name?: string }
              if (args.name) mergeSkillsLoaded(ids.assistantId, [args.name], sid)
            } catch {
              // input 非 JSON 时忽略，工具细节仍在工具调用轨迹里可见
            }
          }
          break
        }
        case 'subagent': {
          // 子代理过程事件（PLAN-SUBAGENT-VISUAL）：子代理在自己的线程里跑，
          // 事件经后端桥转发到主会话流。写入按子代理 id 分组的明细，
          // 时间线只放一个 subagent 段占位——展开后看 turns 与工具调用。
          if (!ids.assistantId) break
          const workerId = payload.workerId
          if (!workerId) break
          const kind = payload.subKind ?? ''
          const tier = payload.tier ?? 'worker'
          if (kind === 'turn') {
            upsertSubagent(ids.assistantId, {
              id: workerId,
              tier,
              status: 'running',
              turns: [{ round: payload.subRound ?? payload.round ?? 0, text: payload.text ?? '' }],
            }, sid)
          } else if (kind === 'tool') {
            upsertSubagent(ids.assistantId, {
              id: workerId,
              tier,
              status: 'running',
              tools: [{
                toolId: payload.toolId ?? `${workerId}-tool`,
                toolName: payload.toolName ?? 'unknown',
                input: payload.input,
                output: payload.output,
                durationMs: payload.durationMs,
                done: payload.done === true,
              }],
            }, sid)
          } else if (kind === 'final') {
            upsertSubagent(ids.assistantId, {
              id: workerId,
              tier,
              status: payload.status ?? 'done',
            }, sid)
          }
          // 时间线占位段：只在子代理首次出现时追加（同 id 幂等，重复调用不重排位置）。
          // 子代理事件密集（十几轮），每次都写一次时间线会让落盘 IO 打满——
          // 占位段本身幂等，故用「已出现过则跳过」避开重复持久化。
          if (!subagentSeen.has(workerId)) {
            subagentSeen.add(workerId)
            appendTimelineSegment(ids.assistantId, {
              kind: 'subagent',
              id: workerId,
              workerId,
              name: tier === 'scout' ? '只读侦察子代理' : '可写执行子代理',
            }, sid)
          }
          break
        }
        case 'tool_result':
          if (payload.id) {
            updateToolCall(ids.assistantId, payload.id, {
              // hook 改写生效时后端随结果带回生效参数，覆盖 tool_call 阶段的原参（三读者一致）
              ...(payload.input ? { input: payload.input } : {}),
              output: payload.output,
              status: 'completed',
              durationMs: typeof payload.durationMs === 'number' ? payload.durationMs : undefined,
            }, sid)
          }
          break
        case 'thinking':
          // 原生思考流（推理模型 reasoning 通道）：累积后与 <think> 内联拆分并列展示；
          // 增量同步喂给时间线（思考与工具交替）
          if (payload.content) {
            clearResumeError()
            nativeThinking += payload.content
            if (ids.assistantId) appendTimelineThinking(ids.assistantId, payload.content, sid)
            applySplit(false)
          }
          break
        case 'round_stat':
          // 一轮 LLM 调用完成的小计（耗时/token），随消息持久化供气泡展示
          if (typeof payload.round === 'number') {
            updateMessage(ids.assistantId, { roundStats: appendRoundStat(ids.assistantId, {
              round: payload.round,
              inputTokens: typeof payload.inputTokens === 'number' ? payload.inputTokens : undefined,
              outputTokens: typeof payload.outputTokens === 'number' ? payload.outputTokens : undefined,
              durationMs: typeof payload.durationMs === 'number' ? payload.durationMs : undefined,
            }) }, sid)
          }
          break
        case 'progress':
          // 搜索/抓取/轮数预算进度（-1 = 该预算不在本链路生效，不展示对应进度）
          {
            const su = payload.searchUsed ?? -1
            const fu = payload.fetchUsed ?? -1
            const ru = payload.roundsUsed ?? -1
            if (su >= 0 || fu >= 0 || ru >= 0) {
              updateMessage(ids.assistantId, { progress: {
                searchUsed: su,
                searchMax: payload.searchMax ?? -1,
                fetchUsed: fu,
                fetchMax: payload.fetchMax ?? -1,
                roundsUsed: ru,
                roundsMax: payload.roundsMax ?? -1,
              } }, sid)
            }
          }
          break
        case 'skill': {
          // 用户指定技能：服务端已强制注入全文，前端在助手气泡上展示技能卡
          const names = Array.isArray(payload.names)
            ? payload.names.filter((n): n is string => typeof n === 'string')
            : []
          if (ids.assistantId && names.length) {
            mergeSkillsLoaded(ids.assistantId, names, sid)
            // 时间线记录技能段（skill 事件在流首到达，位于所有思考/工具之前）
            names.forEach((name, i) => {
              appendTimelineSegment(ids.assistantId, {
                kind: 'skill',
                id: `${ids.assistantId}-skill-${i}-${name}`,
                name,
              }, sid)
            })
          }
          break
        }
        case 'media':
          if (payload.fileUrl) {
            hasMedia = true
            updateMessage(ids.assistantId, {
              fileUrl: payload.fileUrl,
              // 保留流式过程中已产生的文本/工具轨迹，仅叠加媒体信息
              type: (payload.type as 'image' | 'audio' | 'ppt') ?? 'image',
              fileName: payload.type === 'ppt' ? extractFileName(payload.fileUrl) : undefined,
            }, sid)
          }
          break
        case 'scene':
          // 场景卡（PLAN-MEITUAN-COUPON 信封协议）：叠加写入，保留已流文本/工具轨迹；
          // 随消息持久化，刷新/换窗/观看窗口由注册表（scenes/registry）分发渲染
          if (payload.type) {
            hasScene = true
            updateMessage(ids.assistantId, {
              scene: { type: payload.type, data: payload.data ?? {} },
            }, sid)
          }
          break
        case 'round':
          // agent 循环进入第 N 轮 LLM 调用（每轮"思考→工具"算一轮）：实时写入，气泡展示"第 N 轮"
          if (typeof payload.round === 'number' && payload.round > 0) {
            updateMessage(ids.assistantId, { agentRounds: payload.round }, sid)
            // 注入时机透明：插话发出时记了所在轮，模型看到该轮（round ≥ 发出轮）即标记已注入
            consumeInterjection(sid, payload.round)
          }
          break
        case 'interjected': {
          // 插话上屏广播（KNOWN-ISSUE-INTERJECT-TAIL-RACE）：interject 受理成功即经 hub
          // 发到所有订阅端——观看端同步上屏插话气泡（不再画面分叉），插话端本地已上过则幂等跳过
          const round = typeof payload.round === 'number' ? payload.round : 0
          const text = typeof payload.text === 'string' ? payload.text : ''
          const ticketId = typeof payload.id === 'string' && payload.id ? payload.id : undefined
          if (text) {
            useChatStore.getState().addInterjectedMessage(sid, text, round, ticketId)
          }
          break
        }
        case 'todo':
          // 任务清单批次快照（PLAN-TASK-RAIL）：todo_write 后整体覆盖渲染，
          // 空批次数组也写（轨道归零消失）；不做增量 diff，与服务端全量替换语义对齐
          if (Array.isArray(payload.batches)) {
            useChatStore.getState().setTodos(sid, payload.batches as TodoBatch[])
          }
          break
        case 'usage': {
          const usagePatch: Partial<Message> = { usage: {
            model: payload.model ?? 'default',
            inputTokens: payload.inputTokens,
            outputTokens: payload.outputTokens,
            cachedTokens: payload.cachedTokens,
            contextWindow: payload.contextWindow,
            contextTokens: payload.contextTokens,
            turnCumulativeTokens: payload.turnCumulativeTokens,
            durationMs: typeof payload.durationMs === 'number' ? payload.durationMs : undefined,
          } }
          // 权威终值：仅在有值时覆盖，避免把 round 事件写入的实时轮数抹成 undefined
          if (typeof payload.rounds === 'number' && payload.rounds > 0) {
            usagePatch.agentRounds = payload.rounds
          }
          updateMessage(ids.assistantId, usagePatch, sid)
          break
        }
        case 'done':
          applySplit(true)
          // 用户叫停也走 done（带 stopped 标记）：completeAll 只关连接、订阅端没有终态信号时
          // 会被当成正常结束，空正文渲染成「(回复为空)」空气泡——这里统一落终止语义
          updateMessage(ids.assistantId, payload.stopped ? { isStreaming: false, stopped: true } : { isStreaming: false }, sid)
          // 回合结束 → 异步要「快捷提示词」推荐（失败静默；观看端不要，避免重复请求）。
          // isAborted 排除：用户叫停与 done 有竞态窗（停止信号已置位而 done 先到），
          // 此时该回合实为 stopped，不该再花一次 LLM 调用、也不该冒推荐条
          if (!watching && ids.assistantId && !(isAborted?.() ?? false)) {
            useChatStore.getState().requestSuggestions(sid, ids.assistantId)
          }
          // 收尾期降级排队（2026-12-15）：done 已发出即本端回合结束，立即清本地 busy 计数
          // ——后端 detach 与登记表出表放锁之间有窗口，3s 轮询的 activeStreams 可能还带
          // 该会话条目（closing 标记未及刷新）；不清计数 ownerBusy 在收尾窗口内仍为真，
          // 新发送会走插话被后端拒绝成黑洞。计数制幂等，streamChat finally 重复清安全
          useChatStore.getState().setProcessing(false, sid)
          // 教训候选补拉（PLAN-LESSON-CONFIRM-LITE）：蒸馏是收尾后异步短调用，done 时
          // 候选多半还没落库——5s 后补拉一次（拉取为主，SSE 事件推不出去不补推）
          setTimeout(() => {
            useChatStore.getState().refreshLessonCandidates(sid)
          }, 5000)
          // 插话挂起自愈（KNOWN-ISSUE-INTERJECT-TAIL-RACE 兜底）：流收尾后 5s 内既无
          // consumed（round 事件）也无 undelivered（收尾事件丢失/迟到插话被闸门拒绝后
          // 前端没走补发链路），挂起的「已插话」气泡转「未送达」并自动补发
          setTimeout(() => {
            useChatStore.getState().markInterjectionsStuck(sid)
          }, 5000)
          break
        case 'plan_saved':
          // plan 模式计划存档（PLAN-PLAN-MODE-AUTOSAVE）：服务端落盘后广播路径。
          // 独立槽位（planNotices）——与压缩提示分槽：同槽会互相顶掉，存档路径恰是
          // 用户「确认执行时引用」的凭据，不能被压缩横幅吞掉
          if (typeof payload.planPath === 'string' && payload.planPath) {
            setPlanNotice(sid, { type: 'plan_saved', planPath: payload.planPath })
          }
          break
        case 'notice':
          if (payload.type === 'watching') {
            watching = true
            onWatching?.(payload)
          } else if (payload.type === 'compacting' || payload.type === 'compacted'
              || payload.type === 'compaction_failed' || payload.type === 'degraded'
              || payload.type === 'budget_half' || payload.type === 'budget_low') {
            // 上下文整理进度（压缩/占位降级）与轮数预算水位：顶栏提示（不落消息体）
            setCompaction(sid, {
              type: payload.type,
              messageCount: payload.messageCount,
              estTokens: payload.estTokens,
              keptCount: payload.keptCount,
              estTokensAfter: payload.estTokensAfter,
              checkpointSeq: payload.checkpointSeq,
              incrementTokens: payload.incrementTokens,
              contextWindow: payload.contextWindow,
              gateTokens: payload.gateTokens,
              reason: payload.reason,
              round: payload.round,
              roundsMax: payload.roundsMax,
            })
          } else if (payload.type === 'llm_retry') {
            // 上游瞬态故障自动重试（PLAN-AUTO-PLAN-EXECUTE T6）：退避那几秒界面没有输出，
            // 用同一槽位提示「N 秒后自动重试」。它会顶掉同槽的压缩提示——两者都只在
            // 请求发出前后出现，且重试更紧迫；重试成功后的下一条进度事件自然覆盖它
            setCompaction(sid, {
              type: 'llm_retry',
              attempt: typeof payload.attempt === 'number' ? payload.attempt : undefined,
              attemptsMax: typeof payload.attemptsMax === 'number' ? payload.attemptsMax : undefined,
              backoffMs: typeof payload.backoffMs === 'number' ? payload.backoffMs : undefined,
              errorCode: payload.code,
            })
          }
          break
        case 'confirm_required':
          // 危险操作确认：入会话队列（输入框上方浮卡的唯一数据源），并挂到该会话
          // 正在运行的最新工具调用上（工具行「等待确认」徽标）。SSE 是即时通道，
          // 断线/晚接入由 ConfirmPanel 的服务端对账轮询兑底
          if (payload.confirmId) {
            addSessionConfirm(sid, {
              confirmId: payload.confirmId,
              description: payload.description ?? '',
              kind: payload.kind ?? 'shell',
            })
            attachConfirm(sid, {
              confirmId: payload.confirmId,
              description: payload.description ?? '',
              kind: payload.kind ?? 'shell',
            })
          }
          break
        case 'interjection_undelivered': {
          // 插话未送达（最终作答轮注入，没有下一轮、模型从未看到）：气泡标「未送达」，
          // 再交 InputArea 补发通道把文本转正式消息自动重发（延 800ms 等本条流 busy 落定）。
          // 票据制载荷 {items:[{id,text}]}；旧后端 {texts:[...]} 兼容（id 缺省退回文本匹配）
          const rawItems = Array.isArray(payload.items) ? payload.items : []
          const items: InterjectionTicket[] = rawItems
            .filter((it: unknown): it is { id?: string; text?: string } => !!it && typeof it === 'object')
            .map((it) => ({ id: typeof it.id === 'string' && it.id ? it.id : undefined,
              text: typeof it.text === 'string' ? it.text : '' }))
            .filter((it) => it.text.length > 0)
          const legacyTexts = Array.isArray(payload.texts)
            ? payload.texts.filter((t: unknown): t is string => typeof t === 'string' && t.length > 0)
            : []
          const tickets: InterjectionTicket[] = items.length
            ? items : legacyTexts.map((text: string) => ({ text }))
          if (tickets.length) {
            useChatStore.getState().markInterjectionsUndelivered(sid, tickets)
            setTimeout(() => {
              window.dispatchEvent(new CustomEvent('interjection-undelivered',
                { detail: { sessionId: sid, items: tickets } }))
            }, 800)
          }
          break
        }
        case 'error':
          errored = true
          // SESSION_BUSY 不污染占位气泡（PLAN-SESSION-BUSY-QUEUE 2.1a）：busy 是可排队
          // 瞬态而非终态错误，气泡由 streamChat 侧收尾统一处理（dropMessage + 转可见排队）；
          // 此处只置 errored 防流关闭兜底给气泡填 EMPTY_REPLY，也不走自动续跑（不属于其范畴）
          if (payload.code === 'SESSION_BUSY') {
            // 撞锁退避（2026-12-24 排队闪屏修复）：出箱重发再撞锁说明服务端锁未放，
            // 立即重入箱会被 1s probe 再出箱→POST→再撞锁，每秒一轮请求风暴；且每轮
            // setProcessing 翻转驱动输入区/状态栏闪屏。记录撞锁时刻，出箱守卫据此退避
            busyRetryAtRef.current.set(sid, Date.now() + 3_000)
            onBusyStopped?.()
            break
          }
          // AUTO_RESUME_CLAIMED（PLAN-SUBAGENT-MVP P2-1 阶段 B）：后端兜底续跑已抢到该回合的
          // 续跑权，本次前端续跑作废——不是错误，不污染气泡，只结束本次流。
          if (payload.code === 'AUTO_RESUME_CLAIMED') {
            onAutoResumeClaimed?.()
            break
          }
          // INTERJECTION_PENDING（方案 C，PLAN-INTERJECT-MEMORY-PERSIST）：插话未消化触发
          // 自动续跑——是正常流转不是错误，不往气泡写错误标记，续跑逻辑照走。
          // TODOS_PENDING（PLAN-AUTO-PLAN-EXECUTE T4）：完成闸门——执行阶段收尾时任务清单仍有未完成项；
          // 带 autoResume 的同上，不带的是停手提示（无进展/达续跑上限），照常留提示卡
          const gateContinues = payload.code === 'TODOS_PENDING' && payload.autoResume === true
          if (payload.code !== 'INTERJECTION_PENDING' && !gateContinues) {
            updateMessage(ids.assistantId, {
              isStreaming: false,
              error: payload.message ?? '未知错误',
              errorCode: payload.code ?? 'INTERNAL',
              errorDetail: payload.detail,
            }, sid)
          }
          // 长任务自动续跑（PLAN-LONG-TASK + PLAN-CONTEXT-ANCHOR L4）：预算耗尽且开关开启时
          // 自动补发「继续当前任务：<resumeGoal>」，记忆里进度全在（超限检查在循环顶部），
          // 等效分段执行。UPSTREAM_TRANSIENT（超时/断连等瞬态故障）同链路，但上限压到 3 段：
          // 提供方抖动值得试几次，提供方真挂掉时续 20 段只是烧钱刷历史（2026-12-12 续跑风暴）。
          // OUTPUT_TRUNCATED（回复触及 maxTokens 被截断）：同 BUDGET_EXHAUSTED 档 20 段——
          // 后端已按「首段才自动续」分流，续跑段再截断不会再发带 autoResume 的载荷。
          // 只有「拥有这条流的窗口」才续跑：观看端/旁观端也收得到同一个 error 广播，若各自
          // 重发就变成 N 份并发续跑。watching 由 notice(watching) 置位，是本地最可靠的归属判据。
          // CONTEXT_OVERFLOW（上下文超窗口）：后端已置强制压缩信号，续跑请求进来时先折叠
          // 再发模型——即「压缩一次 + 重试一次」
          // TODOS_PENDING（完成闸门）：段数上限由服务端把关（每条任务链默认 5 段、无进展即停），
          // 前端只沿用 20 段硬上限——本地的段号计数是各错误码共用的，压到 5 会误拦后端的合法续跑
          const resumeCap = payload.code === 'UPSTREAM_TRANSIENT' ? 3 : 20
          // 错误到达时刻：用户在此之后点停止 → 待触发的续跑在 handler 侧作废
          // （定时器无法逐一登记取消，改到触发点比对 dismissedStreams 时间戳）
          const errAt = Date.now()
          if (!watching
              && (payload.code === 'BUDGET_EXHAUSTED' || payload.code === 'UPSTREAM_TRANSIENT'
              || payload.code === 'CONTEXT_OVERFLOW' || payload.code === 'OUTPUT_TRUNCATED'
              || payload.code === 'INTERJECTION_PENDING' || payload.code === 'TODOS_PENDING')
              && payload.autoResume) {
            const seg = useChatStore.getState().bumpAutoResume(sid)
            // 分段上限（计数持久化，刷新页面不清零）：预算耗尽 20 段（×单段预算 200 轮=
            // 4000 轮，实质不设限仍留兜底）；瞬态失败 3 段。超限不再续跑，留错误卡给用户手动重试
            if (seg <= resumeCap) {
              const goal = typeof payload.resumeGoal === 'string' ? payload.resumeGoal : undefined
              // 回合锚：续跑请求原样回传，服务端据此精确抢占同一回合的续跑权（PLAN-SUBAGENT-MVP P2-1 阶段 B）
              const turnId = typeof payload.resumeTurnId === 'string' ? payload.resumeTurnId : undefined
              // 完成闸门的续跑文案由服务端拼好（带未完成项明细），有则优先于按 goal 拼接
              const resumeMessage = typeof payload.resumeMessage === 'string' ? payload.resumeMessage : undefined
              // 评审 A1：按段数指数退避（1s/2s/4s…封顶 30s）——上游持续 5xx 时固定 800ms
              // 会在数秒内连发 20 段失败风暴；评审 A2：事件带 sid，续跑必须落回原会话
              // （长任务正是用户切走会话的高发场景，无 sid 会错投进当前浏览的会话）
              // INTERJECTION_PENDING 无 goal 也续：插话本身就是明确的续跑理由
              if (!goal && !resumeMessage && payload.code !== 'INTERJECTION_PENDING') return // 无目标锚定（startTurnQuietly 失败）：只提示手动继续，不自动裸续
              const delayMs = Math.min(30_000, 1000 * 2 ** (seg - 1))
              setTimeout(() => {
                window.dispatchEvent(new CustomEvent('auto-resume', { detail: { seg, goal, sid, errAt, turnId, message: resumeMessage } }))
              }, delayMs)
            }
          }
          break
        default:
          break
      }
    }

    try {
      while (true) {
        const { done, value } = await reader.read()
        if (done) break
        buffer += decoder.decode(value, { stream: true })

        // 按空行切分完整事件块
        const parts = buffer.split('\n\n')
        buffer = parts.pop() ?? ''
        for (const part of parts) {
          // 修复：event 名按事件块独立解析（原实现跨块共享变量，
          // 事件块缺 event: 行时会误用上一个块的事件名）
          const lines = part.split('\n')
          let eventName = 'message'
          const dataLines: string[] = []
          for (const line of lines) {
            if (line.startsWith('event:')) {
              eventName = line.slice(6).trim()
            } else if (line.startsWith('data:')) {
              // SSE 规范：多行 data 用 \n 拼接
              dataLines.push(line.slice(5).replace(/^ /, ''))
            }
          }
          handleEvent(eventName, dataLines.join('\n'))
        }
      }
    } finally {
      // 旁白直播收尾（done/网络错误/用户叫停都经这里）：摘掉当前直播段——
      // 它要么是最终回答正文（回落气泡），要么已被 tool_call 确认（序号已递增摘不到）
      settleLiveNarration()
    }
    // 兜底：流结束时若仍在 streaming，关闭标记并做最终拆分
    applySplit(true)
    if (ids.assistantId) {
      updateMessage(ids.assistantId, { isStreaming: false }, sid)
      const cancelled = isAborted?.() ?? false
      if (!watching && cancelled) {
        if (markStoppedOnCancel) {
          // 用户叫停（done/abort 竞态窗：done 先到而停止信号也已置位）：保留气泡标 stopped，
          // 已发生的思考/工具时间线不蒸发（与 streamChat catch 的 AbortError 分支同语义）
          updateMessage(ids.assistantId, { stopped: true }, sid)
        } else {
          // 观看流关闭：撤掉本地影子气泡（原行为；真实气泡由发起窗口权威推送）
          dropMessage(ids.assistantId, sid)
        }
      } else if (!watching && !raw.trim() && !errored && !hasMedia && !hasScene) {
        // 空回复兜底：模型没有产出任何文本（且无媒体附件/错误块）时显示占位文案；
        // 观看模式不显示占位（真正的内容属于被观看的那条消息）
        updateMessage(ids.assistantId, { content: EMPTY_REPLY }, sid)
      }
    }
    // 终态立即推服务端：常驻 600ms 防抖可能因切会话/刷新丢失，导致库里留下流式中间态
    flushMessagePushes()
    // 流结束仍停在「压缩中」= 进度事件丢了（超时/断开），不留悬挂提示
    clearStaleCompacting(sid)
    return watching
  }

  /** 观看另一窗口/浏览器正在运行的会话流（自动接入，不占会话锁）。
   *  消息 id 复用发起端的（notice 事件携带），多窗口合并时天然去重。 */
  const watchSession = useCallback(
    async (targetSessionId: string) => {
      if (abortRefs.current.has(targetSessionId)) return // 该会话已有流在跑
      const controller = new AbortController()
      abortRefs.current.set(targetSessionId, controller)
      // assistantId 由 notice 事件创建消息后回填
      const ids = { assistantId: '' }
      try {
        const resp = await fetch('/api/v1/himate/chat/stream/join', {
          method: 'POST',
          headers: {
            'Content-Type': 'application/json',
            Accept: 'text/event-stream',
            'X-Client-Id': getClientId(),
            ...(localStorage.getItem('himate.auth.token')
              ? { Authorization: `Bearer ${localStorage.getItem('himate.auth.token')}` }
              : {}),
          },
          body: JSON.stringify({ sessionId: targetSessionId }),
          signal: controller.signal,
        })
        if (!resp.ok || !resp.body) {
          if (resp.status === 401) {
            localStorage.removeItem('himate.auth.token')
            window.dispatchEvent(new CustomEvent('himate:unauthorized'))
          }
          throw new Error(`SSE 连接失败: ${resp.status}`)
        }
        await consumeSSE(resp, targetSessionId, ids, (payload) => {
          // 复用发起端消息 id 建立本地气泡（id 相同 → 多窗口消息合并去重）
          // 纯附件场景正文为空但有 userFiles，也要渲染附件气泡（条件不能卡正文非空）
          if (payload.userMessageId && (payload.userMessage || payload.userFiles?.length)) {
            // 附件清单随 watching 事件同步（2026-12-12）：观看端重建与发起端同构的附件气泡
            // （图片内联预览 + 文档卡），url 按 image kind 拼 /files/ 访问地址
            const watchFiles = payload.userFiles?.length
              ? payload.userFiles.map((f) => ({
                  ...f,
                  url: f.kind === 'image' ? `/files/${f.path}` : undefined,
                }))
              : undefined
            addMessage({
              id: payload.userMessageId,
              role: 'user',
              content: payload.userMessage,
              type: watchFiles?.length
                ? (watchFiles.some((f) => f.kind === 'image') ? 'image' : 'file')
                : 'text',
              files: watchFiles,
            }, targetSessionId)
          }
          ids.assistantId = payload.assistantId || `watch-a-${Date.now()}`
          addMessage({
            id: ids.assistantId,
            role: 'assistant',
            content: '',
            isStreaming: true,
            toolCalls: [],
          }, targetSessionId)
          // 幂等补位：addMessage 对已存在的同 id 消息（本地历史/另一窗口推送过的已完结
          // 气泡）直接跳过，isStreaming:true 传不进去——观看端复活不了流式态，turn-process
          // 头部停在「已处理」而发起端在跑（2026-12-10 实测画面分叉第二根因）。显式拉回
          // 流式态；正文/轨迹由后续快照重放与实时事件填充
          updateMessage(ids.assistantId, { isStreaming: true }, targetSessionId)
        }, () => controller.signal.aborted)
      } catch (err) {
        if (err instanceof DOMException && err.name === 'AbortError') {
          // 观看端点停止：abort() 掐的是本端 watch 控制器（服务端同步被叫停）。此前这里直接
          // 跳过，影子气泡的 isStreaming 永远是 true——loading 图标挂死不收（2026-12-25 实测）。
          // 与发起端 AbortError 分支同口径：已发生的思考/工具保留，气泡标终止态
          if (ids.assistantId) {
            updateMessage(ids.assistantId, { isStreaming: false, stopped: true }, targetSessionId)
          }
        } else if (ids.assistantId) {
          updateMessage(ids.assistantId, { isStreaming: false }, targetSessionId)
        }
        clearStaleCompacting(targetSessionId)
      } finally {
        if (abortRefs.current.get(targetSessionId) === controller) {
          abortRefs.current.delete(targetSessionId)
        }
      }
    },
    [addMessage, updateMessage, addToolCall, updateToolCall],
  )

  /**
   * SESSION_BUSY / viewer 撞锁转可见排队（PLAN-SESSION-BUSY-QUEUE 2.1b/c/e）：撞会话锁
   * （余热收尾 / 媒体生成占锁 / 跨窗口并发）不再盲重试闪屏——用户消息入发件箱挂
   * 「排队中」徽章（FIFO 串行 + localStorage 持久化），入箱后 1s 快速探测锁空即出箱发出。
   */
  const enqueueQueued = (sid: string, req: ChatRequest) => {
    // clientUserMessageId 归一化：无 id 的调用方（auto-resume 续跑段）补生成——出箱时
    // 依赖它清「排队中」徽章，缺 id 则 updateMessage 找不到气泡、徽章悬死。
    // _enqueuedAt 保留原值：出箱撞锁重入（dequeue→发送→SESSION_BUSY→再入箱）若重置
    // 计时，60s 超时守卫永远等不到，锁挂死时变成无限重入循环——计时基准必须是
    // 该消息首次入箱时刻（plan 隐患 4）
    const queuedReq = {
      ...req,
      clientUserMessageId: req.clientUserMessageId ?? uid(),
      _enqueuedAt: req._enqueuedAt ?? Date.now(),
    }
    useChatStore.getState().enqueueOutbox(sid, queuedReq)
    // 排队徽章统一走 store（markUserQueued）：会话未加载时判定存在性须 loadMessages
    // 兜底，调用方自判会误判「气泡不存在」→ addMessage 幂等 return → 徽章丢失
    useChatStore.getState().markUserQueued(sid, queuedReq)
    // 快速探测（2.1e）：1s 间隔派事件让 ChatWindow 刷新活跃流并立即尝试出箱——
    // 只刷不排出箱仍要等 3s 常驻轮询（不达 plan 的 1–2s 目标）。锁空即发（「立马
    // 响应」，2026-12-06 用户反馈）；自终止：该会话箱子清空或探测超 15s（对齐后端
    // 看门狗放锁承诺），之后交棒 3s 常驻轮询。出箱由 drainOutbox 判定，
    // dequeueOutbox 同步原子无双发。
    const probeStartedAt = Date.now()
    const probe = () => {
      const s = useChatStore.getState()
      const box = s.pendingOutbox[sid]
      if (!box || box.length === 0) return
      if (Date.now() - probeStartedAt > 15_000) return
      void s.refreshActiveStreams?.()
      window.dispatchEvent(new CustomEvent('outbox-probe', { detail: { sessionId: sid } }))
      setTimeout(probe, 1_000)
    }
    setTimeout(probe, 1_000)
  }

  /** busy 路径（2.1b）：占位 assistant 气泡就地转排队态（不删——删了又补是闪屏根因），
   *  用户气泡已在屏上，出箱时复用同 id 续写 */
  const enqueueBusyMessage = (sid: string, req: ChatRequest, assistantId: string) => {
    // 占位 assistant 气泡就地标 queued：撞锁时它刚创建、无内容，用户看到的是「我的消息
    // 发出去了，对方正在排队」而非「消息消失又出现」。assistantId 存进箱内条目，
    // 出箱时 streamChat 复用同 id 续写（clientAssistantId 分支）
    if (assistantId) {
      updateMessage(assistantId, { queued: true }, sid)
    }
    enqueueQueued(sid, { ...req, clientAssistantId: assistantId })
  }

  const streamChat = useCallback(
    async (req: ChatRequest, targetSid?: string) => {
      // 发起时刻的会话固化：排队重发时仍归属原会话，不受用户切走影响
      const sid = targetSid ?? useChatStore.getState().sessionId
      // 观看端输入锁（PLAN-MULTI-CLIENT-SESSION R2/R3）：非 owner 的跨浏览器观看端
      // 不打断别人的流，消息入可靠发件箱（≤5 条），流收尾后由轮询自动串行发出。
      // 判定只看 ownerId（R6.3）：自己（或复制标签页继承了 clientId 的 owner 分身）直发；
      // 其余一律排队——早期版本用 !abortRefs.has(sid) 排除本端流，但观看端 auto-join 的
      // watch 控制器同样占着 abortRefs，会把观看看成 owner 直发（steer 分支还会
      // cancelSessionStream 误杀发起端的流）。
      // 过滤 dismissed 流（2026-12-23 修复）：此前读裸 activeStreams——本端点过停止后
      // 被叫停的旧流仍被当成「别人在跑」，发送误入箱排队；closing 条目同理不拦
      // （done 已发，撞锁走 SESSION_BUSY 自动排队即可，无需提前入箱）
      const { activeStreams, dismissedStreams } = useChatStore.getState()
      const active = visibleActiveStreams({ activeStreams, dismissedStreams })
        .find((s) => s.sessionId === sid && !s.closing)
      if (active && active.ownerId && active.ownerId !== getClientId()) {
        // viewer 撞锁转可见排队（2.1c）：入箱 + 徽章 + 快速探测统一走 enqueueQueued
        // （_enqueuedAt 与 clientUserMessageId 归一化都在 helper 内，出箱守卫据此判定）
        enqueueQueued(sid, req)
        return
      }
      // steer 模式：该会话已有流在进行时打断它，新消息立即接管（而非忽略本次提交）；
      // 服务端同步脱离订阅。新请求若撞上未释放的会话锁会回落观看模式，等旧流结束后自动重发
      const existing = abortRefs.current.get(sid)
      if (existing) {
        existing.abort()
        void cancelSessionStream(sid)
      }
      // assistant 消息 id 生成后随请求上报（供观看端复用）；type 必须带：气泡渲染分支按 type 判定，
      // 缺 type 时气泡壳渲染但内容分支全跳过——出现「空白气泡」（2026-12-11）
      // 出箱复用（PLAN-STOP-INTERJECT-QUEUE-UX A2）：排队期间占位气泡已在屏上（撞锁时就地
      // 标 queued 而非删除），出箱时复用同 id 续写，列表不删不补
      const assistantId = req.clientAssistantId ?? uid()
      if (!req.clientAssistantId) {
        addMessage({
          id: assistantId,
          role: 'assistant',
          type: 'text',
          content: '',
          isStreaming: true,
          toolCalls: [],
        }, sid)
      } else {
        // 复用已上屏的占位气泡：清 queued 徽章、拉回流式态
        updateMessage(assistantId, { queued: false, isStreaming: true }, sid)
      }
      setProcessing(true, sid)
      setSessionStreaming(sid, true)

      // 为每次 SSE 请求创建独立的 AbortController
      const controller = new AbortController()
      abortRefs.current.set(sid, controller)

      let watching = false
      try {
        const resp = await fetch('/api/v1/himate/chat/stream', {
          method: 'POST',
          headers: {
            'Content-Type': 'application/json',
            Accept: 'text/event-stream',
            'X-Client-Id': getClientId(),
            ...(localStorage.getItem('himate.auth.token')
              ? { Authorization: `Bearer ${localStorage.getItem('himate.auth.token')}` }
              : {}),
          },
          body: JSON.stringify({ ...req, _enqueuedAt: undefined, sessionId: sid, clientAssistantId: assistantId }),
          signal: controller.signal,
        })

        if (!resp.ok || !resp.body) {
          if (resp.status === 401) {
            localStorage.removeItem('himate.auth.token')
            window.dispatchEvent(new CustomEvent('himate:unauthorized'))
          }
          throw new Error(`SSE 连接失败: ${resp.status}`)
        }

        watching = await consumeSSE(resp, sid, { assistantId }, undefined, () => controller.signal.aborted,
          () => {
            // busy 路径（PLAN-SESSION-BUSY-QUEUE 2.1b）：撞余热锁转可见排队——删占位
            // 气泡 + 入发件箱挂「排队中」徽章 + 快速探测，不再盲重试闪屏
            enqueueBusyMessage(sid, req, assistantId)
          },
          () => {
            // 续跑被后端兜底接管：本次请求作废，撤掉空占位气泡（无正文无错误，留着是
            // 一个永远「生成中」的空气泡）；真正的续跑由后端跑，进度经 StreamHub 广播回来
            dropMessage(assistantId, sid)
          }, true)
        if (watching) {
          // 观看模式：本次消息没有真正发出（服务端锁被上一条流占用）。转可见排队
          // （2.1c）——「观看」已消费旧流尾流事件（含 done），结束即代表收尾推进过；
          // 出箱若仍撞锁（尾流未死透）会再次入箱，快速探测 + 3s 轮询双驱动兑底
          enqueueBusyMessage(sid, req, assistantId)
          return
        }
      } catch (err) {
        if (err instanceof DOMException && err.name === 'AbortError') {
          // 用户主动取消（真停止语义）：气泡无条件保留并标 stopped——已发生的思考/工具调用
          // 是真实过程，不该因撤除凭空蒸发；此前 hasOutput 判断存在竞态（abort 时刻最后的
          // toolCall SSE 帧可能未消费，本地误判无产出而撤气泡）。 TurnProcess 头部据 stopped
          // 显示「已停止」，正文为空时不渲染「(回复为空)」占位
          updateMessage(assistantId, { isStreaming: false, stopped: true }, sid)
        } else {
          updateMessage(assistantId, {
            isStreaming: false,
            error: err instanceof Error ? err.message : String(err),
            errorCode: 'INTERNAL',
          }, sid)
        }
      } finally {
        // busy 计数收尾总是执行（计数制，重复减安全）：停止/steer 打断后旧流也要减计数，
        // 否则 busySessions 永久残留、会话卡在「生成中」
        setProcessing(false, sid)
        // 所有权校验：仅当本流仍是该会话的当前流时才清复位会话级标记，
        // 防止被 steer 打断的旧流在异步 catch 后把新流的处理状态误关
        if (abortRefs.current.get(sid) === controller) {
          abortRefs.current.delete(sid)
          setSessionStreaming(sid, false)
          clearStaleCompacting(sid)
          // 首轮对话结束，尝试把自动兜底标题升级为 LLM 语义化标题（内部有去重与守卫）
          if (!watching) useChatStore.getState().upgradeSessionTitle(sid)
        }
      }
    },
    [
      addMessage,
      updateMessage,
      addToolCall,
      updateToolCall,
      mergeSkillsLoaded,
      dropMessage,
      setProcessing,
      setSessionStreaming,
    ],
  )

  streamChatRef.current = streamChat
  /** 出箱守卫查询：该会话是否处于撞锁退避期（SESSION_BUSY 后 3s 内不出箱） */
  const isBusyBackingOff = useCallback((sid: string) => {
    const at = busyRetryAtRef.current.get(sid)
    return at !== undefined && Date.now() < at
  }, [])

  return { streamChat, watchSession, abort, enqueueQueued, isBusyBackingOff }
}
