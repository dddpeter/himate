import { useCallback, useEffect, useRef, useState } from 'react'
import {
  createA2aPeer,
  deleteA2aOutboundPeer,
  deleteA2aPeer,
  fetchA2aOutboundPeers,
  fetchA2aPeers,
  fetchA2aStatus,
  fetchChannelStatus,
  saveChannelConfig,
  unbindChannel,
  upsertA2aOutboundPeer,
} from '../../api/client'
import type { A2aOutboundPeer, A2aPeer, A2aStatus, FeishuChannelStatus } from '../../api/client'
import feishuLogo from '../../assets/feishu-logo.png'
import { Icon } from '../Chat/Sidebar'
import { copyText } from '../../utils/clipboard'

/**
 * 渠道 Tab（PLAN-CHANNEL-GATEWAY P1）：飞书通道开关、凭证、入站白名单、绑定列表。
 * 配置存 ~/.himate/channels/feishu.json（权限 600），保存后服务端 diff 启停即时生效。
 * secret 编辑框不回传明文：留空 = 不修改。
 * 卡片化折叠：已配置渠道默认收起成单行状态卡片（logo + 名称 + 连接徽章 + 启停开关，
 * 开关常驻头部、点击立即生效，展开编辑后也在同一行）；点卡片展开编辑，保存成功后收回。
 * 未配置（无 App ID）时默认展开。以后加渠道不挤一屏。
 */
