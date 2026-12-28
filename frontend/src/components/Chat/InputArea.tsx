import { useEffect, useMemo, useRef, useState } from 'react'
import { useShallow } from 'zustand/react/shallow'
import { useChatStore, visibleActiveStreams, uid } from '../../stores/chatStore'
import { useUiStore } from '../../stores/uiStore'
import { useSSE } from '../../hooks/useSSE'
import { getClientId, interjectSession, uploadFile, fetchSkills, fetchSlashCommands, putConfig } from '../../api/client'
import type { SlashCommand } from '../../api/client'
import ModelPicker from '../ModelPicker/ModelPicker'
import ContextRing from './ContextRing'
import { QUICK_ACTIONS, Icon } from './Sidebar'
import { TemplatePickerButton } from './PromptTemplates'
import { useTemplates, usePromptTemplateStore } from '../../stores/promptTemplateStore'
import type { InterjectionTicket, SkillItem } from '../../types'
import './InputArea.scss';

/** 整理输入：去空行、行内连续空白折叠为单空格、去行首尾空白（全角空格一并折叠）。 */
function tidyInput(text: string): string {
  return text
    .split('\n')
    .map((line) => line.replace(/[ \t\u3000]+/g, ' ').trim())
    .filter((line) => line !== '')
    .join('\n')
    .trim()
}

/** 附件条目（上传完成后的服务端路径 + 类型） */
type UploadAttachment = { name: string; path: string; type: string }

