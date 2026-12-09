import { useEffect, useRef, useState } from 'react'
import { COMPACTION_TTL_MS, useChatStore, visibleActiveStreams } from '../../stores/chatStore'
import type { CompactionNotice } from '../../types'
import MessageItem from './MessageItem'
import { Icon } from './Sidebar'
import { EmptyTemplateCards } from './PromptTemplates'
import './MessageList.css'

/** 草稿归属选择器：新会话发出首条消息前，可选归属项目或保持无项目任务（转正后随首条消息落库）。 */
function DraftOwnerPicker() {
  const draft = useChatStore((s) => s.draft)
  const sessionId = useChatStore((s) => s.sessionId)
  const projects = useChatStore((s) => s.projects)
  const setDraftProject = useChatStore((s) => s.setDraftProject)
  if (!draft || draft.id !== sessionId) return null
  return (
    <label className="draft-owner">
      <span className="draft-owner__label">会话归属</span>
      <select
        className="draft-owner__select"
        value={draft.projectId ?? ''}
        onChange={(e) => setDraftProject(e.target.value || null)}
      >
        <option value="">无项目任务</option>
        {projects.map((p) => (
          <option key={p.id} value={p.id}>{p.name}</option>
        ))}
      </select>
    </label>
  )
}

/** 上下文压缩进度横幅：后端 notice(compacting/compacted/compaction_failed) 事件驱动。
 *  顶栏状态字太小看不见（用户实证），横幅放消息流顶部；compacting 挂到收到终态或 TTL，
 *  终态（已压缩/失败）8s 自动淡出，失败态高亮可关闭。 */
export function CompactionBanner({ notice }: { notice: CompactionNotice }) {
  if (notice.type === 'compacting') {
    return (
      <div className="compaction-banner compaction-banner--running" data-tip="对话记录超过模型窗口阈值，正在把较早内容浓缩成摘要；原文已归档可回查">
        <span className="compaction-banner__dot" aria-hidden />
        正在压缩上下文（{notice.messageCount ?? '?'} 条 ≈ {fmtTokensShort(notice.estTokens)} tokens）…摘要完成后消息列表不变，原文可随时回查
      </div>
    )
  }
  if (notice.type === 'compaction_failed') {
    return (
      <div className="compaction-banner compaction-banner--failed" data-tip="摘要模型调用失败；完整对话已保留，后端会自动退避重试">
        ⚠ 上下文压缩失败——不影响对话继续，稍后自动重试
      </div>
    )
  }
  if (notice.type === 'compacted') {
    return (
      <div className="compaction-banner compaction-banner--done" data-tip="较早对话已浓缩为摘要，原文归档为检查点，可用回查功能检索">
        ✅ 上下文已压缩（{fmtTokensShort(notice.estTokens)} → {fmtTokensShort(notice.estTokensAfter)} tokens，原文归档为检查点 #{notice.checkpointSeq ?? '?'})
      </div>
    )
  }
  return null
}

/** 短 token 展示（横幅用）：79824 → 79.8k */
function fmtTokensShort(n?: number): string {
  if (n == null) return '?'
  return n >= 1000 ? `${(n / 1000).toFixed(1)}k` : String(n)
}

/** 消息列表，含空状态提示与自动滚动（新消息/流式输出时跟随底部）。
 *  回合开始（本会话流式由无到有）无条件瞬时跳回最底部并恢复跟随——长会话发送瞬间
 *  折叠窗口全量展开，内容在视口上方暴增会把视口留在半空；用户上滑离底（>64px）
 *  即暂停跟随——流式思考很长时可以安心往回看；点「回到底部」浮标或手动滚回
 *  底部附近（≤64px）自动恢复跟随。 */
/** 非活动会话默认渲染的最近消息条数；上滑到顶每次再放这么多条 */
const COLLAPSE_PAGE = 20

