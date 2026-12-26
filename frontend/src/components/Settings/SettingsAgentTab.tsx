import { useCallback, useEffect, useState } from 'react'
import { fetchAgentTuning, fetchModelProfiles, putAgentTuning } from '../../api/client'
import type { AgentTuningDto } from '../../types'

const TEMP_LABEL: Record<string, string> = {
  chat: '日常对话',
  research: '深度调研',
  docqa: '文档问答',
  classify: '意图分类',
}

/** 分组标题行：左侧组名，右侧开关——开关不单独占一行（与卡片头开关同款写法） */
function GroupTitleWithSwitch({ title, checked, hint, onChange, disabled }: {
  title: string
  checked: boolean
  hint: string
  onChange: (next: boolean) => void
  disabled: boolean
}) {
  return (
    <div className="settings-memory__head">
      <p className="settings-agent__group-title">{title}</p>
      <span className="settings-head-switch">
        <span className="settings-memory__meta">{hint}</span>
        <button
          type="button"
          role="switch"
          aria-checked={checked}
          aria-label={title}
          className={`settings-switch ${checked ? 'settings-switch--on' : ''}`}
          disabled={disabled}
          onClick={() => onChange(!checked)}
        >
          <span className="settings-switch__track">
            <span className="settings-switch__thumb" />
          </span>
        </button>
      </span>
    </div>
  )
}

/**
 * Agent Tab（自运行环境 Tab 拆出，2026-12-19）：Agent 行为调优——采样温度、预算、
 * 意图分类、图片识别模型、推理与采样、长任务自动续跑。改完下一轮对话/研究生效。
 */