/** 输入区域: 快捷动作行 + 输入框(上传 + 文本框 + 发送)。 */
export default function InputArea() {
  const [text, setText] = useState('')
  /** 多附件上限：总数 5 / 图片 4（多模态 token 与上游报错风险，计划 §5 决策点） */
  const MAX_ATTACHMENTS = 5
  const MAX_IMAGES = 4
  const [attachments, setAttachments] = useState<UploadAttachment[]>([])
  /** attachments 同步镜像：所有写入一律走 setAtts（直接 setAttachments 会与镜像脱钩）。
   *  state 批处理是异步的，上传限流若读闭包快照，一次选/贴/拖多个文件时每个调用都看到
   *  同一旧列表，可确定性击穿 MAX_ATTACHMENTS/MAX_IMAGES。 */
  const attachmentsRef = useRef<UploadAttachment[]>([])
  const setAtts = (value: UploadAttachment[] | ((prev: UploadAttachment[]) => UploadAttachment[])) => {
    const next = typeof value === 'function' ? value(attachmentsRef.current) : value
    attachmentsRef.current = next
    setAttachments(next)
  }
  const [dragOver, setDragOver] = useState(false)
  const [uploading, setUploading] = useState(false)
  const [uploadError, setUploadError] = useState<string | null>(null)
  const textareaRef = useRef<HTMLTextAreaElement>(null)
  const fileRef = useRef<HTMLInputElement>(null)

  /** 输入框自维护的撤销/重做栈（2026-12-25）。
   *  为什么需要：React 受控 textarea 每次 setText 都是「整段替换」，浏览器原生撤销栈随之
   *  作废——快捷提示词填入、/命令执行后清空、Tab 接受补全这些程序化写入之后，Ctrl+Z 就
   *  再也撤不回来（这是「Ctrl+Z 不灵」的根因）。这里自建历史覆盖全部写入路径。
   *  只记文本不记光标：用户认知里 Ctrl+Z 撤的是内容，不是光标位置。 */
  const undoStack = useRef<string[]>([])
  const redoStack = useRef<string[]>([])
  /** 最近一次写入的文本：区分「用户敲键」与「程序化赋值」，避免重复入栈 */
  const lastTextRef = useRef('')
  /** 历史深度上限：100 步足够日常，也防长会话里无限增长 */
  const UNDO_LIMIT = 100

  /** 打字停顿定时器与「本段打字起点」：见 typeText / flushTyping */
  const typingIdleTimer = useRef<number | undefined>(undefined)
  const typingBaseRef = useRef<string | null>(null)

  /** 撤销/重做后把光标放到文末（等 React 把新值刷进 DOM 再设，否则被下次渲染覆盖）。
   *  不还原精确光标位置：历史里只存文本，猜位置反而更扰人。 */
  const restoreCaret = (value: string) => {
    requestAnimationFrame(() => {
      const el = textareaRef.current
      if (!el || el.value !== value) return
      const end = value.length
      el.setSelectionRange(end, end)
    })
  }

  /** 把挂起的打字段落立即落成一步历史（程序化写入/卸载前调用） */
  const flushTyping = () => {
    if (typingIdleTimer.current !== undefined) {
      window.clearTimeout(typingIdleTimer.current)
      typingIdleTimer.current = undefined
    }
    const base = typingBaseRef.current
    typingBaseRef.current = null
    if (base !== null && base !== lastTextRef.current) {
      undoStack.current.push(base)
      if (undoStack.current.length > UNDO_LIMIT) undoStack.current.shift()
      redoStack.current = []
    }
  }

  /** 统一的文本写入入口：入撤销栈 → 更新 state。所有程序化写入都走它 */
  const commitText = (next: string) => {
    // 程序化写入前先把「正在打字」的那段历史落定，避免两套记录互相覆盖
    flushTyping()
    const cur = textareaRef.current?.value ?? lastTextRef.current
    // 内容没变不记（避免 setState 同值产生空撤销步）
    if (next !== cur) {
      undoStack.current.push(cur)
      if (undoStack.current.length > UNDO_LIMIT) undoStack.current.shift()
      // 新编辑作废重做链（标准编辑器语义）
      redoStack.current = []
    }
    lastTextRef.current = next
    setText(next)
  }


  /** 撤销：回到上一个文本快照。栈空返回 false，让浏览器原生撤销接手 */
  const undoText = (): boolean => {
    const prev = undoStack.current.pop()
    if (prev === undefined) return false
    redoStack.current.push(text)
    lastTextRef.current = prev
    setText(prev)
    restoreCaret(prev)
    return true
  }

  /** 重做：撤销的反向操作 */
  const redoText = (): boolean => {
    const next = redoStack.current.pop()
    if (next === undefined) return false
    undoStack.current.push(text)
    lastTextRef.current = next
    setText(next)
    restoreCaret(next)
    return true
  }

  /** 用户手动输入：按「停顿」合并成一步历史（每键一步会让 Ctrl+Z 变成逐字撤销，很难用）。
   *  打字期间只更新 state，并挂 600ms 定时器，在停顿点调用 flushTyping 把「打字前的文本」
   *  压入撤销栈；commitText 的程序化写入会先 flush，两套记录不会打架。 */
  const typeText = (next: string) => {
    // 记录本段打字的起点（一段连续输入只记一次）
    if (typingBaseRef.current === null) typingBaseRef.current = text
    lastTextRef.current = next
    setText(next)
    if (typingIdleTimer.current !== undefined) window.clearTimeout(typingIdleTimer.current)
    typingIdleTimer.current = window.setTimeout(flushTyping, 600)
  }
  // 卸载时清掉挂起的定时器
  useEffect(() => () => {
    if (typingIdleTimer.current !== undefined) window.clearTimeout(typingIdleTimer.current)
  }, [])

  // 逐字段 selector（rerender-derived-state）：InputArea 原全量订阅 useChatStore()，
  // 流式期间 messages 每帧 delta 都会重渲染整个输入区（含 ModelPicker/技能抽屉树）。
  // actions（引用稳定）shallow 合并一条；data 字段各自订阅。
  const isProcessing = useChatStore((s) => s.isProcessing)
  const sessionId = useChatStore((s) => s.sessionId)
  const activeStreams = useChatStore((s) => s.activeStreams)
  const dismissedStreams = useChatStore((s) => s.dismissedStreams)
  const busySessions = useChatStore((s) => s.busySessions)
  const queuedCount = useChatStore((s) => s.pendingOutbox[s.sessionId]?.length ?? 0)
  const sessionModels = useChatStore((s) => s.sessionModels)
  const sessionEfforts = useChatStore((s) => s.sessionEfforts)
  const sessionChatModes = useChatStore((s) => s.sessionChatModes)
  const sessionSkills = useChatStore((s) => s.sessionSkills)
  const pendingRetry = useChatStore((s) => s.pendingRetry)
  const sessionConfirms = useChatStore((s) => s.sessionConfirms)
  // 当前会话归属项目（草稿态读 draft、真实会话读 sessions 元数据；与 Sidebar 同款口径）
  const draft = useChatStore((s) => s.draft)
  const sessions = useChatStore((s) => s.sessions)
  const projects = useChatStore((s) => s.projects)
  // 用户消息子集（补全池消费）：useShallow 逐元素比较，assistant 气泡逐 token delta 只换
  // 数组引用、元素不变 → 不重渲染；用户消息增删/更新才触发（rerender-derived-state）
  const userMessages = useChatStore(useShallow((s) => s.messages.filter((m) => m.role === 'user')))
  const { addMessage, touchSession, clearPendingRetry, updateMessage, setSessionSkills, setSessionEffort, setSessionChatMode } = useChatStore(
    useShallow((s) => ({
      addMessage: s.addMessage, touchSession: s.touchSession,
      clearPendingRetry: s.clearPendingRetry, updateMessage: s.updateMessage,
      setSessionSkills: s.setSessionSkills, setSessionEffort: s.setSessionEffort,
      setSessionChatMode: s.setSessionChatMode,
    })),
  )
  const { streamChat, watchSession, abort, enqueueQueued } = useSSE()
  // 当前会话是否在生成（切到别的会话时输入区不应被后台会话锁住）
  const currentBusy = isProcessing && !!busySessions[sessionId]
  // 身份判定（PLAN-UNIFIED-RUNTIME-STATE R6.3）：登记表活跃流带 ownerId——非 owner 即观看端
  // （另一窗口/浏览器生成中）。busy 且非观看端 = 本端就是发起端（owner），发送走插话。
  // 本端刚发起时 activeStreams 3s 轮询尚未返回，busySessions 已置位 → 该窗口按 owner 处理。
  // closing 条目仍参与身份判定（2026-12-23 修复）：收尾期 done 已发、登记表未出表，
  // 另一端的流在这一窗口里仍是「别人的流」——观看提示必须继续显示，只是 owner 端
  // 不再按插话语义处理（收尾期插话送不到模型，后端返 CLOSING 入箱）
  const activeStream = visibleActiveStreams({ activeStreams, dismissedStreams })
    .find((s) => s.sessionId === sessionId)
  const isViewer = !!activeStream?.ownerId && activeStream.ownerId !== getClientId()
  const ownerBusy = currentBusy || (!isViewer && !!activeStream && !activeStream.closing)
  // 有待确认操作时锁输入（coworker ask-user 同款：先拍板再继续，拒绝/允许即解锁）
  const confirmPending = (sessionConfirms[sessionId]?.length ?? 0) > 0
  // 会话级模型/强度选择：切换只影响当前会话
  const currentModelId = sessionModels[sessionId] || ''
  // 未显式选择时新会话默认「默认强度」（存 ''，走后端全局默认/上游默认）
  const currentEffort = sessionEfforts[sessionId] ?? ''
  // 会话级对话模式（ask=只答不干 / plan=只出计划 / craft=自由执行）
  const currentChatMode = sessionChatModes[sessionId] || 'craft'

  // ==================== 技能选择器：用户主动指定本轮使用的技能 ====================
  // 按会话存（sessionSkills[sessionId]）：InputArea 常驻不 re-key，用组件本地 state 会跨会话串
  const selectedSkills = sessionSkills[sessionId] ?? []
  const setSelectedSkills = (updater: string[] | ((prev: string[]) => string[])) => {
    const prev = sessionSkills[sessionId] ?? []
    setSessionSkills(sessionId, typeof updater === 'function' ? updater(prev) : updater)
  }
  const [skillMenuOpen, setSkillMenuOpen] = useState(false)
  // 已选技能折叠堆叠 → 点击向上展开清单（就地管理、就地移除）
  const [skillChipsOpen, setSkillChipsOpen] = useState(false)
  const skillChipsRef = useRef<HTMLDivElement>(null)
  const [skillList, setSkillList] = useState<SkillItem[] | null>(null)
  const [skillQuery, setSkillQuery] = useState('')
  const skillPickerRef = useRef<HTMLDivElement>(null)
  // 只列已启用技能（禁用的技能服务端不会注入，选了也无效）；再按名称/描述过滤搜索词
  const enabledSkills = (skillList ?? []).filter((s) => s.enabled)
  const q = skillQuery.trim().toLowerCase()
  const visibleSkills = q
    ? enabledSkills.filter(
        (s) => s.name.toLowerCase().includes(q) || (s.description ?? '').toLowerCase().includes(q),
      )
    : enabledSkills

  const toggleSkillMenu = async () => {
    const next = !skillMenuOpen
    setSkillMenuOpen(next)
    if (next) setSkillQuery('')
    if (next && skillList == null) {
      const res = await fetchSkills()
      setSkillList(res?.skills ?? [])
    }
  }

  const toggleSkill = (name: string) => {
    setSelectedSkills((prev) =>
      prev.includes(name) ? prev.filter((s) => s !== name) : [...prev, name],
    )
  }

  // 点击弹层外部关闭
  useEffect(() => {
    if (!skillMenuOpen) return
    const onDoc = (e: MouseEvent) => {
      if (skillPickerRef.current && !skillPickerRef.current.contains(e.target as Node)) {
        setSkillMenuOpen(false)
      }
    }
    document.addEventListener('mousedown', onDoc)
    return () => document.removeEventListener('mousedown', onDoc)
  }, [skillMenuOpen])

  // 已选技能面板：点击外部 / Esc 收起
  useEffect(() => {
    if (!skillChipsOpen) return
    const onDoc = (e: MouseEvent) => {
      if (skillChipsRef.current && !skillChipsRef.current.contains(e.target as Node)) {
        setSkillChipsOpen(false)
      }
    }
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setSkillChipsOpen(false)
    }
    document.addEventListener('mousedown', onDoc)
    document.addEventListener('keydown', onKey)
    return () => {
      document.removeEventListener('mousedown', onDoc)
      document.removeEventListener('keydown', onKey)
    }
  }, [skillChipsOpen])

  // 技能被移空时面板没有内容可展开，自动收起（否则留一格空面板）
  useEffect(() => {
    if (selectedSkills.length === 0) setSkillChipsOpen(false)
  }, [selectedSkills.length])

  // 错误气泡「重试」：清除该气泡错误提示并挂「已重试」标记（推理/工具过程保留），按其上一条
  // 纯文本用户消息原样重发，新回复落到新气泡（streamChat 每次新建 assistantId）
  // （InputArea 是 streamChat 的唯一持有方，重试经 store 信号中转到这里执行）
  useEffect(() => {
    if (!pendingRetry || pendingRetry.sessionId !== sessionId) return
    const { messageId } = pendingRetry
    clearPendingRetry()
    // 全量消息快照走 getState()（rerender-defer-reads）：只在重试信号触发时读一次，
    // 不订阅——流式期间每帧 messages 变化不该让本 effect 重跑。从错误气泡往前回溯
    // 紧邻的纯文本用户消息
    const all = useChatStore.getState().messages
    const idx = all.findIndex((m) => m.id === messageId)
    let userText: string | undefined
    let userSkills: string[] | undefined
    let userId: string | undefined
    for (let i = idx - 1; idx >= 0 && i >= 0; i--) {
      if (all[i].role === 'user') {
        userText = all[i].content?.trim() || undefined
        // 原消息指定的技能随重试保留（悄悄丢掉技能卡等于改写了用户意图）
        const skillsArr = all[i].skills
        userSkills = skillsArr?.length ? [...skillsArr] : undefined
        userId = all[i].id
        break
      }
    }
    if (!userText) return
    // 清错保留：去掉错误提示块（含重试按钮），气泡挂「已重试」标记，过程原样保留
    updateMessage(messageId, { error: undefined, errorCode: undefined, errorDetail: undefined, retried: true }, sessionId)
    void streamChat({
      message: userText,
      sessionId,
      skills: userSkills,
      // 重试撞锁入箱（PLAN-SESSION-BUSY-QUEUE 2.1b）：复用原 user 气泡 id 挂「排队中」
      // 徽章——缺 id 会在箱内消息旁补一条重复内容的排队气泡；后端对该字段纯透传
      clientUserMessageId: userId,
      modelId: currentModelId || undefined,
      reasoningEffort: currentEffort || undefined,
      // craft 必须显式发送：后端会话粘滞值可能残留 plan/ask（上一轮收紧），craft 不带
      // 则 applyChatMode 空转、粘滞永不清除，工具门继续拦（模式切换失效 bug）
      chatMode: currentChatMode,
    })
  }, [pendingRetry, sessionId, clearPendingRetry, updateMessage, streamChat, currentModelId, currentEffort, currentChatMode])

  // 跨浏览器自动接入：当前会话正在其他窗口/浏览器流式输出时，自动接入实时观看。
  // 以 startedAt 去重（同一轮只接入一次；流结束后清除，下一轮可再次接入）。
  // 用户已叫停的会话不再自动接入——停止后 3 秒轮询会把后端余热旧流重新接回来，
  // 表现为「点了停止还在往外蹦字」；新起的流 startedAt 晚于叫停时刻，不受影响。
  // 只看本会话是否在跑（2026-12-23 修复）：isProcessing 是「任意会话有 busySessions」的
  // 全局布尔——别的会话（含后台会话）在生成时曾把本会话的 auto-join 一并拦掉，
  // 两窗口各跑一条流时观看端不接入、画面分叉。closing 条目不接入：done 已发，
  // join 拿到的 hub 已收尾，只回 done 不重放内容
  const watchedRef = useRef<Map<string, number>>(new Map())
  useEffect(() => {
    if (busySessions[sessionId]) return
    const target = visibleActiveStreams({ activeStreams, dismissedStreams })
      .find((s) => s.sessionId === sessionId && !s.closing)
    if (!target) {
      watchedRef.current.delete(sessionId)
      return
    }
    const dismissedAt = dismissedStreams[sessionId]
    if (dismissedAt !== undefined && dismissedAt >= target.startedAt) return
    // 仅当本窗口未在该会话上跑流/观看时才自动接入
    if (watchedRef.current.get(sessionId) === target.startedAt) return
    watchedRef.current.set(sessionId, target.startedAt)
    void watchSession(sessionId)
  }, [activeStreams, dismissedStreams, sessionId, busySessions, watchSession])

  // 输入框随内容自动长高（上限 160px，超出滚动），清空后回落。
  // 动画时序：height:auto 量取 scrollHeight 的那次同步重算会让「auto」成为过渡起点
  // （auto 不可插值，动画被吞），所以量完先恢复旧像素值并强制重算，再落新值——
  // 旧 px → 新 px 之间才有合法的高度过渡；等高时不做无意义的过渡
  useEffect(() => {
    const el = textareaRef.current
    if (!el) return
    const old = `${el.getBoundingClientRect().height}px`
    el.style.height = 'auto'
    const next = `${Math.min(el.scrollHeight, 160)}px`
    if (next === old) {
      el.style.height = next
      return
    }
    el.style.height = old
    void el.offsetHeight
    el.style.height = next
  }, [text])

  // 监听 quick-prompt 事件（场景中心卡片等外部入口）：填入输入框并聚焦
  useEffect(() => {
    const handler = (e: Event) => {
      const prompt = (e as CustomEvent<string>).detail
      commitText(prompt)
      textareaRef.current?.focus()
    }
    window.addEventListener('quick-prompt', handler)
    return () => window.removeEventListener('quick-prompt', handler)
  }, [])

  // 「从此处编辑」（消息气泡动作，经 uiStore 中转）：把该条文本回填输入框并聚焦。
  // 输入框已有草稿时追加（换行拼接），不覆盖用户正在输入的内容
  const composerEdit = useUiStore((s) => s.composerEdit)
  useEffect(() => {
    if (!composerEdit) return
    // replace 模式（快捷提示词推荐）：直接替换现有内容；否则追加（「从此处编辑」旧行为）
    // 读 textarea 当前值而非函数式更新：commitText 需要真值才能记历史
    const cur = textareaRef.current?.value ?? ''
    commitText(composerEdit.replace ? composerEdit.text : cur.trim() ? `${cur}\n${composerEdit.text}` : composerEdit.text)
    useUiStore.getState().clearComposerEdit()
    textareaRef.current?.focus()
  }, [composerEdit])

  // ==================== 斜杠命令菜单（后端目录下发，动作本地分发） ====================
  const [slashItems, setSlashItems] = useState<SlashCommand[] | null>(null)
  const [slashOpen, setSlashOpen] = useState(false)
  // 整段输入形如 /xxx 时进入联想：实时按前缀过滤
  const slashQuery = /^\/\S*$/.test(text) ? text : ''
  useEffect(() => {
    if (!slashQuery) {
      setSlashOpen(false)
      return
    }
    let cancelled = false
    void (async () => {
      try {
        const items = await fetchSlashCommands(slashQuery)
        if (!cancelled) {
          setSlashItems(items)
          setSlashOpen(items.length > 0)
        }
      } catch {
        if (!cancelled) setSlashOpen(false)
      }
    })()
    return () => { cancelled = true }
  }, [slashQuery])

  /** 执行一条斜杠命令的客户端动作（新命令只需后端目录加条目 + 这里加一个 case）。 */  const runSlashCommand = (c: SlashCommand) => {
    commitText('')
    setSlashOpen(false)
    textareaRef.current?.focus()
    switch (c.clientAction) {
      case 'NEW_CHAT':
        void useChatStore.getState().newSession()
        break
      case 'CANCEL_STREAM':
        abort()
        break
      case 'SET_CHAT_MODE':
        if (c.arg) {
          setSessionChatMode(sessionId, c.arg)
          // 服务端粘滞值同步写回（craft 也落库，保证切回时有显式记录）
          void putConfig(`chat.mode.${sessionId}`, c.arg)
        }
        break
      case 'OPEN_TEMPLATES':
        usePromptTemplateStore.getState().openPicker()
        break
      case 'OPEN_SCENES':
        window.location.hash = '#/scenes'
        break
      case 'OPEN_SETTINGS':
        window.dispatchEvent(new Event('open-settings'))
        break
      default:
        break
    }
  }

  // ==================== 行内补全（幽灵文字 + Tab 接受） ====================

  const [ghost, setGhost] = useState('') // 建议补全的尾部文字；空串=无建议
  const [caretAtEnd, setCaretAtEnd] = useState(true)
  const ghostRef = useRef<HTMLDivElement>(null)
  const dismissedRef = useRef(false) // Esc 后不再提示同一条建议，文字变化即重置
  const templates = useTemplates()

  // 补全池：本会话历史用户消息（越新越靠前）→ 快捷动作 → 提示词模板
  const suggestPool = useMemo(() => {
    const history = userMessages
      .filter((m) => m.content?.trim())
      .map((m) => m.content as string)
      .reverse()
    return [...history, ...QUICK_ACTIONS.map((a) => a.prompt), ...templates.map((t) => t.prompt)]
  }, [userMessages, templates])

  useEffect(() => {
    dismissedRef.current = false
  }, [text])

  useEffect(() => {
    const el = textareaRef.current
    if (!caretAtEnd || dismissedRef.current || !text.trim() || !el || el.scrollHeight > 170) {
      // 超过增高封顶后不提示：滚动条出现会让幽灵文字与正文换行错位
      setGhost('')
      return
    }
    const found = suggestPool.find(
      (p) => p !== text && p.length > text.length && p.startsWith(text) && p.length - text.length <= 160,
    )
    setGhost(found ? found.slice(text.length) : '')
  }, [text, caretAtEnd, suggestPool])

  const syncCaretAtEnd = () => {
    const el = textareaRef.current
    if (!el) return
    setCaretAtEnd(el.selectionStart === el.value.length && el.selectionEnd === el.selectionStart)
  }

  const acceptGhost = () => {
    if (!ghost) return
    commitText(text + ghost)
    setGhost('')
    textareaRef.current?.focus()
  }

  const send = async (override?: string, opts?: { autoResumeSegment?: number; resumeTurnId?: string; autoResumeTurnId?: string; chatModeOverride?: string }) => {
    const message = (override ?? text).trim()
    if (!message && !attachments.length) return

    // 自动续跑段（BUDGET_EXHAUSTED 通道）：标记段号，不重置计数；手动发送重置计数
    const isAutoResume = opts?.autoResumeSegment != null
    if (!isAutoResume) {
      useChatStore.getState().resetAutoResume(sessionId)
    }

    // 生成中发送 = 插话（不打断）：注入活跃流，模型从下一轮看到；气泡带「已插话」标记。
    // 服务端无活跃流（刚收尾/收尾期条目带 closing 标记）→ 落到下方普通发送（等价排队语义）；
    // 其余失败（网络抖动/请求错误）→ 原地提示并终止，绝不静默落进打断重发路径
    // （旧口径会把"以为插上了话"的用户变成打断正在跑的任务）。
    // 插话仅支持纯文本（附件会丢上下文），带附件时仍走打断重发（steer）。
    // ownerBusy 含「本窗口发起/本端是 owner 的登记表活跃流」（R6.3）：刷新后 busySessions
    // 丢失时仍按 owner 处理；观看端（isViewer）不走插话——后端会拒 NOT_OWNER，落到发件箱排队
    if (ownerBusy && !attachments.length) {
      const res = await interjectSession(sessionId, message)
      if (res.ok) {
        const msgId = uid()
        // 幂等（票据制）：interjected 广播（含本窗口回环）可能已上过同票据插话气泡——
        // 本地已有该票据或同文本（旧后端无票据）则不再加
        const local = useChatStore.getState().messages
        const dup = res.id
          ? local.some((m) => m.interjected && m.interjectionId === res.id)
          : local.some((m) => m.interjected && m.content === message)
        if (!dup) {
          addMessage({ id: msgId, role: 'user', content: message, type: 'text',
            interjected: true, interjectedRound: res.round, interjectionId: res.id })
          useChatStore.getState().markInterjected(sessionId, msgId, res.round, res.id)
        }
        touchSession(message)
        commitText('')
        return
      }
      if (res.error === 'NO_ACTIVE_STREAM' || res.error === 'CLOSING') {
        // 收尾期/无活跃流（PLAN-STOP-INTERJECT-QUEUE-UX A2/B2）：不落回普通发送撞锁
        // （那会走「删占位气泡再补一条」的闪屏路径），直接入箱带原用户气泡 id，
        // 徽章就地变化
        const queuedMsgId = uid()
        addMessage({ id: queuedMsgId, role: 'user', content: message, type: 'text', queued: true })
        enqueueQueued(sessionId, { message, sessionId, clientUserMessageId: queuedMsgId })
        touchSession(message)
        commitText('')
        return
      }
      setSteerNotice('插话发送失败（' + (res.error ?? '请求错误') + '），消息未发出；请重试或等当前回复结束后再发送。')
      return
    }

    // 用户消息 id 随请求上报：观看端复用同一 id，多窗口合并去重
    const userMsgId = uid()
    const images = attachments.filter((a) => a.type === 'image')
    const docs = attachments.filter((a) => a.type !== 'image')
    // 多附件消息模型：files 数组（image 缩略图 + doc 文件卡片）；单附件同时写旧字段保证观看端旧版兼容
    const msgFiles = attachments.map((a) => ({
      name: a.name,
      path: a.path,
      url: a.type === 'image' ? `/files/${a.path}` : undefined,
      kind: (a.type === 'image' ? 'image' : 'doc') as 'image' | 'doc',
    }))
    const skills = selectedSkills.length ? [...selectedSkills] : undefined
    const firstImage = images[0]
    const firstDoc = docs[0]
    addMessage({
      id: userMsgId,
      role: 'user',
      content: message,
      skills,
      autoResumeSegment: opts?.autoResumeSegment,
      // 旧字段（单附件兼容）：取首个图片或首个文档
      fileName: (firstDoc ?? firstImage)?.name,
      filePath: (firstDoc ?? firstImage)?.path,
      fileUrl: firstImage ? `/files/${firstImage.path}` : undefined,
      type: attachments.length ? (images.length ? 'image' : 'file') : 'text',
      files: attachments.length ? msgFiles : undefined,
    })
    // 空消息+附件场景标题用文件名（原实现把标题设为空串）
    const titleFallback = images.length && docs.length
      ? `图文分析（${images.length}图/${docs.length}文档）`
      : firstDoc?.name || (images.length ? (images.length > 1 ? `图片理解（${images.length}张）` : '图片理解') : '文档分析')
    touchSession(message || titleFallback)

    commitText('')
    const reqAttachments = attachments
    setAtts([])

    // 默认文案按附件构成生成（多图/图文混发/多文档各有默认问题）
    const defaultPrompt = images.length && docs.length
      ? `请结合这 ${images.length} 张图片与 ${docs.length} 份文档回答我的问题`
      : images.length > 1 ? `请描述这 ${images.length} 张图片的内容`
      : images.length ? '请描述这张图片的内容'
      : docs.length > 1 ? '请综合分析这几份文档' : '请分析这份文档'
    // 空文案兜底要在清空 attachments 前算好（docs/images 引用旧数组，不受影响）
    await streamChat({
      message: message || defaultPrompt,
      sessionId,
      // 单附件时同时写旧字段：升级窗口期对旧后端仍可用
      filePath: reqAttachments.length === 1 ? reqAttachments[0].path : undefined,
      fileType: reqAttachments.length === 1 ? reqAttachments[0].type : undefined,
      attachments: reqAttachments.length ? reqAttachments : undefined,
      clientUserMessageId: userMsgId,
      modelId: currentModelId || undefined,
      reasoningEffort: currentEffort || undefined,
      skills,
      autoResumeSegment: opts?.autoResumeSegment,
      resumeTurnId: opts?.resumeTurnId,
      autoResumeTurnId: opts?.autoResumeTurnId,
      // craft 必须显式发送：后端会话粘滞值可能残留 plan/ask（上一轮收紧），craft 不带
      // 则 applyChatMode 空转、粘滞永不清除，工具门继续拦（模式切换失效 bug）
      // chatModeOverride：plan-exec 自动执行链路用——切模式 store 写入与闭包重建存在时序窗，
      // 闭包里的 currentChatMode 仍可能是 'plan'，显式传 'craft' 才能真正解锁工具门
      chatMode: opts?.chatModeOverride ?? currentChatMode,
    })
  }

  // 全局快捷键「停止生成」（Ctrl+.）经事件中转到这里：abort 由本组件持有（useSSE 在此实例化），
  // 全局层拿不到，只能发事件让持有方便于执行
  useEffect(() => {
    const onStop = () => abort()
    window.addEventListener('himate:stop-stream', onStop)
    return () => window.removeEventListener('himate:stop-stream', onStop)
  }, [abort])

  /** 发送语义：空闲=新回复；生成中且有输入=插话（不打断，send 内部分流）；
   *  观看端生成中=入发件箱排队（streamChat 内分流），空输入=停止（全员刹车）。 */
  const handleSendClick = () => {
    if ((ownerBusy || isViewer) && !text.trim() && !attachments.length) {
      abort()
      return
    }
    send()
  }

  // 监听 quick-send 事件（提示词模板「直接发送」/预算耗尽的「继续」按钮）：填入并立即发出；生成中忽略。
  // send/currentBusy 每渲染重建，经 ref 中转让监听只注册一次
  const sendRef = useRef(send)
  sendRef.current = send
  const streamChatRef = useRef(streamChat)
  streamChatRef.current = streamChat
  const enqueueQueuedRef = useRef(enqueueQueued)
  enqueueQueuedRef.current = enqueueQueued
  const currentBusyRef = useRef(currentBusy)
  currentBusyRef.current = currentBusy
  useEffect(() => {
    const handler = (e: Event) => {
      const prompt = (e as CustomEvent<string>).detail
      commitText(prompt)
      textareaRef.current?.focus()
      // busy 降级：只填输入框不发送，发送权留给用户——按发送即走正常发送路径，
      // busy 时自动转插话（send 内置语义）。裸「继续」类消息不宜自动入队/插话：
      // 有打进无关回合的风险（时间线图事故：裸「继续」致任务目标漂移）
      if (currentBusyRef.current) return
      void sendRef.current(prompt)
    }
    const autoResumeHandler = (e: Event) => {
      // 自动续跑（PLAN-LONG-TASK + PLAN-CONTEXT-ANCHOR L4）：带段号标记与目标简报，
      // 与手动发送区分展示。resumeGoal 来自 BUDGET_EXHAUSTED 载荷——续跑消息直接带上
      // 原始目标（进 ChatMemory，模型立刻看得见），不再发裸「继续」让模型从海量
      // 工具输出里自己猜任务（时间线图事故：裸「继续」→ turn2 把绘图目标漂移成文档摘要）
      const { seg, goal, sid, errAt, turnId, message: resumeMessage } = (e as CustomEvent<{ seg: number; goal?: string; sid?: string; errAt?: number; turnId?: string; message?: string }>).detail
      // 完成闸门（TODOS_PENDING）的续跑文案由服务端拼好带未完成项明细；其余按 goal 拼
      const message = resumeMessage ?? (goal ? `继续当前任务：${goal}` : '继续')
      // 停止校验：errAt 之后点过停止 → 定时器触发的续跑作废（点了停止还被重新拉起的根因）；
      // 手动重试（quick-send）不带 errAt，不受影响。dismissedStreams[_sid] 是停止时刻毫秒戳
      if (errAt != null) {
        const stoppedAt = useChatStore.getState().dismissedStreams[sid ?? useChatStore.getState().sessionId]
        if (stoppedAt != null && stoppedAt >= errAt) {
          return
        }
      }
      // 评审 A2：预算耗尽的会话不是当前浏览的会话（长任务用户切走了）——绕过面向当前
      // 会话的 send()，用户气泡与请求都路由回原会话
      if (sid && sid !== useChatStore.getState().sessionId) {
        useChatStore.getState().addMessage({ id: uid(), role: 'user', content: message, type: 'text' }, sid)
        void streamChatRef.current({ message, autoResumeSegment: seg, autoResumeTurnId: turnId, sessionId: sid }, sid)
        return
      }
      void sendRef.current(message, { autoResumeSegment: seg, autoResumeTurnId: turnId })
    }
    const resumeTurnHandler = (e: Event) => {
      // 断点续跑（中断横幅「从断点继续」）：透传回合 id，后端校验后按存档家族直派
      // 原链路（research 不降级）、绕过意图重分类；消息文案由横幅按任务链目标拼好
      const { turnId, message } = (e as CustomEvent<{ turnId: string; message: string }>).detail
      if (!turnId || !message) return
      void sendRef.current(message, { resumeTurnId: turnId })
    }
    const undeliveredHandler = (e: Event) => {
      // 插话补发（未送达通道）：最终作答轮注入的插话模型从未看到（后端
      // interjection_undelivered 事件确认），气泡已标「未送达」，这里转正式消息重发。
      // 逐条串行 await——上一条流结束后再发下一条，避免中途 busy 又落回插话路径。
      // 票据制：载荷 {items:[{id,text}]}，摘气泡按 id（同文本多条只摘该条）
      const { sessionId: sid, items } = (e as CustomEvent<{ sessionId: string; items: InterjectionTicket[] }>).detail
      if (sid !== sessionId || !items?.length) return
      void (async () => {
        for (const it of items) {
          // 重发前摘原插话气泡：重发走正式消息（新 id），原插话气泡不删会残留成
          // 「插话 + 正式消息」同文本双份并落盘，刷新后仍在（插话重复显示修复配套）
          useChatStore.getState().dropInterjected(sid, it.text, it.id)
          if (currentBusyRef.current) {
            // busy 时不再跳过：入发件箱排队（对齐 hermes 的 FIFO），流收尾后自动出箱发出
            enqueueQueuedRef.current(sid, { message: it.text, sessionId: sid })
            continue
          }
          await sendRef.current(it.text)
        }
      })()
    }
    const planExecHandler = (e: Event) => {
      // plan 执行卡「执行计划」（PLAN-MODE-EXEC）：模式已由 PlanExecPanel 先写 store（本地选择
      // + putConfig 粘滞写回），这里直接发起执行。显式 chatModeOverride='craft' 绕过闭包时序窗
      // （闭包里 currentChatMode 可能仍是 'plan'，见 send 内注释）；sessionId 读 store 最新值，
      // 本注册块依赖为空数组、闭包变量停在首渲染，不可直接比 sessionId。
      const sid = (e as CustomEvent<{ sessionId: string }>).detail.sessionId
      if (sid !== useChatStore.getState().sessionId) return
      if (currentBusyRef.current) {
        // busy：入发件箱排队（FIFO），流收尾后自动出箱发出。chatMode 带上——出箱时
        // send 闭包里的 currentChatMode 可能仍是 'plan'（闭包时序窗），覆写 'craft'
        // 才能真正解锁工具门
        enqueueQueuedRef.current(sid, {
          message: '请按照上一份计划开始执行（已切换到自由执行模式）。',
          sessionId: sid,
          chatMode: 'craft',
        })
        return
      }
      void sendRef.current('请按照上一份计划开始执行（已切换到自由执行模式）。', { chatModeOverride: 'craft' })
    }
    window.addEventListener('quick-send', handler)
    window.addEventListener('auto-resume', autoResumeHandler)
    window.addEventListener('resume-turn', resumeTurnHandler)
    window.addEventListener('interjection-undelivered', undeliveredHandler)
    window.addEventListener('plan-exec', planExecHandler)
    return () => {
      window.removeEventListener('quick-send', handler)
      window.removeEventListener('auto-resume', autoResumeHandler)
      window.removeEventListener('resume-turn', resumeTurnHandler)
      window.removeEventListener('interjection-undelivered', undeliveredHandler)
      window.removeEventListener('plan-exec', planExecHandler)
    }
  }, [])

  // 插话失败的原地提示（几秒后自动消失；不打断当前任务）
  const [steerNotice, setSteerNotice] = useState<string | null>(null)
  useEffect(() => {
    if (!steerNotice) return
    const t = setTimeout(() => setSteerNotice(null), 6000)
    return () => clearTimeout(t)
  }, [steerNotice])

  const handleKeyDown = (e: React.KeyboardEvent<HTMLTextAreaElement>) => {
    // IME 组合期不抢键：Tab/Esc 让输入法自己处理
    if (e.nativeEvent.isComposing) return
    // 撤销 / 重做（Ctrl+Z / Ctrl+Shift+Z / Ctrl+Y）：走自维护历史——
    // 原生撤销会被本组件的 setText 整段替换清空，栈空时才退给浏览器原生行为
    const mod = e.ctrlKey || e.metaKey
    if (mod && !e.altKey) {
      const k = e.key.toLowerCase()
      if (k === 'z' && !e.shiftKey) {
        if (undoText()) {
          e.preventDefault()
          return
        }
      } else if ((k === 'z' && e.shiftKey) || k === 'y') {
        if (redoText()) {
          e.preventDefault()
          return
        }
      }
    }
    // Ctrl+U 清空输入框（可撤销——清空本身也是一步历史）
    if (mod && !e.altKey && !e.shiftKey && e.key.toLowerCase() === 'u') {
      if (text) {
        e.preventDefault()
        commitText('')
        return
      }
    }
    // Ctrl+Enter 也是发送：笔记本/小键盘习惯，与 Enter 行为一致（生成中则分流为插话）
    if (mod && e.key === 'Enter') {
      e.preventDefault()
      send()
      return
    }
    if (e.key === 'Tab' && ghost) {
      e.preventDefault()
      acceptGhost()
      return
    }
    if (e.key === 'Escape' && ghost) {
      e.preventDefault()
      dismissedRef.current = true
      setGhost('')
      return
    }
    if (e.key === 'Escape' && slashOpen) {
      e.preventDefault()
      setSlashOpen(false)
      return
    }
    if (e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault()
      if (slashOpen && slashItems && slashItems.length > 0) {
        runSlashCommand(slashItems[0])
        return
      }
      send()
    }
  }

  /** 上  /** 上传一个 File 并加入附件列表（按钮/粘贴/拖拽三入口共用）；超限报错不覆盖提示条。
   *  限流判定读 attachmentsRef 同步镜像而非 state 闭包快照（否则一次多选可击穿上限）。
   *  上传等待期列表可能被其他入口填满，落库前基于最新镜像再判一次（此刻文件已上传，
   *  被拒的会留在服务端成孤儿文件，无害）。 */
  const uploadOne = async (file: File) => {
    const isImg = /\.(png|jpe?g|webp|gif)$/i.test(file.name) || file.type.startsWith('image/')
    const overflowError = (list: UploadAttachment[]) =>
      list.length >= MAX_ATTACHMENTS ? `附件最多 ${MAX_ATTACHMENTS} 个`
        : isImg && list.filter((a) => a.type === 'image').length >= MAX_IMAGES
          ? `图片最多 ${MAX_IMAGES} 张`
          : null
    const preCheck = overflowError(attachmentsRef.current)
    if (preCheck) {
      setUploadError(preCheck)
      return
    }
    setUploading(true)
    setUploadError(null)
    try {
      const res = await uploadFile(file)
      const postCheck = overflowError(attachmentsRef.current)
      if (postCheck) {
        setUploadError(postCheck)
        return
      }
      setAtts((prev) => [...prev, { name: res.fileName, path: res.filePath, type: res.fileType }])
    } catch (err) {
      const detail = err instanceof Error ? err.message : String(err)
      setUploadError(`上传失败：${detail}`)
    } finally {
      setUploading(false)
    }
  }

  /** 粘贴文件的文件名兜底：截图来源常是空 name 或 "image.png" 之外的 Unicode 名，
   *  后端 /upload 对空文件名直接 400「文件名为空」。按 MIME 补名，否则原样返回。 */
  const normalizePastedFile = (f: File): File => {
    if (f.name && f.name.trim()) return f
    const ext = f.type === 'image/jpeg' ? 'jpg'
      : f.type === 'image/webp' ? 'webp'
      : f.type === 'image/gif' ? 'gif'
      : f.type === 'image/png' ? 'png'
      : 'png'
    const stamped = `pasted-image-${Date.now()}.${ext}`
    try {
      return new File([f], stamped, { type: f.type || 'image/png' })
    } catch {
      // 极老环境构造 File 失败：退化为直接改 name（大多数 WebView 可写，失败也不抛）
      try { (f as File & { name: string }).name = stamped } catch { /* 不改名不致命 */ }
      return f
    }
  }

  const handleFile = async (e: React.ChangeEvent<HTMLInputElement>) => {
    const files = Array.from(e.target.files ?? [])
    if (!files.length) return
    for (const f of files) {
      await uploadOne(f)
    }
    if (fileRef.current) fileRef.current.value = ''
  }

  /** 粘贴入口：clipboardData 带文件（截图/复制的文件）→ 上传为附件；纯文本不拦截走默认行为。
   *  files 与 items 两个来源都读并去重：截图工具常只填 items（kind:'file'），部分 WebView
   *  下 files 为空数组——单读 files 会「Ctrl+V 没反应」。 */
  const handlePaste = (e: React.ClipboardEvent<HTMLTextAreaElement>) => {
    const cd = e.clipboardData
    const fromFiles = Array.from(cd?.files ?? [])
    const fromItems: File[] = []
    for (const it of Array.from(cd?.items ?? [])) {
      if (it.kind === 'file') {
        const f = it.getAsFile()
        if (f) fromItems.push(f)
      }
    }
    // 去重：同一剪贴板条目在 files 与 items 都会出现（name|size|type 三元组相同即同一份）
    const seen = new Set<string>()
    const files: File[] = []
    for (const f of [...fromItems, ...fromFiles]) {
      const key = `${f.name}|${f.size}|${f.type}`
      if (seen.has(key)) continue
      seen.add(key)
      files.push(normalizePastedFile(f))
    }
    if (!files.length) {
      // DOM paste 事件没带出文件（老 WebKitGTK 引擎限制，见 pasteImageViaAsyncClipboard 注释）：
      // 降级走 Async Clipboard API 读剪贴板；剪贴板只有文本时该函数静默返回，不影响默认文本粘贴
      void pasteImageViaAsyncClipboard()
      return
    }
    e.preventDefault()
    for (const f of files) {
      void uploadOne(f)
    }
  }

  /** 粘贴降级通道：DOM paste 事件无图片（老 WebKitGTK 引擎限制）时，直接读系统剪贴板。
   *  拿到 image/* blob 转 File 走既有上传；无权限/无图/引擎不支持一律静默放弃，
   *  纯文本粘贴不受影响（本函数只在 paste 事件未产出文件时被调用）。 */
  const pasteImageViaAsyncClipboard = async (): Promise<void> => {
    try {
      if (!navigator.clipboard?.read) return
      const items = await navigator.clipboard.read()
      for (const item of items) {
        const imgType = item.types.find((t) => t.startsWith('image/'))
        if (!imgType) continue
        const blob = await item.getType(imgType)
        const ext = imgType === 'image/jpeg' ? 'jpg' : imgType.split('/')[1] || 'png'
        const stamped = `pasted-image-${Date.now()}.${ext}`
        const file = new File([blob], stamped, { type: imgType })
        await uploadOne(file)
        return
      }
    } catch {
      // NotAllowedError（无权限）/ NotFoundError（剪贴板无图）/ 引擎不支持：静默
    }
  }

  /** 拖拽入口：dragover 必须拦否则浏览器打开文件；drop 取 dataTransfer.files 走同款上传 */
  const handleDragOver = (e: React.DragEvent<HTMLDivElement>) => {
    e.preventDefault()
    if (e.dataTransfer.types.includes('Files')) setDragOver(true)
  }
  const handleDragLeave = (e: React.DragEvent<HTMLDivElement>) => {
    if (!e.currentTarget.contains(e.relatedTarget as Node)) setDragOver(false)
  }
  const handleDrop = (e: React.DragEvent<HTMLDivElement>) => {
    e.preventDefault()
    setDragOver(false)
    const files = Array.from(e.dataTransfer.files ?? [])
    if (!files.length) return
    for (const f of files) {
      void uploadOne(f)
    }
  }

  const removeAttachment = (idx: number) => {
    setAtts((prev) => prev.filter((_, i) => i !== idx))
  }

  return (
    <div
      className={`input-area ${dragOver ? 'input-area--dragover' : ''}`}
      onDragOver={handleDragOver}
      onDragLeave={handleDragLeave}
      onDrop={handleDrop}
    >
      {uploadError && (
        <div className="input-area__upload-error" role="alert">
          <span>{uploadError}</span>
          <button type="button" onClick={() => setUploadError(null)} aria-label="关闭提示"><Icon.X /></button>
        </div>
      )}
      {attachments.length > 0 && (
        <div className="input-area__attachment">
          {attachments.map((a, idx) => (
            <span key={a.path} className="input-area__attachment-chip">
              {a.type === 'image' && <img src={`/files/${a.path}`} alt="" className="input-area__attachment-thumb" />}
              {a.type !== 'image' && <Icon.Doc />}
              <span className="input-area__attachment-name">{a.name}</span>
              <button type="button" onClick={() => removeAttachment(idx)} aria-label={`移除附件 ${a.name}`}><Icon.X /></button>
            </span>
          ))}
        </div>
      )}

      {/* 输入区上方的一行附属信息：本轮技能 chip + 排队/观看提示。
          同处一行而非各占一块——三者都是「本轮状态」的短提示，竖排会在输入框上方堆出三行空隙 */}
      {(selectedSkills.length > 0 || queuedCount > 0 || isViewer) && (
        <div className="input-area__meta-row">
          {selectedSkills.length > 0 && (
            <div className="input-area__skills" aria-label="本轮指定技能" ref={skillChipsRef}>
              {/* 折叠态：头像堆叠 + 数量，点击展开清单。技能可能选很多个，
                  全铺开会把输入框上方顶成一行标签墙，收成一摞更省地方也更好点 */}
              <button
                type="button"
                className={`input-area__skill-stack ${skillChipsOpen ? 'input-area__skill-stack--open' : ''}`}
                onClick={() => setSkillChipsOpen((v) => !v)}
                aria-expanded={skillChipsOpen}
                aria-label={`本轮已选 ${selectedSkills.length} 个技能，点击展开管理`}
                data-tip="本轮已选技能（点击展开管理）"
              >
                <span className="input-area__skill-stack-faces" aria-hidden>
                  {selectedSkills.slice(0, 3).map((s, i) => (
                    <span key={s} className="input-area__skill-stack-face" style={{ zIndex: 3 - i }}>
                      <Icon.Zap />
                    </span>
                  ))}
                </span>
                <span className="input-area__skill-stack-count">
                  {selectedSkills.length === 1 ? selectedSkills[0] : `${selectedSkills.length} 个技能`}
                </span>
              </button>

              {skillChipsOpen && (
                <div className="input-area__skill-pop" role="group" aria-label="管理本轮技能">
                  {selectedSkills.map((s) => (
                    <span key={s} className="input-area__skill-chip" data-tip="本轮强制加载该技能，点右侧按钮移除">
                      <span className="input-area__skill-chip-icon" aria-hidden>
                        <Icon.Zap />
                      </span>
                      <span className="input-area__skill-chip-name">{s}</span>
                      <button type="button" onClick={() => setSelectedSkills((prev) => prev.filter((x) => x !== s))} aria-label={`移除技能 ${s}`}><Icon.X /></button>
                    </span>
                  ))}
                </div>
              )}
            </div>
          )}

          {/* 排队态提示：本会话有消息在发件箱等锁。pendingOutbox 只在入箱/出箱成功时变化，
              撞锁探测不翻转——胶囊稳定显示不闪（2026-12-24 排队闪屏修复配套） */}
          {queuedCount > 0 && (
            <div className="input-area__watching input-area__queued" role="status">
              <Icon.Hourglass />
              <span>正在排队 · {queuedCount} 条待发</span>
            </div>
          )}

          {/* 观看端身份提示（R6.3）：另一端在生成，本端只读观看 */}
          {isViewer && (
            <div className="input-area__watching" role="status">
              <span className="input-area__watching-dot" aria-hidden />
              <span>正在观看 · 另一端生成中{activeStream?.kind === 'media' ? '（媒体生成）' : ''}</span>
            </div>
          )}
        </div>
      )}

      {/* 快捷动作行（原侧边栏「快捷操作」迁来）：点击填入输入框。doc 与「上传文档」按钮重复，不渲染 */}
      <div className="input-area__quick">
        {QUICK_ACTIONS.filter((a) => a.key !== 'doc').map((a) => (
          <button
            key={a.key}
            type="button"
            className="input-area__quick-chip"
            onClick={() => { commitText(a.prompt); textareaRef.current?.focus() }}
            data-tip={a.prompt}
          >
            <span className="input-area__quick-icon">{a.icon}</span>
            <span>{a.label}</span>
          </button>
        ))}
      </div>

      {/* 插话失败原地提示：不打断当前任务，几秒后自动消失 */}
      {steerNotice && (
        <div className="input-area__steer-notice" role="status">
          {steerNotice}
        </div>
      )}

      {/* 输入框（扁平卡片）：文本框在上，工具栏一行在下。
          宽容器：左动作按钮，右「项目+环+模式+强度+模型+发送」单行；
          ≤600px 移动端由 SCSS 完全重排（见 InputArea.scss 移动端块） */}
      <div className="input-area__box">
        {/* 斜杠命令菜单：整段输入 /xxx 时联想；Enter 选第一项，Esc 关闭 */}
        {slashOpen && slashItems && slashItems.length > 0 && (
          <div className="input-area__slash-menu" role="listbox" aria-label="斜杠命令">
            {slashItems.map((c) => (
              <button
                key={c.name}
                type="button"
                role="option"
                aria-selected={false}
                className="input-area__slash-item"
                onClick={() => runSlashCommand(c)}
                data-tip={c.description}
              >
                <span className="input-area__slash-icon" aria-hidden>{c.icon}</span>
                <span className="input-area__slash-cmd">{c.command}</span>
                <span className="input-area__slash-label">{c.label}</span>
                <span className="input-area__slash-desc">{c.description}</span>
              </button>
            ))}
          </div>
        )}

        {/* 行内补全层：幽灵文字垫在透明正文下面，Tab 接受（对齐依赖同字体/内边距/换行规则） */}
        <div className="input-area__autofill">
          <div
            ref={ghostRef}
            className="input-area__ghost"
            aria-hidden
          >
            <span className="input-area__ghost-typed">{text}</span>
            {ghost && <span className="input-area__ghost-rest">{ghost}</span>}
          </div>
          <textarea
            ref={textareaRef}
            className="input-area__textarea"
            placeholder={confirmPending
              ? '有操作等待确认，先在上方卡片拍板…'
              : isViewer
                ? '另一端正在生成，发送将排队等它结束…'
                : ownerBusy
                  ? '生成中，发送即插话（不打断当前任务）…'
                  : '给 HiMate 发送消息…'}
            value={text}
            onSelect={syncCaretAtEnd}
            onScroll={(e) => { if (ghostRef.current) ghostRef.current.scrollTop = e.currentTarget.scrollTop }}
            rows={1}
            onChange={(e) => typeText(e.target.value)}
            onKeyDown={handleKeyDown}
            onPaste={handlePaste}
            disabled={confirmPending}
          />
        </div>

        <div className="input-area__toolbar">
          <div className="input-area__toolbar-left">
            {/* 后端白名单：.pdf/.docx/.pptx/.txt（老格式解析器不支持）+ 图片（多模态理解），accept 与之对齐 */}
            <button
              type="button"
              className="input-area__tool-btn"
              onClick={() => fileRef.current?.click()}
              disabled={uploading}
              data-tip="上传文件"
              aria-label="上传文件"
            >
              {uploading ? <span className="input-area__spinner" /> : <Icon.Paperclip />}
            </button>
            {/* 提示词模板选择器（弹窗挂在 ChatWindow，本按钮只负责开） */}
            <TemplatePickerButton />
            {/* 技能选择器：指定技能后服务端强制注入 SKILL.md 全文，不依赖模型自主判断 */}
            <div className="input-area__skill-picker" ref={skillPickerRef}>
              <button
                type="button"
                className={`input-area__tool-btn ${selectedSkills.length ? 'input-area__tool-btn--on' : ''}`}
                onClick={() => { void toggleSkillMenu() }}
                data-tip="指定技能（本轮强制加载）"
                aria-label="指定技能"
                aria-haspopup="menu"
                aria-expanded={skillMenuOpen}
              >
                <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
                  <path d="M13 2L4.5 13.5h5L9 22l9.5-12.5h-5.5L13 2z" />
                </svg>
                {selectedSkills.length > 0 && (
                  <span className="input-area__skill-badge" aria-hidden>{selectedSkills.length}</span>
                )}
              </button>
              {skillMenuOpen && (
                <div className="tpl-backdrop" onMouseDown={(e) => { if (e.target === e.currentTarget) setSkillMenuOpen(false) }}>
                  <aside className="tpl-drawer input-area__skill-drawer" role="dialog" aria-modal="true" aria-label="指定技能">
                    <div className="tpl-drawer__head">
                      <span className="tpl-drawer__title">指定技能</span>
                      <button type="button" className="tpl-dialog__close" onClick={() => setSkillMenuOpen(false)} aria-label="关闭"><Icon.X /></button>
                    </div>
                    <p className="tpl-drawer__hint">勾选后本轮强制加载该技能全文（SKILL.md），不依赖模型自主判断</p>
                    {skillList != null && enabledSkills.length > 0 && (
                      <div className="input-area__skill-search input-area__skill-search--drawer">
                        <input
                          type="text"
                          value={skillQuery}
                          onChange={(e) => setSkillQuery(e.target.value)}
                          placeholder="搜索技能…"
                          aria-label="搜索技能"
                          spellCheck={false}
                          autoFocus
                        />
                        {skillQuery && (
                          <button type="button" className="input-area__skill-search-clear" onClick={() => setSkillQuery('')} aria-label="清空搜索"><Icon.X /></button>
                        )}
                      </div>
                    )}
                    <div className="tpl-drawer__body input-area__skill-list">
                      {skillList == null && <div className="input-area__skill-empty">加载中…</div>}
                      {skillList != null && enabledSkills.length === 0 && (
                        <div className="input-area__skill-empty">暂无已启用技能（可在设置中启用）</div>
                      )}
                      {skillList != null && enabledSkills.length > 0 && visibleSkills.length === 0 && (
                        <div className="input-area__skill-empty">无匹配技能</div>
                      )}
                      {visibleSkills.map((s) => {
                        const on = selectedSkills.includes(s.name)
                        return (
                          <button
                            key={s.name}
                            type="button"
                            role="menuitemcheckbox"
                            aria-checked={on}
                            className={`input-area__skill-item ${on ? 'on' : ''}`}
                            onClick={() => toggleSkill(s.name)}
                            title={s.description}
                          >
                            <span className="input-area__skill-check" aria-hidden>{on ? <Icon.Check /> : ''}</span>
                            <span className="input-area__skill-name">{s.name}</span>
                            {s.description && <span className="input-area__skill-desc">{s.description}</span>}
                          </button>
                        )
                      })}
                    </div>
                    <div className="tpl-drawer__foot">
                      <button type="button" className="tpl-btn" onClick={() => setSkillMenuOpen(false)}>完成（已选 {selectedSkills.length} 项）</button>
                    </div>
                  </aside>
                </div>
              )}
            </div>
            {/* 一键清空 / 一键整理（去除空行与多余空白）：有文字才出现，整理仅在会改变文本时出现 */}
            {text && (
              <button
                type="button"
                className="input-area__tool-btn"
                onClick={() => { commitText(''); textareaRef.current?.focus() }}
                data-tip="清空输入"
                aria-label="清空输入"
              >
                <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" aria-hidden>
                  <line x1="18" y1="6" x2="6" y2="18" /><line x1="6" y1="6" x2="18" y2="18" />
                </svg>
              </button>
            )}
            {text && tidyInput(text) !== text && (
              <button
                type="button"
                className="input-area__tool-btn"
                onClick={() => { commitText(tidyInput(text)); textareaRef.current?.focus() }}
                data-tip="整理：去除空行与多余空白"
                aria-label="整理输入"
              >
                <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
                  <line x1="4" y1="20" x2="13" y2="11" /><path d="M15.5 3.5l1 2.5 2.5 1-2.5 1-1 2.5-1-2.5-2.5-1 2.5-1z" />
                </svg>
              </button>
            )}
          </div>

          <div className="input-area__toolbar-right">
            {/* 当前项目指示（工具栏最前、上下文环之前）：tag 胶囊样式，有项目琥珀色系、无项目置灰 */}
            {(() => {
              const projectId = draft?.id === sessionId ? draft?.projectId ?? null
                : sessions.find((s) => s.id === sessionId)?.projectId ?? null
              const projectName = projectId ? projects.find((p) => p.id === projectId)?.name : null
              if (projectName) {
                return (
                  <span className="input-area__project input-area__project--active" data-tip={`项目：${projectName}`}>
                    <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
                      <path d="M6 14l1.5-3.6A2 2 0 0 1 9.3 9h5.4a2 2 0 0 1 1.8 1.4L18 14" /><path d="M3 14h18l-1.6 5.2A2 2 0 0 1 17.5 20.5h-11A2 2 0 0 1 4.6 19.2L3 14z" /><path d="M3 14V6a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v6" />
                    </svg>
                    <span className="input-area__project-name">{projectName}</span>
                  </span>
                )
              }
              return (
                <span className="input-area__project" data-tip="未归属任何项目">
                  <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
                    <path d="M22 6h-7l-2 2H8a2 2 0 0 0-2 2v8a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8a2 2 0 0 0-2-2z" /><line x1="3" y1="3" x2="21" y2="21" />
                  </svg>
                  无项目
                </span>
              )
            })()}
            {/* 上下文占用环（原顶栏迁来）：悬停显示 token 明细 */}
            <ContextRing />
            {/* 会话级对话模式（ask/plan/craft）：craft 不上送（后端粘滞值回落），其余显式写回粘滞 */}
            <select
              className={`input-area__effort ${currentChatMode !== 'craft' ? 'input-area__effort--mode' : ''}`}
              value={currentChatMode}
              onChange={(e) => setSessionChatMode(sessionId, e.target.value)}
              data-tip="对话模式（仅当前会话生效）：只答不干 / 只出计划 / 自由执行"
              aria-label="对话模式"
            >
              <option value="craft">自由执行</option>
              <option value="ask">只答不干</option>
              <option value="plan">只出计划</option>
            </select>
            {/* 会话级推理强度：紧凑窄宽、文案短化，与模型挨着（同属生成参数） */}
            <select
              className="input-area__effort input-area__effort--compact"
              value={currentEffort}
              onChange={(e) => setSessionEffort(sessionId, e.target.value)}
              data-tip="推理强度（仅当前会话生效）"
              aria-label="推理强度"
            >
              <option value="">默认</option>
              <option value="none">关</option>
              <option value="low">低</option>
              <option value="medium">中</option>
              <option value="high">高</option>
            </select>
            <ModelPicker />
            {/* 发送按钮四态（R6.3）：
                · owner 忙 + 无输入 = 停止（叫停本端流）
                · owner 忙 + 有输入 = 插话（steer 样式，不打断当前任务）
                · 观看端 + 无输入 = 停止（全员刹车：任何窗口可叫停发起端的流）
                · 观看端 + 有输入 = 排队发送（发件箱，流收尾后自动发出） */}
            <button
              type="button"
              className={`input-area__send ${
                (ownerBusy || isViewer) && !text.trim() && !attachments.length
                  ? 'input-area__send--stop'
                  : ownerBusy && (text.trim() || attachments.length)
                    ? 'input-area__send--steer'
                    : ''
              }`}
              data-tip={
                isViewer && (text.trim() || attachments.length)
                  ? '排队发送：等对方这轮结束后自动发出'
                  : ownerBusy && (text.trim() || attachments.length)
                    ? '发送即插话（不打断当前任务）'
                    : isViewer
                      ? '停止：叫停另一端正在生成的回复'
                      : undefined
              }
              onClick={handleSendClick}
              disabled={confirmPending || (!ownerBusy && !isViewer && !text.trim() && !attachments.length)}
              aria-label={ownerBusy || isViewer
                ? (text.trim() || attachments.length ? (isViewer ? '排队发送' : '插话并发送') : '停止')
                : '发送'}
            >
              {(ownerBusy || isViewer) && !(text.trim() || attachments.length) ? (
                <span className="input-area__stop-square" />
              ) : (
                <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
                  <line x1="22" y1="2" x2="11" y2="13" /><polygon points="22 2 15 22 11 13 2 9 22 2" />
                </svg>
              )}
            </button>
          </div>
        </div>
      </div>

      <p className="input-area__hint">{ghost ? 'Tab 接受补全 · ' : ''}Enter 发送 · Shift+Enter 换行 · HiMate 可能出错，请核实重要信息</p>

      {/* 后端白名单：.pdf/.docx/.pptx/.txt（老格式解析器不支持）+ 图片（多模态理解），accept 与之对齐 */}
      <input
        ref={fileRef}
        type="file"
        multiple
        accept=".pdf,.docx,.pptx,.txt,.png,.jpg,.jpeg,.webp,.gif"
        onChange={handleFile}
        hidden
      />
    </div>
  )
}