export default function SettingsChannelTab() {
  const [status, setStatus] = useState<FeishuChannelStatus | null>(null)
  const [a2a, setA2a] = useState<A2aStatus | null>(null)
  // 入站 peer 凭证（PLAN-A2A-V1 #9）与出站对端（#15）管理态
  const [peers, setPeers] = useState<A2aPeer[]>([])
  const [peerName, setPeerName] = useState('')
  const [peerRate, setPeerRate] = useState('60')
  const [peerToken, setPeerToken] = useState<string | null>(null)
  // 复制结果直接反映在按钮文案上：卡片级反馈行只挂在飞书卡底部，这里看不见
  const [tokenCopyState, setTokenCopyState] = useState<'idle' | 'ok' | 'fail'>('idle')
  const tokenCopyTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null)
  const [outboundPeers, setOutboundPeers] = useState<A2aOutboundPeer[]>([])
  const [outName, setOutName] = useState('')
  const [outUrl, setOutUrl] = useState('')
  const [outToken, setOutToken] = useState('')
  const [expanded, setExpanded] = useState(false)
  const [appId, setAppId] = useState('')
  const [appSecret, setAppSecret] = useState('')
  const [senders, setSenders] = useState('')
  const [chats, setChats] = useState('')
  const [groupMention, setGroupMention] = useState(false)
  const [busy, setBusy] = useState(false)
  const [msg, setMsg] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const secretDirtyRef = useRef(false)
  const loadedRef = useRef(false)

  const load = useCallback(async () => {
    const s = await fetchChannelStatus()
    if (!s) {
      setError('加载失败：无法连接后端服务')
      return
    }
    setError(null)
    setStatus(s)
    setAppId(s.appId)
    setSenders(s.allowedSenderIds.join('\n'))
    setChats(s.allowedChatIds.join('\n'))
    setGroupMention(s.groupMention)
    if (!loadedRef.current) {
      loadedRef.current = true
      setExpanded(!s.appId) // 已配置收起成卡片，未配置直接展开编辑
    }
  }, [])

  useEffect(() => {
    void load()
    void fetchA2aStatus().then(setA2a)
    void fetchA2aPeers().then(setPeers).catch(() => setPeers([]))
    void fetchA2aOutboundPeers().then(setOutboundPeers).catch(() => setOutboundPeers([]))
  }, [load])

  /** 生成入站 peer token（明文只显示一次）。 */
  const doCreatePeer = async () => {
    setBusy(true)
    setMsg(null)
    setError(null)
    const rate = parseInt(peerRate, 10)
    const r = await createA2aPeer(peerName.trim(), Number.isFinite(rate) ? rate : 60)
    setBusy(false)
    if (!r.ok) {
      setError(r.error ?? '生成失败')
      return
    }
    setPeerToken(r.token ?? null)
    setTokenCopyState('idle')
    setPeerName('')
    setPeers(await fetchA2aPeers().catch(() => peers))
    setMsg('已生成对端 token')
  }

  /** 复制新 token：走公共 copyText（Clipboard API 不可用时回退 execCommand），结果打在按钮上 */
  const doCopyPeerToken = async () => {
    if (!peerToken) return
    const ok = await copyText(peerToken)
    setTokenCopyState(ok ? 'ok' : 'fail')
    if (tokenCopyTimerRef.current) clearTimeout(tokenCopyTimerRef.current)
    if (ok) tokenCopyTimerRef.current = setTimeout(() => setTokenCopyState('idle'), 2000)
  }

  /** 吊销入站 peer。 */
  const doDeletePeer = async (name: string) => {
    setBusy(true)
    await deleteA2aPeer(name)
    setPeers(await fetchA2aPeers().catch(() => peers))
    setBusy(false)
    setMsg('已吊销 ' + name)
  }

  /** 保存出站对端。 */
  const doUpsertOutbound = async () => {
    setBusy(true)
    setMsg(null)
    setError(null)
    const r = await upsertA2aOutboundPeer({
      name: outName.trim(),
      url: outUrl.trim(),
      token: outToken.trim() || undefined
    })
    setBusy(false)
    if (!r.ok) {
      setError(r.error ?? '保存失败')
      return
    }
    setOutName('')
    setOutUrl('')
    setOutToken('')
    setOutboundPeers(await fetchA2aOutboundPeers().catch(() => outboundPeers))
    setMsg('已保存出站对端')
  }

  /** 删除出站对端。 */
  const doDeleteOutbound = async (name: string) => {
    setBusy(true)
    await deleteA2aOutboundPeer(name)
    setOutboundPeers(await fetchA2aOutboundPeers().catch(() => outboundPeers))
    setBusy(false)
    setMsg('已删除 ' + name)
  }

  const toggleExpand = () => {
    if (!expanded) setMsg(null) // 展开时清掉上一轮结果反馈
    setExpanded(!expanded)
  }

  const save = async () => {
    if (busy) return
    setBusy(true)
    const r = await saveChannelConfig({
      enabled: status?.enabled ?? false, // 开关只活在头部，点击即生效，保存沿用其状态
      appId: appId.trim(),
      appSecret: secretDirtyRef.current ? appSecret : undefined,
      allowedSenderIds: senders.split('\n').map((s) => s.trim()).filter(Boolean),
      allowedChatIds: chats.split('\n').map((s) => s.trim()).filter(Boolean),
      groupMention,
    })
    setBusy(false)
    if (!r.ok) {
      setError(r.error || '保存失败')
      return
    }
    setAppSecret('')
    secretDirtyRef.current = false
    setMsg(r.running ? '已保存，通道已连接' : '已保存（通道未运行：检查开关与凭证）')
    await load()
    setExpanded(false) // 保存成功收回卡片，反馈留在卡片底部
  }

  /** 折叠头快捷启停：不动表单，用服务端现值 diff enabled（仅凭证就绪时可用） */
  const quickToggle = async () => {
    if (busy || !status || !status.credsReady) return
    const next = !status.enabled
    setBusy(true)
    const r = await saveChannelConfig({
      enabled: next,
      appId: status.appId,
      allowedSenderIds: status.allowedSenderIds,
      allowedChatIds: status.allowedChatIds,
    })
    setBusy(false)
    if (!r.ok) {
      setError(r.error || '切换失败')
      return
    }
    setMsg(next ? '已启用' : '已停用')
    await load()
  }

  const unbind = async (chatId: string) => {
    if (busy) return
    setBusy(true)
    const r = await unbindChannel(chatId)
    setBusy(false)
    if (!r.ok) {
      setError(r.error || '解绑失败')
      return
    }
    setMsg('已解绑')
    await load()
  }

  const stateBadge =
    status !== null && (
      <span
        className={`settings-mcp__state ${
          status.running
            ? 'settings-mcp__state--ok'
            : status.enabled && status.credsReady
              ? 'settings-mcp__state--warn'
              : 'settings-mcp__state--off'
        }`}
      >
        <span className="settings-mcp__dot" />
        {status.running
          ? '已连接（WS 长在线）'
          : status.enabled && status.credsReady
            ? '已启用但未连接'
            : '未启用'}
      </span>
    )

  return (
    <div className="settings-tab settings-skill settings-channel">
      <div className="settings-memory__card settings-channel__card">
        {/* 折叠头：名称 + 状态徽章 + 快捷开关，单行卡片；点击展开/收起 */}
        <div
          className="settings-channel__card-toggle"
          role="button"
          tabIndex={0}
          aria-expanded={expanded}
          data-tip={expanded ? '点击收起' : '点击展开编辑'}
          onClick={toggleExpand}
          onKeyDown={(e) => {
            if (e.key === 'Enter' || e.key === ' ') {
              e.preventDefault()
              toggleExpand()
            }
          }}
        >
          <span className="settings-skill__head">
            <span className={`settings-mcp__chevron ${expanded ? 'settings-mcp__chevron--open' : ''}`} aria-hidden><Icon.ChevronRight /></span>
            <img src={feishuLogo} alt="" className="settings-channel__logo" />
            <span className="settings-memory__title">飞书通道</span>
          </span>
          <span className="settings-channel__head-right">
            {stateBadge}
            <button
              type="button"
              role="switch"
              aria-checked={status?.enabled ?? false}
              aria-label="飞书通道开关"
              className={`settings-switch settings-switch--sm ${status?.enabled ? 'settings-switch--on' : ''}`}
              disabled={busy || status === null || !status.credsReady}
              data-tip={
                status === null
                  ? '后端未连接'
                  : !status.credsReady
                    ? '凭证未就绪：先展开填写 App ID / Secret'
                    : status.enabled
                      ? '点击停用（立即生效）'
                      : '点击启用（立即生效）'
              }
              onClick={(e) => {
                e.stopPropagation()
                void quickToggle()
              }}
            >
              <span className="settings-switch__track">
                <span className="settings-switch__thumb" />
              </span>
            </button>
          </span>
        </div>

        {expanded && (
          <div className="settings-channel__form">
            <div className="settings-shell__dir-input">
              <label className="settings-field">
                <span>App ID</span>
                <input
                  placeholder="cli_ 开头"
                  value={appId}
                  onChange={(e) => setAppId(e.target.value)}
                />
              </label>
              <label className="settings-field">
                <span>App Secret</span>
                <input
                  placeholder={status?.credsReady ? '已保存（留空 = 不修改）' : '首次填写'}
                  type="password"
                  value={appSecret}
                  onChange={(e) => {
                    setAppSecret(e.target.value)
                    secretDirtyRef.current = true
                  }}
                />
              </label>
            </div>
            <div className="settings-shell__dir-input">
              <label className="settings-field">
                <span>发送者白名单（open_id，每行一个）</span>
                <textarea
                  placeholder={'ou_xxx\n留空 = 全允许'}
                  value={senders}
                  onChange={(e) => setSenders(e.target.value)}
                  rows={3}
                />
              </label>
              <label className="settings-field">
                <span>会话白名单（chat_id，每行一个）</span>
                <textarea
                  placeholder={'oc_xxx\n留空 = 全允许（仅 p2p）；群聊@触发须配置所在群'}
                  value={chats}
                  onChange={(e) => setChats(e.target.value)}
                  rows={3}
                />
              </label>
              <div className="settings-field">
                <span>群聊 @ 触发</span>
                <button
                  type="button"
                  role="switch"
                  aria-checked={groupMention}
                  aria-label="群聊 @ 触发开关"
                  className={`settings-switch settings-switch--sm ${groupMention ? 'settings-switch--on' : ''}`}
                  disabled={busy}
                  data-tip="群聊里 @机器人 才会回复；需先在会话白名单配置该群（保存后生效）"
                  onClick={() => setGroupMention(!groupMention)}
                >
                  <span className="settings-switch__track">
                    <span className="settings-switch__thumb" />
                  </span>
                </button>
              </div>
            </div>
            <p className="settings-hint">
              启用后用飞书自建应用的 WebSocket 长连接收发消息（无需公网回调），开关在卡片头部、点击立即生效。白名单填了则双命中才响应（发送者 × 会话），p2p 留空全允许；开启「群聊 @ 触发」后群里 @机器人 才会回复，且群聊必须在会话白名单内（留空则群聊一律不响应）。渠道会话与本地同一套工具面与确认面——危险命令照常弹确认卡，在本地界面拍板。
            </p>
            <div className="settings-channel__save-row">
              <button
                type="button"
                className="settings-btn settings-btn--primary"
                disabled={busy || !status}
                onClick={() => void save()}
              >
                {busy ? '保存中…' : '保存并生效'}
              </button>
            </div>
          </div>
        )}

        {/* 结果反馈：折叠/展开都留在卡片底部（保存成功收起后仍可见） */}
        {(error || msg) && (
          <p className={`settings-channel__feedback ${error ? 'settings-error' : 'settings-ok'}`}>
            {error || msg}
          </p>
        )}
      </div>

      {status && status.bindings.length > 0 && (
        <div className="settings-memory__card">
          <div className="settings-memory__head">
            <span className="settings-memory__title">会话绑定</span>
            <span className="settings-memory__meta">{status.bindings.length} 个</span>
          </div>
          <ul className="settings-skill__list">
            {status.bindings.map((b) => (
              <li key={`${b.channel_type}-${b.chat_id}`} className="settings-skill__item">
                <div className="settings-skill__main">
                  <div className="settings-skill__head">
                    <code className="settings-shell__cmd">{b.chat_id}</code>
                    <span className="settings-memory__meta">
                      → {b.session_id.slice(0, 8)}… · {new Date(b.created_at).toLocaleString()}
                    </span>
                  </div>
                </div>
                <div className="settings-shell__actions">
                  <button
                    type="button"
                    className="settings-btn settings-btn--danger"
                    disabled={busy}
                    onClick={() => void unbind(b.chat_id)}
                  >
                    解绑
                  </button>
                </div>
              </li>
            ))}
          </ul>
          <p className="settings-hint">绑定指向既有会话；解绑后该飞书会话下次发消息会新建 HiMate 会话。</p>
        </div>
      )}
      {/* A2A（PLAN-A2A）：三张平级卡片——接入概览 / 入站对端凭证 / 出站对端 */}
      <section className="settings-memory__card">
        <div className="settings-memory__head">
          <span className="settings-memory__title">A2A 协议接入</span>
          <span
            className={`settings-mcp__state ${
              a2a === null
                ? 'settings-mcp__state--off'
                : a2a.enabled
                  ? 'settings-mcp__state--ok'
                  : 'settings-mcp__state--off'
            }`}
          >
            <span className="settings-mcp__dot" />
            {a2a === null ? '后端未连接' : a2a.enabled ? '已启用' : '已停用'}
          </span>
        </div>
        {a2a && (
          <>
            <dl className="settings-a2a__facts">
              <div>
                <dt>协议版本</dt>
                <dd><code className="settings-shell__cmd">{a2a.protocolVersion}</code></dd>
              </div>
              <div>
                <dt>JSON-RPC 端点</dt>
                <dd><code className="settings-shell__cmd">{a2a.url}</code></dd>
              </div>
              <div>
                <dt>Agent Card</dt>
                <dd><code className="settings-shell__cmd">{a2a.agentCardUrl}</code></dd>
              </div>
              <div>
                <dt>已暴露能力</dt>
                <dd>{a2a.skillCount} 项</dd>
              </div>
              <div>
                <dt>累计任务</dt>
                <dd>{a2a.taskCount} 个</dd>
              </div>
            </dl>
            <details className="settings-a2a__notes">
              <summary>接入说明</summary>
              <p className="settings-hint">
                外部 A2A 客户端凭对端 token 调 /a2a（JSON-RPC 2.0）：message/send 同步等结果、
                message/stream 走 SSE、tasks/get 轮询、tasks/cancel 取消；危险操作照常走确认卡，
                客户端经 /api/v1/himate/a2a/tasks/&#123;taskId&#125;/confirm 回传放行。停用只需设环境变量
                HIMATE_A2A_ENABLED=false 后重启。
              </p>
            </details>
          </>
        )}
      </section>
      {/* 入站对端凭证（PLAN-A2A-V1 #9）：每个对端独立 token，与本机登录 JWT 解耦 */}
      <section className="settings-memory__card">
        <div className="settings-memory__head">
          <span className="settings-memory__title">入站对端凭证</span>
          <span className="settings-memory__meta">{peers.length} 个</span>
        </div>
        <p className="settings-hint">
          每个外部 agent 用自己的 token 调用 /a2a，不持本机登录凭证；泄露只影响该对端。
        </p>
        <div className="settings-a2a__form">
          <label className="settings-field">
            <span>对端名</span>
            <input
              placeholder="如 partner-agent"
              value={peerName}
              onChange={(e) => setPeerName(e.target.value)}
            />
          </label>
          <label className="settings-field settings-a2a__field--rate">
            <span>每分钟额度</span>
            <span className="settings-input-wrap">
              <input
                className="settings-input"
                inputMode="numeric"
                value={peerRate}
                onChange={(e) => setPeerRate(e.target.value)}
              />
              <span className="settings-input-unit" aria-hidden="true">次/分钟</span>
            </span>
          </label>
          <button
            className="settings-btn settings-btn--primary"
            disabled={busy || !peerName.trim()}
            onClick={() => void doCreatePeer()}
          >
            生成 token
          </button>
        </div>
        {peerToken && (
          <div className="settings-a2a__token">
            <span className="settings-hint">新 token，仅此一次可见</span>
            <code className="settings-shell__cmd">{peerToken}</code>
            <button
              type="button"
              className="settings-btn"
              onClick={() => void doCopyPeerToken()}
              disabled={tokenCopyState === 'ok'}
            >
              {tokenCopyState === 'ok' ? '已复制' : tokenCopyState === 'fail' ? '复制失败，请手动选中复制' : '复制'}
            </button>
          </div>
        )}
        {peers.length > 0 ? (
          <ul className="settings-list">
            {peers.map((p) => (
              <li className="settings-item" key={p.name}>
                <div className="settings-item__main">
                  <span className="settings-item__title">{p.name}</span>
                  <span className="settings-item__meta">
                    {p.rate_limit_per_min} 次/分钟 ·{' '}
                    {p.last_used_at ? '最近使用 ' + new Date(p.last_used_at).toLocaleString() : '尚未使用'}
                  </span>
                </div>
                <div className="settings-item__actions">
                  <button type="button" className="settings-btn settings-btn--danger" onClick={() => void doDeletePeer(p.name)}>
                    吊销
                  </button>
                </div>
              </li>
            ))}
          </ul>
        ) : (
          <p className="settings-hint settings-a2a__empty">还没有对端凭证，填写对端名后生成。</p>
        )}
      </section>
      {/* 出站对端（PLAN-A2A-V1 #15）：himate 主动调别的 agent */}
      <section className="settings-memory__card">
        <div className="settings-memory__head">
          <span className="settings-memory__title">出站对端</span>
          <span className="settings-memory__meta">{outboundPeers.length} 个</span>
        </div>
        <p className="settings-hint">
          配置后模型可调用 a2aDiscover / a2aCall 与对端通信；无对端时这几个工具不会挂载。
        </p>
        <div className="settings-a2a__form">
          <label className="settings-field settings-a2a__field--name">
            <span>对端名</span>
            <input
              placeholder="如 partner-agent"
              value={outName}
              onChange={(e) => setOutName(e.target.value)}
            />
          </label>
          <label className="settings-field">
            <span>端点 URL</span>
            <input
              placeholder="http://127.0.0.1:9000/a2a"
              value={outUrl}
              onChange={(e) => setOutUrl(e.target.value)}
            />
          </label>
          <label className="settings-field settings-a2a__field--token">
            <span>对端 token（可选）</span>
            <input
              type="password"
              autoComplete="off"
              placeholder="对端签发的 token"
              value={outToken}
              onChange={(e) => setOutToken(e.target.value)}
            />
          </label>
          <button
            className="settings-btn settings-btn--primary"
            disabled={busy || !outName.trim() || !outUrl.trim()}
            onClick={() => void doUpsertOutbound()}
          >
            保存对端
          </button>
        </div>
        {outboundPeers.length > 0 ? (
          <ul className="settings-list">
            {outboundPeers.map((p) => (
              <li className="settings-item" key={p.name}>
                <div className="settings-item__main">
                  <span className="settings-item__title">{p.name}</span>
                  <span className="settings-item__meta"><code className="settings-shell__cmd">{p.url}</code></span>
                </div>
                <div className="settings-item__actions">
                  <button type="button" className="settings-btn settings-btn--danger" onClick={() => void doDeleteOutbound(p.name)}>
                    删除
                  </button>
                </div>
              </li>
            ))}
          </ul>
        ) : (
          <p className="settings-hint settings-a2a__empty">还没有出站对端，填写对端名和端点后保存。</p>
        )}
      </section>
    </div>
  )
}
