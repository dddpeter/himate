import { useCallback, useEffect, useRef, useState } from 'react'
import {
  fetchChannelStatus,
  saveChannelConfig,
  unbindChannel,
} from '../../api/client'
import type { FeishuChannelStatus } from '../../api/client'

/**
 * 渠道 Tab（PLAN-CHANNEL-GATEWAY P1）：飞书通道开关、凭证、入站白名单、绑定列表。
 * 配置存 ~/.himate/channels/feishu.json（权限 600），保存后服务端 diff 启停即时生效。
 * secret 编辑框不回传明文：留空 = 不修改。
 */
export default function SettingsChannelTab() {
  const [status, setStatus] = useState<FeishuChannelStatus | null>(null)
  const [enabled, setEnabled] = useState(false)
  const [appId, setAppId] = useState('')
  const [appSecret, setAppSecret] = useState('')
  const [senders, setSenders] = useState('')
  const [chats, setChats] = useState('')
  const [busy, setBusy] = useState(false)
  const [msg, setMsg] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const secretDirtyRef = useRef(false)

  const load = useCallback(async () => {
    const s = await fetchChannelStatus()
    if (!s) {
      setError('加载失败：无法连接后端服务')
      return
    }
    setError(null)
    setStatus(s)
    setEnabled(s.enabled)
    setAppId(s.appId === '***' ? '' : s.appId)
    setSenders(s.allowedSenderIds.join('\n'))
    setChats(s.allowedChatIds.join('\n'))
  }, [])

  useEffect(() => {
    void load()
  }, [load])

  const save = async () => {
    if (busy) return
    setBusy(true)
    const r = await saveChannelConfig({
      enabled,
      appId: appId.trim(),
      appSecret: secretDirtyRef.current ? appSecret : undefined,
      allowedSenderIds: senders.split('\n').map((s) => s.trim()).filter(Boolean),
      allowedChatIds: chats.split('\n').map((s) => s.trim()).filter(Boolean),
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

  return (
    <div className="settings-tab settings-skill">
      <div className="settings-memory__card">
        <div className="settings-memory__head">
          <span className="settings-memory__title">飞书通道</span>
          <span className="settings-memory__meta">
            {status === null
              ? '加载中…'
              : status.running
                ? '已连接（WS 长在线）'
                : status.enabled && status.credsReady
                  ? '已启用但未连接'
                  : '未启用'}
          </span>
        </div>
        <div className="settings-shell__switch-row">
          <button
            type="button"
            role="switch"
            aria-checked={enabled}
            aria-label="飞书通道开关"
            className={`settings-switch ${enabled ? 'settings-switch--on' : ''}`}
            disabled={busy || !status}
            onClick={() => setEnabled((v) => !v)}
          >
            <span className="settings-switch__track">
              <span className="settings-switch__thumb" />
            </span>
          </button>
          <span className="settings-memory__meta">
            启用后用飞书自建应用的 WebSocket 长连接收发消息（无需公网回调）
          </span>
        </div>
        <div className="settings-shell__dir-input">
          <label className="settings-field">
            <input
              placeholder="App ID（cli_ 开头）"
              value={appId}
              onChange={(e) => setAppId(e.target.value)}
            />
          </label>
          <label className="settings-field">
            <input
              placeholder={status?.credsReady ? 'App Secret（留空 = 不修改）' : 'App Secret'}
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
            <textarea
              placeholder={'入站白名单：发送者 open_id，每行一个\n（open_id 在飞书开放平台「通讯录」或消息调试里查看）'}
              value={senders}
              onChange={(e) => setSenders(e.target.value)}
              rows={3}
            />
          </label>
          <label className="settings-field">
            <textarea
              placeholder={'允许的会话 chat_id（p2p 的 chat open_id），每行一个\n留空 = 收到任何消息都不响应'}
              value={chats}
              onChange={(e) => setChats(e.target.value)}
              rows={3}
            />
          </label>
        </div>
        <p className="settings-hint">
          安全面：只在白名单内的发送者 × 会话响应（双命中）；白名单为空 = 全拒。
          渠道会话与本地同一套工具面与确认面——危险命令照常弹确认卡，在本地界面拍板。
        </p>
        <button
          type="button"
          className="settings-btn settings-btn--primary"
          disabled={busy || !status}
          onClick={() => void save()}
        >
          保存并生效
        </button>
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

      {error && <p className="settings-error">{error}</p>}
      {msg && <p className="settings-ok">{msg}</p>}
    </div>
  )
}