export default function MessageList() {
  const { messages, streamingSessions, sessionId, requestRetry, compactions, activeStreams, dismissedStreams } = useChatStore()
  const currentStreaming = !!streamingSessions[sessionId]
  // 压缩横幅只认「进行中/终态未过期」的通知；终态由 ChatWindow 既有定时器清理
  const compactionNotice = compactions[sessionId]
  const stale = !!compactionNotice && Date.now() - compactionNotice.receivedAt > COMPACTION_TTL_MS
  const bannerNotice = compactionNotice && !stale ? compactionNotice : null
  const bottomRef = useRef<HTMLDivElement>(null)
  const lastCount = useRef(0)
  /** 上一轮渲染时本会话是否在流式：用于判定「回合开始」（false→true 翻转） */
  const prevStreamingRef = useRef(false)
  /** 是否粘底跟随：用户上滑即 false，滚回底部/点浮标即 true。ref 避免订阅重渲染。 */
  const stickToBottom = useRef(true)
  /** 浮标显隐：仅 stick=false 时展示（订阅 boolean，变化才重渲染） */
  const [showBackToBottom, setShowBackToBottom] = useState(false)
  /** 已展开的较早消息条数（渐进加载）：非活动会话默认只渲染最近 COLLAPSE_PAGE 条，
   *  上滑到顶再放一页。切走即重置（key=sessionId，见下方 effect） */
  const [expandedCount, setExpandedCount] = useState(0)
  /** 加载更早消息前记录的「内容高度 - 滚动位置」，用于加载后补偿，避免视口跳跃 */
  const loadAnchorRef = useRef(0)
  /** 单页加载中的节流锁：惯性滚动会在一帧内多次触顶 */
  const loadingRef = useRef(false)

  // 切走即重置折叠：换会话时回到「最近 20 条」，避免长会话展开后在来回切换中
  // 一直带着大 DOM（用户口径：切走即重置）
  useEffect(() => {
    setExpandedCount(0)
    stickToBottom.current = true
    setShowBackToBottom(false)
    prevStreamingRef.current = false
  }, [sessionId])

  // 折叠窗口（仅「非活动会话」启用）：当前会话正在生成/有活跃流时不折叠——加载更多
  // 会被自动跟随打断，且流式本来就要跟随底部。其余会话默认只渲染最近 COLLAPSE_PAGE 条，
  // 上滑到顶再放一页（用户口径 2026-12-09：默认 20 条 + 渐进加载）
  const activeNow = currentStreaming || visibleActiveStreams({ activeStreams, dismissedStreams })
    .some((s) => s.sessionId === sessionId)
  const hiddenCount = activeNow
    ? 0
    : Math.max(0, messages.length - COLLAPSE_PAGE - expandedCount)
  const visibleMessages = hiddenCount > 0 ? messages.slice(hiddenCount) : messages

  /** 滚动监听（最新版持有于 handleScrollRef，供原生监听调用）：判定用户是否离底
   *  （程序化 scrollIntoView 也会触发，但距底≈0 不会误判离底）；
   *  触顶（≤48px）时再放一页较早消息 */
  const handleScroll = () => {
    // 滚动容器是 .chat-body（.message-list 的父元素，overflow-y:auto 在它身上）；
    // bottomRef 的父元素是 .message-list 自身——它不滚动，读它的 scrollTop 恒为 0/不触发
    const el = bottomRef.current?.parentElement?.parentElement
    if (!el) return
    const distance = el.scrollHeight - el.scrollTop - el.clientHeight
    // 回到底部附近 → 恢复跟随；离底超阈值 → 暂停（含程序滚动后用户的后续上滑）
    stickToBottom.current = distance <= 64
    setShowBackToBottom(!stickToBottom.current)
    if (el.scrollTop <= 48) loadEarlier(el)
  }

  /** 加载一页更早消息（滚动触顶与顶部哨兵共用）：节流防惯性滚动一帧内重复累加 */
  const loadEarlier = (el: HTMLElement) => {
    if (hiddenCount <= 0 || loadingRef.current) return
    loadingRef.current = true
    // 记录加载前的「内容高度 - 滚动位置」：加载后按差值补偿 scrollTop，避免新内容把视口顶飞
    loadAnchorRef.current = el.scrollHeight - el.scrollTop
    setExpandedCount((n) => n + COLLAPSE_PAGE)
  }

  // 原生监听需要拿到「最新一版」handleScroll（它闭包了 hiddenCount 等渲染期值）
  const handleScrollRef = useRef(handleScroll)
  handleScrollRef.current = handleScroll

  // 滚动监听接管：滚动容器是父级的 .chat-body（MessageList 拿不到它的 JSX onScroll），
  // 用原生监听挂到父元素上——否则滚动事件永远不触发（2026-12-09 实测：滑到顶不加载）
  useEffect(() => {
    const el = bottomRef.current?.parentElement?.parentElement
    if (!el) return
    el.addEventListener('scroll', handleScrollRef.current, { passive: true })
    return () => el.removeEventListener('scroll', handleScrollRef.current)
  }, [sessionId])

  /** 一键回到底部并恢复跟随 */
  const scrollToBottom = () => {
    stickToBottom.current = true
    setShowBackToBottom(false)
    bottomRef.current?.scrollIntoView({ behavior: 'smooth', block: 'end' })
  }

  useEffect(() => {
    const countChanged = messages.length !== lastCount.current
    lastCount.current = messages.length
    // 回合开始（本会话流式由无到有）：无条件瞬时跳回最底部并恢复跟随。
    // 长会话默认只渲染最近 20 条，发送瞬间 activeNow 翻真、更早消息全量展开，内容在
    // 视口上方暴增，视口会被「留在」半空；且此时若发起长距离 smooth 滚动，动画途中的
    // scroll 事件会把 stick 判成 false，流式跟随随之停摆——必须开局一次跳到位。
    const roundStarted = currentStreaming && !prevStreamingRef.current
    prevStreamingRef.current = currentStreaming
    if (roundStarted) {
      stickToBottom.current = true
      setShowBackToBottom(false)
      bottomRef.current?.scrollIntoView({ behavior: 'auto', block: 'end' })
    }
    // 新消息平滑滚动；流式期间任何更新都跟随底部——content 长度只是高度的近似，
    // 工具轨迹、usage 徽章、代码块闭合重排、图片加载都会在 content 不变时增高，漏滚就停在半路。
    // 用户已上滑（stickToBottom=false）时不强拽：思考过程想看多久看多久。
    if ((countChanged || currentStreaming) && stickToBottom.current) {
      bottomRef.current?.scrollIntoView({ behavior: countChanged ? 'smooth' : 'auto', block: 'end' })
    }
  }, [messages, currentStreaming])

  // 加载更早消息后补偿滚动位置：新内容插在上方会让视口「往下掉」，按加载前记录的
  // (scrollHeight - scrollTop) 差值补偿，用户的阅读位置保持不动
  useEffect(() => {
    const el = bottomRef.current?.parentElement?.parentElement
    if (!el || !loadAnchorRef.current) return
    const delta = el.scrollHeight - el.scrollTop - loadAnchorRef.current
    if (delta > 0) el.scrollTop += delta
    loadingRef.current = false
  }, [expandedCount])

  if (messages.length === 0) {
    return (
      <div className="message-list message-list--empty" onScroll={handleScroll}>
        <div className="empty-hint">
          <div className="empty-hint__logo"><Icon.Logo /></div>
          <h2>你好，我是 HiMate</h2>
          <p>我可以帮你聊天问答、分析文档、深度调研、生成图片/语音/PPT。</p>
          {/* 草稿态可选归属项目/无项目任务；已转正的会话不显示 */}
          <DraftOwnerPicker />
          {/* 提示词模板卡片网格（能力标签行已并入卡片，点击即用） */}
          <EmptyTemplateCards />
        </div>
      </div>
    )
  }

  return (
    <div className="message-list" onScroll={handleScroll}>
      {/* 上下文压缩进度横幅：压缩/失败/完成三态（顶栏小字看不见，消息流顶部必须可见） */}
      {bannerNotice && <CompactionBanner notice={bannerNotice} />}
      {/* 折叠提示：还有多少条更早消息未渲染（上滑到顶自动加载下一页） */}
      {hiddenCount > 0 && (
        <div className="message-list__earlier" role="status">
          上滑到顶部加载更早的 {Math.min(COLLAPSE_PAGE, hiddenCount)} 条（还有 {hiddenCount} 条未显示）
        </div>
      )}
      {visibleMessages.map((m, i) => (
        <MessageItem
          key={m.id}
          message={m}
          onRetry={
            m.role === 'assistant' && m.error
              // 只回溯到紧邻的纯文本用户消息：附件类（文件/图片）上传后 filePath 不在本地留存，无法原样重发
              ? (() => {
                  // 折叠后 i 是可见窗口内下标，回溯必须用全局下标
                  for (let j = messages.length - visibleMessages.length + i - 1; j >= 0; j--) {
                    const prev = messages[j]
                    if (prev.role === 'user') {
                      return !prev.fileName && !!prev.content?.trim()
                        ? () => requestRetry(sessionId, m.id)
                        : undefined
                    }
                  }
                  return undefined
                })()
              : undefined
          }
        />
      ))}
      <div ref={bottomRef} />
      {/* 回到底部浮标：用户上滑离底后出现（流式期间不被自动滚动强拽回去的出口） */}
      {showBackToBottom && (
        <button type="button" className="message-list__back-bottom" onClick={scrollToBottom} data-tip="回到底部（恢复自动跟随）">
          <Icon.Chevron />
        </button>
      )}
    </div>
  )
}
