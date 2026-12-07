import { useEffect, useMemo, useRef, useState } from 'react'
import { useChatStore, uid } from '../../stores/chatStore'
import { useUiStore } from '../../stores/uiStore'
import { useSSE } from '../../hooks/useSSE'
import { interjectSession, uploadFile, fetchSkills, updateHitlPolicy, fetchSlashCommands, putConfig } from '../../api/client'
import type { SlashCommand } from '../../api/client'
import ModelPicker from '../ModelPicker/ModelPicker'
import ContextRing from './ContextRing'
import { QUICK_ACTIONS, Icon } from './Sidebar'
import { TemplatePickerButton } from './PromptTemplates'
import { useTemplates, usePromptTemplateStore } from '../../stores/promptTemplateStore'
import type { SkillItem } from '../../types'
import './InputArea.css'

/** 整理输入：去空行、行内连续空白折叠为单空格、去行首尾空白（全角空格一并折叠）。 */
function tidyInput(text: string): string {
  return text
    .split('\n')
    .map((line) => line.replace(/[ \t\u3000]+/g, ' ').trim())
    .filter((line) => line !== '')
    .join('\n')
    .trim()
}

/** 输入区域: 快捷动作行 + 输入框(上传 + 文本框 + 发送)。 */
export default function InputArea() {
  const [text, setText] = useState('')
  const [attached, setAttached] = useState<{ name: string; path: string; type: string } | null>(null)
  const [uploading, setUploading] = useState(false)
  const [uploadError, setUploadError] = useState<string | null>(null)
  const textareaRef = useRef<HTMLTextAreaElement>(null)
  const fileRef = useRef<HTMLInputElement>(null)

  const {
    isProcessing,
    addMessage,
    sessionId,
    touchSession,
    activeStreams,
    dismissedStreams,
    busySessions,
    sessionModels,
    sessionEfforts,
    setSessionEffort,
    sessionChatModes,
    setSessionChatMode,
    sessionHitlModes,
    setSessionHitlMode,
    pendingRetry,
    clearPendingRetry,
    dropMessage,
    messages,
  } = useChatStore()
  const { streamChat, watchSession, abort } = useSSE()
  // 当前会话是否在生成（切到别的会话时输入区不应被后台会话锁住）
  const currentBusy = isProcessing && !!busySessions[sessionId]
  // 会话级模型/强度选择：切换只影响当前会话
  const currentModelId = sessionModels[sessionId] || ''
  const currentEffort = sessionEfforts[sessionId] || ''
  // 会话级对话模式（ask=只答不干 / plan=只出计划 / craft=自由执行）
  const currentChatMode = sessionChatModes[sessionId] || 'craft'
  // 会话级 HITL 档位（ask=每次确认 / allow_all=命令免确认）；切换即 PUT 服务端粘滞
  const currentHitl = sessionHitlModes[sessionId] || 'ask'
  const changeHitl = (mode: string) => {
    setSessionHitlMode(sessionId, mode)
    void updateHitlPolicy(sessionId, mode)
  }

  // ==================== 技能选择器：用户主动指定本轮使用的技能 ====================
  const [selectedSkills, setSelectedSkills] = useState<string[]>([])
  const [skillMenuOpen, setSkillMenuOpen] = useState(false)
  const [skillList, setSkillList] = useState<SkillItem[] | null>(null)
  const skillPickerRef = useRef<HTMLDivElement>(null)
  // 只列已启用技能（禁用的技能服务端不会注入，选了也无效）
  const enabledSkills = (skillList ?? []).filter((s) => s.enabled)

  const toggleSkillMenu = async () => {
    const next = !skillMenuOpen
    setSkillMenuOpen(next)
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

  // 错误气泡「重试」：丢弃失败气泡，按其上一条纯文本用户消息原样重发
  // （InputArea 是 streamChat 的唯一持有方，重试经 store 信号中转到这里执行）
  useEffect(() => {
    if (!pendingRetry || pendingRetry.sessionId !== sessionId) return
    const { messageId } = pendingRetry
    clearPendingRetry()
    const idx = messages.findIndex((m) => m.id === messageId)
    let userText: string | undefined
    let userSkills: string[] | undefined
    for (let i = idx - 1; idx >= 0 && i >= 0; i--) {
      if (messages[i].role === 'user') {
        userText = messages[i].content?.trim() || undefined
        // 原消息指定的技能随重试保留（悄悄丢掉技能卡等于改写了用户意图）
        const skillsArr = messages[i].skills
        userSkills = skillsArr?.length ? [...skillsArr] : undefined
        break
      }
    }
    if (!userText) return
    dropMessage(messageId, sessionId)
    void streamChat({
      message: userText,
      sessionId,
      skills: userSkills,
      modelId: currentModelId || undefined,
      reasoningEffort: currentEffort || undefined,
      chatMode: currentChatMode !== 'craft' ? currentChatMode : undefined,
    })
  }, [pendingRetry, sessionId, messages, clearPendingRetry, dropMessage, streamChat, currentModelId, currentEffort, currentChatMode])

  // 跨浏览器自动接入：当前会话正在其他窗口/浏览器流式输出时，自动接入实时观看。
  // 以 startedAt 去重（同一轮只接入一次；流结束后清除，下一轮可再次接入）。
  // 用户已叫停的会话不再自动接入——停止后 3 秒轮询会把后端余热旧流重新接回来，
  // 表现为「点了停止还在往外蹦字」；新起的流 startedAt 晚于叫停时刻，不受影响
  const watchedRef = useRef<Map<string, number>>(new Map())
  useEffect(() => {
    if (isProcessing) return
    const target = activeStreams.find((s) => s.sessionId === sessionId)
    if (!target) {
      watchedRef.current.delete(sessionId)
      return
    }
    const dismissedAt = dismissedStreams[sessionId]
    if (dismissedAt !== undefined && dismissedAt >= target.startedAt) return
    // 仅当本窗口未在该会话上跑流/观看时才自动接入
    if (watchedRef.current.get(sessionId) === target.startedAt || busySessions[sessionId]) return
    watchedRef.current.set(sessionId, target.startedAt)
    void watchSession(sessionId)
  }, [activeStreams, dismissedStreams, sessionId, isProcessing, busySessions, watchSession])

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
      setText(prompt)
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
    setText((prev) => (prev.trim() ? `${prev}\n${composerEdit.text}` : composerEdit.text))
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

  /** 执行一条斜杠命令的客户端动作（新命令只需后端目录加条目 + 这里加一个 case）。 */
  const runSlashCommand = (c: SlashCommand) => {
    setText('')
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
    const history = messages
      .filter((m) => m.role === 'user' && m.content?.trim())
      .map((m) => m.content as string)
      .reverse()
    return [...history, ...QUICK_ACTIONS.map((a) => a.prompt), ...templates.map((t) => t.prompt)]
  }, [messages, templates])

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
    setText(text + ghost)
    setGhost('')
    textareaRef.current?.focus()
  }

  const send = async (override?: string, opts?: { autoResumeSegment?: number; resumeTurnId?: string }) => {
    const message = (override ?? text).trim()
    if (!message && !attached) return

    // 自动续跑段（BUDGET_EXHAUSTED 通道）：标记段号，不重置计数；手动发送重置计数
    const isAutoResume = opts?.autoResumeSegment != null
    if (!isAutoResume) {
      useChatStore.getState().resetAutoResume(sessionId)
    }

    // 生成中发送 = 插话（不打断）：注入活跃流，模型从下一轮看到；气泡带「已插话」标记。
    // 服务端无活跃流（刚收尾）→ 落到下方普通发送（等价排队语义）；
    // 其余失败（网络抖动/请求错误）→ 原地提示并终止，绝不静默落进打断重发路径
    // （旧口径会把"以为插上了话"的用户变成打断正在跑的任务）。
    // 插话仅支持纯文本（附件会丢上下文），带附件时仍走打断重发（steer）。
    if (currentBusy && !attached) {
      const res = await interjectSession(sessionId, message)
      if (res.ok) {
        const msgId = uid()
        addMessage({ id: msgId, role: 'user', content: message, type: 'text', interjected: true, interjectedRound: res.round })
        useChatStore.getState().markInterjected(sessionId, msgId, res.round)
        touchSession(message)
        setText('')
        return
      }
      if (res.error !== 'NO_ACTIVE_STREAM') {
        setSteerNotice('插话发送失败（' + (res.error ?? '请求错误') + '），消息未发出；请重试或等当前回复结束后再发送。')
        return
      }
    }

    // 用户消息 id 随请求上报：观看端复用同一 id，多窗口合并去重
    const userMsgId = uid()
    const isImage = attached?.type === 'image'
    const skills = selectedSkills.length ? [...selectedSkills] : undefined
    addMessage({
      id: userMsgId,
      role: 'user',
      content: message,
      skills,
      autoResumeSegment: opts?.autoResumeSegment,
      fileName: attached?.name,
      // 附件服务端路径：文档类消息文件行点击可打开通用预览
      filePath: attached?.path,
      // 图片单独用 image 类型展示缩略图（/files/** 静态映射），文档仍走文件卡片
      fileUrl: isImage ? `/files/${attached!.path}` : undefined,
      type: attached ? (isImage ? 'image' : 'file') : 'text',
    })
    // 空消息+附件场景标题用文件名（原实现把标题设为空串）
    touchSession(message || attached?.name || (isImage ? '图片理解' : '文档分析'))

    setText('')
    const reqAttached = attached
    setAttached(null)

    await streamChat({
      message: message || (isImage ? '请描述这张图片的内容。' : '请分析这份文档'),
      sessionId,
      filePath: reqAttached?.path,
      fileType: reqAttached?.type,
      clientUserMessageId: userMsgId,
      modelId: currentModelId || undefined,
      reasoningEffort: currentEffort || undefined,
      skills,
      autoResumeSegment: opts?.autoResumeSegment,
      resumeTurnId: opts?.resumeTurnId,
      chatMode: currentChatMode !== 'craft' ? currentChatMode : undefined,
    })
  }

  /** 发送语义：空闲=新回复；生成中且有输入=插话（不打断，send 内部分流）；生成中无输入=停止。 */
  const handleSendClick = () => {
    if (currentBusy && !text.trim() && !attached) {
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
  const currentBusyRef = useRef(currentBusy)
  currentBusyRef.current = currentBusy
  useEffect(() => {
    const handler = (e: Event) => {
      if (currentBusyRef.current) return
      const prompt = (e as CustomEvent<string>).detail
      setText(prompt)
      textareaRef.current?.focus()
      void sendRef.current(prompt)
    }
    const autoResumeHandler = (e: Event) => {
      // 自动续跑（PLAN-LONG-TASK + PLAN-CONTEXT-ANCHOR L4）：带段号标记与目标简报，
      // 与手动发送区分展示。resumeGoal 来自 BUDGET_EXHAUSTED 载荷——续跑消息直接带上
      // 原始目标（进 ChatMemory，模型立刻看得见），不再发裸「继续」让模型从海量
      // 工具输出里自己猜任务（时间线图事故：裸「继续」→ turn2 把绘图目标漂移成文档摘要）
      const { seg, goal, sid } = (e as CustomEvent<{ seg: number; goal?: string; sid?: string }>).detail
      const message = goal ? `继续当前任务：${goal}` : '继续'
      // 评审 A2：预算耗尽的会话不是当前浏览的会话（长任务用户切走了）——绕过面向当前
      // 会话的 send()，用户气泡与请求都路由回原会话
      if (sid && sid !== useChatStore.getState().sessionId) {
        useChatStore.getState().addMessage({ id: uid(), role: 'user', content: message, type: 'text' }, sid)
        void streamChatRef.current({ message, autoResumeSegment: seg, sessionId: sid }, sid)
        return
      }
      void sendRef.current(message, { autoResumeSegment: seg })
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
      // 逐条串行 await——上一条流结束后再发下一条，避免中途 busy 又落回插话路径
      const { sessionId: sid, texts } = (e as CustomEvent<{ sessionId: string; texts: string[] }>).detail
      if (sid !== sessionId || !texts?.length) return
      void (async () => {
        for (const t of texts) {
          if (currentBusyRef.current) return // 用户已抢先发起新回复：不自动插队，未送达气泡可手动重发
          await sendRef.current(t)
        }
      })()
    }
    window.addEventListener('quick-send', handler)
    window.addEventListener('auto-resume', autoResumeHandler)
    window.addEventListener('resume-turn', resumeTurnHandler)
    window.addEventListener('interjection-undelivered', undeliveredHandler)
    return () => {
      window.removeEventListener('quick-send', handler)
      window.removeEventListener('auto-resume', autoResumeHandler)
      window.removeEventListener('resume-turn', resumeTurnHandler)
      window.removeEventListener('interjection-undelivered', undeliveredHandler)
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

  const handleFile = async (e: React.ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0]
    if (!file) return
    setUploading(true)
    setUploadError(null)
    try {
      const res = await uploadFile(file)
      setAttached({ name: res.fileName, path: res.filePath, type: res.fileType })
    } catch (err) {
      // axios 错误优先取服务端返回的 error 字段（如类型白名单提示）
      const detail = err instanceof Error ? err.message : String(err)
      setUploadError(`上传失败：${detail}`)
    } finally {
      setUploading(false)
      if (fileRef.current) fileRef.current.value = ''
    }
  }

  return (
    <div className="input-area">
      {uploadError && (
        <div className="input-area__upload-error" role="alert">
          <span>{uploadError}</span>
          <button type="button" onClick={() => setUploadError(null)} aria-label="关闭提示">✕</button>
        </div>
      )}
      {attached && (
        <div className="input-area__attachment">
          <Icon.Doc />
          <span className="input-area__attachment-name">{attached.name}</span>
          <button type="button" onClick={() => setAttached(null)} aria-label="移除附件">✕</button>
        </div>
      )}

      {selectedSkills.length > 0 && (
        <div className="input-area__skills" aria-label="本轮指定技能">
          {selectedSkills.map((s) => (
            <span key={s} className="input-area__skill-chip" title="本轮强制加载该技能，点击 ✕ 移除">
              <span className="input-area__skill-chip-icon" aria-hidden>⚡</span>
              <span className="input-area__skill-chip-name">{s}</span>
              <button type="button" onClick={() => setSelectedSkills((prev) => prev.filter((x) => x !== s))} aria-label={`移除技能 ${s}`}>✕</button>
            </span>
          ))}
        </div>
      )}

      {/* 快捷动作行（原侧边栏「快捷操作」迁来）：点击填入输入框。doc 与「上传文档」按钮重复，不渲染 */}
      <div className="input-area__quick">
        {QUICK_ACTIONS.filter((a) => a.key !== 'doc').map((a) => (
          <button
            key={a.key}
            type="button"
            className="input-area__quick-chip"
            onClick={() => { setText(a.prompt); textareaRef.current?.focus() }}
            title={a.prompt}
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

      {/* 输入框（扁平卡片）：文本框在上，工具栏一行在下——左上传，右模型选择 + 发送/停止 */}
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
                title={c.description}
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
            placeholder={currentBusy ? '生成中——发送即插话（不打断当前任务）…' : '给 HiMate 发送消息…'}
            value={text}
            onSelect={syncCaretAtEnd}
            onScroll={(e) => { if (ghostRef.current) ghostRef.current.scrollTop = e.currentTarget.scrollTop }}
            rows={1}
            onChange={(e) => setText(e.target.value)}
            onKeyDown={handleKeyDown}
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
              title="上传文件"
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
                title="指定技能（本轮强制加载）"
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
                <div className="input-area__skill-menu" role="menu">
                  {skillList == null && <div className="input-area__skill-empty">加载中…</div>}
                  {skillList != null && enabledSkills.length === 0 && (
                    <div className="input-area__skill-empty">暂无已启用技能（可在设置中启用）</div>
                  )}
                  {enabledSkills.map((s) => {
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
                        <span className="input-area__skill-check" aria-hidden>{on ? '✓' : ''}</span>
                        <span className="input-area__skill-name">{s.name}</span>
                        {s.description && <span className="input-area__skill-desc">{s.description}</span>}
                      </button>
                    )
                  })}
                </div>
              )}
            </div>
            {/* 一键清空 / 一键整理（去除空行与多余空白）：有文字才出现，整理仅在会改变文本时出现 */}
            {text && (
              <button
                type="button"
                className="input-area__tool-btn"
                onClick={() => { setText(''); textareaRef.current?.focus() }}
                title="清空输入"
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
                onClick={() => { setText(tidyInput(text)); textareaRef.current?.focus() }}
                title="整理：去除空行与多余空白"
                aria-label="整理输入"
              >
                <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden>
                  <line x1="4" y1="20" x2="13" y2="11" /><path d="M15.5 3.5l1 2.5 2.5 1-2.5 1-1 2.5-1-2.5-2.5-1 2.5-1z" />
                </svg>
              </button>
            )}
          </div>

          <div className="input-area__toolbar-right">
            {/* 上下文占用环（原顶栏迁来）：悬停显示 token 明细 */}
            <ContextRing />
            {/* 会话级 HITL 档位（PLAN-CAPABILITY-UPGRADES 五）：命令确认的会话级覆盖，改切即同步服务端 */}
            <select
              className={`input-area__effort ${currentHitl !== 'ask' ? 'input-area__effort--mode' : ''}`}
              value={currentHitl}
              onChange={(e) => changeHitl(e.target.value)}
              title="命令确认档位（仅当前会话生效）：每次确认 / 命令免确认（安全拦截仍然生效）"
              aria-label="命令确认档位"
            >
              <option value="ask">每次确认</option>
              <option value="allow_all">命令免确认</option>
            </select>
            {/* 会话级对话模式（ask/plan/craft）：craft 不上送（后端粘滞值回落），其余显式写回粘滞 */}
            <select
              className={`input-area__effort ${currentChatMode !== 'craft' ? 'input-area__effort--mode' : ''}`}
              value={currentChatMode}
              onChange={(e) => setSessionChatMode(sessionId, e.target.value)}
              title="对话模式（仅当前会话生效）：只答不干 / 只出计划 / 自由执行"
              aria-label="对话模式"
            >
              <option value="craft">自由执行</option>
              <option value="ask">只答不干</option>
              <option value="plan">只出计划</option>
            </select>
            {/* 会话级推理强度（与模型选择同款隔离：切换只影响当前会话） */}
            <select
              className="input-area__effort"
              value={currentEffort}
              onChange={(e) => setSessionEffort(sessionId, e.target.value)}
              title="推理强度（仅当前会话生效）"
              aria-label="推理强度"
            >
              <option value="">默认强度</option>
              <option value="low">低</option>
              <option value="medium">中</option>
              <option value="high">高</option>
            </select>
            <ModelPicker />
            <button
              type="button"
              className={`input-area__send ${
                currentBusy && !text.trim() && !attached
                  ? 'input-area__send--stop'
                  : currentBusy && (text.trim() || attached)
                    ? 'input-area__send--steer'
                    : ''
              }`}
              title={currentBusy && (text.trim() || attached) ? '发送即插话（不打断当前任务）' : undefined}
              onClick={handleSendClick}
              disabled={!currentBusy && !text.trim() && !attached}
              aria-label={currentBusy ? (text.trim() || attached ? '打断并发送' : '停止') : '发送'}
            >
              {currentBusy && !(text.trim() || attached) ? (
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
        accept=".pdf,.docx,.pptx,.txt,.png,.jpg,.jpeg,.webp,.gif"
        onChange={handleFile}
        hidden
      />
    </div>
  )
}