export default function SettingsAgentTab() {
  const [tuning, setTuning] = useState<AgentTuningDto | null>(null)
  const [tempDraft, setTempDraft] = useState<Record<string, string>>({})
  const [maxSearchesDraft, setMaxSearchesDraft] = useState('')
  /** 工具轮数预算草稿（PLAN-LONG-TASK）+ 自动续跑开关草稿 */
  const [chatRoundTripsDraft, setChatRoundTripsDraft] = useState('')
  const [researchRoundTripsDraft, setResearchRoundTripsDraft] = useState('')
  const [autoResumeDraft, setAutoResumeDraft] = useState(false)
  /** 采样惩罚草稿（''=不设置不透传，走上游默认；OpenAI 兼容协议有效） */
  const [freqPenaltyDraft, setFreqPenaltyDraft] = useState('')
  const [presPenaltyDraft, setPresPenaltyDraft] = useState('')
  /** 意图分类模型档案草稿（''=跟随 default 档案）+ 档案清单供下拉 */
  const [classifyProfileDraft, setClassifyProfileDraft] = useState('')
  /** 图片识别模型档案草稿（''=跟随当前会话模型） */
  const [visionProfileDraft, setVisionProfileDraft] = useState('')
  const [profileOptions, setProfileOptions] = useState<{ id: string; name: string; model?: string }[]>([])
  /** 默认推理强度草稿（''=不设置，走上游默认） */
  const [defaultEffortDraft, setDefaultEffortDraft] = useState('')
  /** 分类器思考强度草稿（''=不设置，走模型默认） */
  const [classifyEffortDraft, setClassifyEffortDraft] = useState('')
  /** 规划与长任务草稿（PLAN-AUTO-PLAN-EXECUTE）：三个开关 + 四个数值；''=清除自定义回默认 */
  const [planAutoFirstDraft, setPlanAutoFirstDraft] = useState(true)
  const [planRequireApprovalDraft, setPlanRequireApprovalDraft] = useState(false)
  const [planCompletionGateDraft, setPlanCompletionGateDraft] = useState(true)
  const [planGateMaxDraft, setPlanGateMaxDraft] = useState('')
  const [todoMaxInProgressDraft, setTodoMaxInProgressDraft] = useState('')
  const [llmRetriesDraft, setLlmRetriesDraft] = useState('')
  const [llmBackoffMaxDraft, setLlmBackoffMaxDraft] = useState('')
  const [tuningBusy, setTuningBusy] = useState(false)
  const [tuningMsg, setTuningMsg] = useState<string | null>(null)
  const [tuningError, setTuningError] = useState<string | null>(null)

  const load = useCallback(async () => {
    const t = await fetchAgentTuning()
    if (t) {
      setTuning(t)
      setMaxSearchesDraft(String(t.researchMaxSearches))
      setChatRoundTripsDraft(String(t.chatRoundTrips))
      setResearchRoundTripsDraft(String(t.researchRoundTrips))
      setAutoResumeDraft(t.autoResume)
      setFreqPenaltyDraft(t.frequencyPenalty == null ? '' : String(t.frequencyPenalty))
      setPresPenaltyDraft(t.presencePenalty == null ? '' : String(t.presencePenalty))
      setClassifyProfileDraft(t.classifyProfileId ?? '')
      setVisionProfileDraft(t.visionProfileId ?? '')
      setDefaultEffortDraft(t.defaultReasoningEffort ?? '')
      setClassifyEffortDraft(t.classifyReasoningEffort ?? '')
      applyPlanDrafts(t)
      setTempDraft((prev) => {
        const next = { ...prev }
        for (const k of Object.keys(t.temperatures)) {
          if (next[k] === undefined) next[k] = String(t.temperatures[k].value)
        }
        return next
      })
    }
    // 意图分类模型下拉的档案清单（加载失败静默，下拉仅显示默认项）
    try {
      const r = await fetchModelProfiles()
      if (r?.profiles?.length) {
        setProfileOptions(r.profiles.map((p) => ({ id: p.id, name: p.name, model: p.model })))
      }
    } catch { /* 静默 */ }
  }, [])

  useEffect(() => { void load() }, [load])

  /** 规划与长任务：服务端值回填草稿。数值字段照实显示（留空由用户主动清除） */
  const applyPlanDrafts = (t: AgentTuningDto) => {
    setPlanAutoFirstDraft(t.planAutoFirst ?? true)
    setPlanRequireApprovalDraft(t.planRequireApproval ?? false)
    setPlanCompletionGateDraft(t.planCompletionGate ?? true)
    setPlanGateMaxDraft(t.planGateMaxContinuations != null ? String(t.planGateMaxContinuations) : '')
    setTodoMaxInProgressDraft(t.todoMaxInProgress != null ? String(t.todoMaxInProgress) : '')
    setLlmRetriesDraft(t.llmTransientRetries != null ? String(t.llmTransientRetries) : '')
    setLlmBackoffMaxDraft(t.llmBackoffMaxMs != null ? String(t.llmBackoffMaxMs) : '')
  }

  /** 保存 Agent 参数（PLAN-MEDIA-UI R3）：温度 + 研究预算，下一轮对话/研究生效。 */
  const saveTuning = async () => {
    if (tuningBusy || !tuning) return
    setTuningBusy(true)
    setTuningError(null)
    try {
      const temperatures: Record<string, number> = {}
      for (const k of Object.keys(tuning.temperatures)) {
        const v = tempDraft[k]
        if (v !== undefined && v.trim() !== '') {
          temperatures[k] = Number(v)
        }
      }
      const body: Record<string, unknown> = { temperatures }
      if (maxSearchesDraft.trim() !== '') {
        body.researchMaxSearches = Number(maxSearchesDraft)
      }
      if (chatRoundTripsDraft.trim() !== '') {
        body.chatRoundTrips = Number(chatRoundTripsDraft)
      }
      if (researchRoundTripsDraft.trim() !== '') {
        body.researchRoundTrips = Number(researchRoundTripsDraft)
      }
      body.autoResume = autoResumeDraft
      // 采样惩罚：空串 = 显式清除（落空串记录，不透传）；数值须 -2.0~2.0
      body.frequencyPenalty = freqPenaltyDraft.trim() === '' ? null : Number(freqPenaltyDraft)
      body.presencePenalty = presPenaltyDraft.trim() === '' ? null : Number(presPenaltyDraft)
      body.classifyProfileId = classifyProfileDraft
      body.visionProfileId = visionProfileDraft
      body.defaultReasoningEffort = defaultEffortDraft
      body.classifyReasoningEffort = classifyEffortDraft
      // 规划与长任务：数值留空 = 清除自定义、回到默认（旧版后端不认这些字段时整体保存会失败，
      // 但字段随 agentTuning 一并下发，有旧后端就没有这些输入框，不会走到这里）
      body.planAutoFirst = planAutoFirstDraft
      body.planRequireApproval = planRequireApprovalDraft
      body.planCompletionGate = planCompletionGateDraft
      body.planGateMaxContinuations = planGateMaxDraft.trim() === '' ? '' : Number(planGateMaxDraft)
      body.todoMaxInProgress = todoMaxInProgressDraft.trim() === '' ? '' : Number(todoMaxInProgressDraft)
      body.llmTransientRetries = llmRetriesDraft.trim() === '' ? '' : Number(llmRetriesDraft)
      body.llmBackoffMaxMs = llmBackoffMaxDraft.trim() === '' ? '' : Number(llmBackoffMaxDraft)
      const next = await putAgentTuning(body)
      setTuning(next)
      const d: Record<string, string> = {}
      for (const k of Object.keys(next.temperatures)) d[k] = String(next.temperatures[k].value)
      setTempDraft(d)
      setMaxSearchesDraft(String(next.researchMaxSearches))
      setChatRoundTripsDraft(String(next.chatRoundTrips))
      setResearchRoundTripsDraft(String(next.researchRoundTrips))
      setAutoResumeDraft(next.autoResume)
      setFreqPenaltyDraft(next.frequencyPenalty == null ? '' : String(next.frequencyPenalty))
      setPresPenaltyDraft(next.presencePenalty == null ? '' : String(next.presencePenalty))
      setClassifyProfileDraft(next.classifyProfileId ?? '')
      setVisionProfileDraft(next.visionProfileId ?? '')
      setDefaultEffortDraft(next.defaultReasoningEffort ?? '')
      setClassifyEffortDraft(next.classifyReasoningEffort ?? '')
      applyPlanDrafts(next)
      setTuningMsg('Agent 参数已保存，下一轮对话/研究生效')
    } catch (e) {
      setTuningError(e instanceof Error ? e.message : '保存失败')
    } finally {
      setTuningBusy(false)
    }
  }

  if (!tuning) {
    return <p className="settings-hint">加载中…</p>
  }

  return (
    <div className="settings-tab">
      {/* Agent 参数（PLAN-MEDIA-UI R3）：改完下一轮对话/研究生效 */}
      <div className="settings-memory__card">
        <div className="settings-memory__head">
          <span className="settings-memory__title">Agent 参数</span>
          <span className="settings-memory__meta">保存后下一轮对话/研究即生效，无需重启</span>
        </div>
        {/* 采样温度 */}
        <div className="settings-agent__group">
          <p className="settings-agent__group-title">采样温度</p>
          <div className="settings-agent__grid">
            {Object.entries(tuning.temperatures).map(([key, t]) => (
              <label className="settings-field settings-agent__field" key={key}>
                <span className="settings-agent__name">
                  {TEMP_LABEL[key] ?? key}
                  {t.source !== 'db' && <em className="settings-agent__tag">出厂默认</em>}
                </span>
                <input
                  type="number"
                  min={0}
                  max={2}
                  step={0.1}
                  value={tempDraft[key] ?? String(t.value)}
                  onChange={(e) => setTempDraft({ ...tempDraft, [key]: e.target.value })}
                  disabled={tuningBusy}
                />
              </label>
            ))}
          </div>
        </div>

        {/* 预算 */}
        <div className="settings-agent__group">
          <p className="settings-agent__group-title">预算</p>
          <div className="settings-agent__grid">
            <label className="settings-field settings-agent__field">
              <span className="settings-agent__name">
                研究搜索预算
                {tuning.researchMaxSearchesSource !== 'db' && <em className="settings-agent__tag">出厂默认</em>}
              </span>
              <span className="settings-input-wrap">
                <input
                  className="settings-input"
                  type="number"
                  min={1}
                  max={50}
                  value={maxSearchesDraft}
                  onChange={(e) => setMaxSearchesDraft(e.target.value)}
                  disabled={tuningBusy}
                />
                <span className="settings-input-unit" aria-hidden="true">次/会话</span>
              </span>
              <span className="settings-hint settings-agent__hint">每会话最多联网搜索次数</span>
            </label>
            <label className="settings-field settings-agent__field">
              <span className="settings-agent__name">
                聊天工具轮数
                {tuning.chatRoundTripsSource !== 'db' && <em className="settings-agent__tag">出厂默认</em>}
              </span>
              <input
                type="number"
                min={1}
                max={999}
                value={chatRoundTripsDraft}
                onChange={(e) => setChatRoundTripsDraft(e.target.value)}
                disabled={tuningBusy}
              />
              <span className="settings-hint settings-agent__hint">模型与工具往返上限，耗尽后可发「继续」接着做</span>
            </label>
            <label className="settings-field settings-agent__field">
              <span className="settings-agent__name">
                研究工具轮数
                {tuning.researchRoundTripsSource !== 'db' && <em className="settings-agent__tag">出厂默认</em>}
              </span>
              <input
                type="number"
                min={1}
                max={999}
                value={researchRoundTripsDraft}
                onChange={(e) => setResearchRoundTripsDraft(e.target.value)}
                disabled={tuningBusy}
              />
              <span className="settings-hint settings-agent__hint">多步调研的轮数需求更大</span>
            </label>
          </div>
        </div>

        {/* 意图分类 */}
        <div className="settings-agent__group">
          <p className="settings-agent__group-title">意图分类</p>
          <div className="settings-agent__grid">
            <label className="settings-field settings-agent__field">
              <span className="settings-agent__name">意图分类模型</span>
              <select
                value={classifyProfileDraft}
                disabled={tuningBusy}
                onChange={(e) => setClassifyProfileDraft(e.target.value)}
              >
                <option value="">跟随默认档案</option>
                {profileOptions.map((p) => (
                  <option key={p.id} value={p.id}>
                    {p.name}
                    {p.model ? ` · ${p.model}` : ''}
                  </option>
                ))}
              </select>
              <span className="settings-hint settings-agent__hint">无工具的单轮小请求，用轻量非推理档可省主模型 prefill</span>
            </label>
            <label className="settings-field settings-agent__field">
              <span className="settings-agent__name">分类器思考强度</span>
              <select
                value={classifyEffortDraft}
                disabled={tuningBusy}
                onChange={(e) => setClassifyEffortDraft(e.target.value)}
              >
                <option value="">不设置（走模型默认）</option>
                <option value="none">关闭思考</option>
                <option value="minimal">极低</option>
                <option value="low">低</option>
                <option value="medium">中</option>
                <option value="high">高</option>
              </select>
              <span className="settings-hint settings-agent__hint">分类只需意图标签，关闭思考可省 1-2 秒</span>
            </label>
          </div>
        </div>

        {/* 图片识别 */}
        <div className="settings-agent__group">
          <p className="settings-agent__group-title">图片识别</p>
          <div className="settings-agent__grid">
            <label className="settings-field settings-agent__field">
              <span className="settings-agent__name">图片识别模型</span>
              <select
                value={visionProfileDraft}
                disabled={tuningBusy}
                onChange={(e) => setVisionProfileDraft(e.target.value)}
              >
                <option value="">跟随当前会话模型</option>
                {profileOptions.map((p) => (
                  <option key={p.id} value={p.id}>
                    {p.name}
                    {p.model ? ` · ${p.model}` : ''}
                  </option>
                ))}
              </select>
              <span className="settings-hint settings-agent__hint">loadImage 读图用；需支持视觉，当前会话模型不看图时在此指定</span>
            </label>
          </div>
        </div>

        {/* 推理与采样 */}
        <div className="settings-agent__group">
          <p className="settings-agent__group-title">推理与采样</p>
          <div className="settings-agent__grid">
            <label className="settings-field settings-agent__field">
              <span className="settings-agent__name">默认推理强度</span>
              <select
                value={defaultEffortDraft}
                disabled={tuningBusy}
                onChange={(e) => setDefaultEffortDraft(e.target.value)}
              >
                <option value="">不设置（走上游默认）</option>
                <option value="none">关闭思考</option>
                <option value="minimal">极低</option>
                <option value="low">低</option>
                <option value="medium">中</option>
                <option value="high">高</option>
              </select>
              <span className="settings-hint settings-agent__hint">会话未显式选择时生效</span>
            </label>
            <label className="settings-field settings-agent__field">
              <span className="settings-agent__name">
                采样惩罚 · frequency
                {(tuning.frequencyPenaltySource ?? '') !== 'db' && <em className="settings-agent__tag">未设置</em>}
              </span>
              <input
                type="number"
                min={-2}
                max={2}
                step={0.1}
                placeholder="-2.0 ~ 2.0，留空不设置"
                value={freqPenaltyDraft}
                onChange={(e) => setFreqPenaltyDraft(e.target.value)}
                disabled={tuningBusy}
              />
              <span className="settings-hint settings-agent__hint">惩罚重复 token，降低复读概率；改后需重启生效</span>
            </label>
            <label className="settings-field settings-agent__field">
              <span className="settings-agent__name">
                采样惩罚 · presence
                {(tuning.presencePenaltySource ?? '') !== 'db' && <em className="settings-agent__tag">未设置</em>}
              </span>
              <input
                type="number"
                min={-2}
                max={2}
                step={0.1}
                placeholder="-2.0 ~ 2.0，留空不设置"
                value={presPenaltyDraft}
                onChange={(e) => setPresPenaltyDraft(e.target.value)}
                disabled={tuningBusy}
              />
              <span className="settings-hint settings-agent__hint">抑制已出现过的 token，与 frequency 互补</span>
            </label>
          </div>
        </div>

        {/* 规划与长任务（PLAN-AUTO-PLAN-EXECUTE）：复杂任务先规划后执行，清单没做完不收尾 */}
        <div className="settings-agent__group">
          <GroupTitleWithSwitch
            title="复杂任务先规划后执行"
            checked={planAutoFirstDraft}
            hint="写操作在计划提交前暂不可用"
            onChange={setPlanAutoFirstDraft}
            disabled={tuningBusy}
          />
          <div className="settings-agent__grid">
            <label className="settings-field settings-agent__field">
              <span className="settings-agent__name">
                执行计划前需我确认
                {(tuning.planRequireApprovalSource ?? '') !== 'db' && <em className="settings-agent__tag">出厂默认</em>}
              </span>
              <select
                value={planRequireApprovalDraft ? 'on' : 'off'}
                disabled={tuningBusy}
                onChange={(e) => setPlanRequireApprovalDraft(e.target.value === 'on')}
              >
                <option value="off">不用，提交后直接执行</option>
                <option value="on">需要，弹出确认卡</option>
              </select>
              <span className="settings-hint settings-agent__hint">计划默认自动放行；写操作的确认卡不受此影响</span>
            </label>
            <label className="settings-field settings-agent__field">
              <span className="settings-agent__name">
                清单未完成时自动续跑
                {(tuning.planCompletionGateSource ?? '') !== 'db' && <em className="settings-agent__tag">出厂默认</em>}
              </span>
              <select
                value={planCompletionGateDraft ? 'on' : 'off'}
                disabled={tuningBusy}
                onChange={(e) => setPlanCompletionGateDraft(e.target.value === 'on')}
              >
                <option value="on">开启，续跑到清单做完</option>
                <option value="off">关闭，模型收工即停</option>
              </select>
              <span className="settings-hint settings-agent__hint">只对走过计划的任务生效；无进展或达上限会停手</span>
            </label>
            <label className="settings-field settings-agent__field">
              <span className="settings-agent__name">
                自动续跑上限
                {(tuning.planGateMaxContinuationsSource ?? '') !== 'db' && <em className="settings-agent__tag">出厂默认</em>}
              </span>
              <span className="settings-input-wrap">
                <input
                  className="settings-input"
                  type="number"
                  min={0}
                  max={20}
                  value={planGateMaxDraft}
                  onChange={(e) => setPlanGateMaxDraft(e.target.value)}
                  disabled={tuningBusy || !planCompletionGateDraft}
                />
                <span className="settings-input-unit" aria-hidden="true">段/任务</span>
              </span>
              <span className="settings-hint settings-agent__hint">每个任务最多自动续跑几段；填 0 只提示不续跑</span>
            </label>
            <label className="settings-field settings-agent__field">
              <span className="settings-agent__name">
                任务清单同时进行中
                {(tuning.todoMaxInProgressSource ?? '') !== 'db' && <em className="settings-agent__tag">出厂默认</em>}
              </span>
              <span className="settings-input-wrap">
                <input
                  className="settings-input"
                  type="number"
                  min={1}
                  max={16}
                  value={todoMaxInProgressDraft}
                  onChange={(e) => setTodoMaxInProgressDraft(e.target.value)}
                  disabled={tuningBusy}
                />
                <span className="settings-input-unit" aria-hidden="true">条</span>
              </span>
              <span className="settings-hint settings-agent__hint">派给子代理的多项可同时进行中</span>
            </label>
            <label className="settings-field settings-agent__field">
              <span className="settings-agent__name">
                上游故障自动重试
                {(tuning.llmTransientRetriesSource ?? '') !== 'db' && <em className="settings-agent__tag">出厂默认</em>}
              </span>
              <span className="settings-input-wrap">
                <input
                  className="settings-input"
                  type="number"
                  min={0}
                  max={10}
                  value={llmRetriesDraft}
                  onChange={(e) => setLlmRetriesDraft(e.target.value)}
                  disabled={tuningBusy}
                />
                <span className="settings-input-unit" aria-hidden="true">次</span>
              </span>
              <span className="settings-hint settings-agent__hint">限流、服务出错或断连时原地重试；填 0 直接报错</span>
            </label>
            <label className="settings-field settings-agent__field">
              <span className="settings-agent__name">
                重试等待上限
                {(tuning.llmBackoffMaxMsSource ?? '') !== 'db' && <em className="settings-agent__tag">出厂默认</em>}
              </span>
              <span className="settings-input-wrap">
                <input
                  className="settings-input"
                  type="number"
                  min={0.5}
                  max={600}
                  step={0.5}
                  value={llmBackoffMaxDraft === '' ? '' : String(Number(llmBackoffMaxDraft) / 1000)}
                  onChange={(e) => setLlmBackoffMaxDraft(e.target.value === '' ? '' : String(Math.round(Number(e.target.value) * 1000)))}
                  disabled={tuningBusy}
                />
                <span className="settings-input-unit" aria-hidden="true">秒</span>
              </span>
              <span className="settings-hint settings-agent__hint">等待时间逐次加倍，最长不超过此值</span>
            </label>
          </div>
        </div>

        <div className="settings-shell__switch-row">
          <div className="settings-agent__switch-text">
            <div>长任务自动续跑</div>
            <span className="settings-memory__meta">预算耗尽后自动补发「继续」接着做，最多 20 段</span>
          </div>
          <button
            type="button"
            className={`settings-switch ${autoResumeDraft ? 'settings-switch--on' : ''}`}
            aria-pressed={autoResumeDraft}
            disabled={tuningBusy}
            onClick={() => setAutoResumeDraft(!autoResumeDraft)}
          >
            <span className="settings-switch__track">
              <span className="settings-switch__thumb" />
            </span>
          </button>
        </div>
        <div className="settings-shell__switch-row">
          <button
            type="button"
            className="settings-btn settings-btn--primary"
            disabled={tuningBusy}
            onClick={() => void saveTuning()}
          >
            {tuningBusy ? '保存中…' : '保存参数'}
          </button>
          <button
            type="button"
            className="settings-btn"
            disabled={tuningBusy}
            onClick={() => {
              const d: Record<string, string> = {}
              for (const k of Object.keys(tuning.temperatures)) d[k] = String(tuning.temperatures[k].value)
              setTempDraft(d)
              setMaxSearchesDraft(String(tuning.researchMaxSearches))
            }}
          >
            还原显示
          </button>
        </div>
        {tuningMsg && <p className="settings-ok">{tuningMsg}</p>}
        {tuningError && <p className="settings-error">{tuningError}</p>}
        <p className="settings-hint">
          温度控制回答随机度：日常对话高一些、意图分类建议 0；研究预算限制单次深度调研最多联网搜索次数。
          <br />
          采样惩罚与自动续跑保存后，分别在下次对话与下次预算耗尽时生效；其余参数下一轮对话/研究即生效，无需重启。
        </p>
      </div>
    </div>
  )
}
