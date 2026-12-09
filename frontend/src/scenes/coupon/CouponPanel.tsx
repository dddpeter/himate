import { useCallback, useEffect, useState } from 'react'
import type { CouponRecordItem, CouponStatus } from '../../types'
import { fetchCouponRecords, fetchCouponStatus, setCouponEnabled } from '../../api/client'
import { useChatStore } from '../../stores/chatStore'
import { useUiStore } from '../../stores/uiStore'
import { MeituanLogo } from './MeituanLogo'

/**
 * 美团领券场景面板（场景中心详情页内，v1.5 美化）：
 * hero（名称 + 认证徽章 + 总闸开关）+ 统计磁贴（今日/记录数）+ 近 15 天记录 + 去聊天入口。
 *
 * <p>开关写 PUT /coupon/enabled（后端 ShellSettings 同款运行时生效，无需重建 assistant）；
 * 认证引导不在面板做表单——登录只能用户在聊天里主动发起（技能 Critical Rule #12），
 * 面板按钮只是把引导话术预填进输入框。
 */
export default function CouponPanel() {
  const [status, setStatus] = useState<CouponStatus | null>(null)
  const [records, setRecords] = useState<CouponRecordItem[]>([])
  const [loading, setLoading] = useState(true)
  const [busy, setBusy] = useState(false)
  const [msg, setMsg] = useState('')

  const refresh = useCallback(async () => {
    const [s, r] = await Promise.all([fetchCouponStatus(), fetchCouponRecords(15)])
    setStatus(s)
    setRecords(r)
    setLoading(false)
  }, [])

  useEffect(() => {
    void refresh()
  }, [refresh])

  const toggleEnabled = async () => {
    if (!status) return
    setBusy(true)
    setMsg('')
    const r = await setCouponEnabled(!status.enabled)
    setBusy(false)
    if (!r.ok) {
      setMsg(r.error ?? '切换失败')
      return
    }
    await refresh()
  }

  /**
   * 去聊天领券：新建会话并切回聊天视图，再预填话术（聊天是领券唯一执行入口）。
   * 场景中心是独立页面、InputArea 未挂载，quick-prompt 事件须等视图切换挂载后再发。
   */
  const goChat = () => {
    useChatStore.getState().newSession()
    useUiStore.getState().setView('chat')
    setTimeout(() => {
      window.dispatchEvent(new CustomEvent('quick-prompt', { detail: '帮我领美团券' }))
    }, 0)
  }

  if (loading) {
    return <div className="scene-panel scene-panel--coupon"><div className="scene-panel__empty">加载中…</div></div>
  }

  const authBadge = authLabel(status)

  return (
    <div className="scene-panel scene-panel--coupon">
      {/* hero：名称 + 认证徽章 + 总闸 */}
      <div className="scene-hero">
        <div>
          <div className="scene-hero__title">
            <MeituanLogo /> 美团领券
            <span className={`scene-card__badge scene-card__badge--${authTone(status)}`}>{authBadge}</span>
          </div>
          <div className="scene-hero__sub">
            {status?.enabled ? '已开启 · 聊天触发执行' : '总闸关闭 · 开启后可聊天领券'}
          </div>
        </div>
        <label className="settings-switch" data-tip="领券总闸">
          <input
            type="checkbox"
            checked={!!status?.enabled}
            disabled={busy}
            onChange={toggleEnabled}
          />
          <span />
        </label>
      </div>
      {msg && <div className="settings-error">{msg}</div>}

      {status?.enabled ? (
        <>
          {/* 统计磁贴：今日领券磁贴内右侧放「去聊天领券」主入口 */}
          <div className="scene-stats">
            <div className="scene-stat scene-stat--with-cta">
              <div className="scene-stat__row">
                <div className="scene-stat__col">
                  <span className="scene-stat__label">今日领券</span>
                  <span className={`scene-stat__value scene-card__badge scene-card__badge--${status.todayClaimed ? 'success' : 'muted'}`}>
                    {status.todayClaimed ? '已领取' : '未领取'}
                  </span>
                </div>
                <button type="button" className="scene-card__cta scene-panel__go-chat" onClick={goChat}>
                  <MeituanLogo /> 去聊天领券
                </button>
              </div>
            </div>
            <div className="scene-stat">
              <span className="scene-stat__label">近 15 天记录</span>
              <span className="scene-stat__value">{records.length} 条</span>
            </div>
          </div>
          <div className="scene-panel__hint">
            每账号每天只发一个领券码，由聊天触发执行；也可以直接对 HiMate 说「帮我领美团券」。
          </div>
        </>
      ) : (
        <div className="scene-panel__hint">
          开启后，对 HiMate 说「帮我领美团券」即可触发领券。首次使用需要绑定美团账号（手机号仅存本机）。
        </div>
      )}

      {/* 近 15 天记录 */}
      <div className="scene-panel__status-row">
        <span className="scene-panel__status-label">领券记录（近 15 天）</span>
        <span className="scene-card__badge scene-card__badge--muted">{records.length} 条</span>
      </div>
      <div className="scene-panel__records">
        {records.length === 0 ? (
          <div className="scene-panel__empty">还没有领过券</div>
        ) : (
          records.map((r) => (
            <div className={`scene-panel__record scene-panel__record--${recordTone(r.status)}`} key={r.id}>
              <div className="scene-panel__record-head">
                <span className="scene-panel__record-date">{r.claimDate}</span>
                <span className="scene-panel__record-flag">{badgeOf(r.status)}</span>
              </div>
              <div className="scene-panel__record-amount">{r.amount ? `¥${r.amount}` : '—'}</div>
              <div className="scene-panel__record-name" data-tip={r.name}>{r.name}</div>
              {r.status === 'FAILED' && r.errorCode && (
                <div className="scene-panel__record-err" data-tip={r.errorCode}>{r.errorCode}</div>
              )}
            </div>
          ))
        )}
      </div>

      {/* （「去聊天领券」已上移至「今日领券」磁贴行内，2026-12-09） */}
    </div>
  )
}

function authLabel(s: CouponStatus | null): string {
  if (!s) return '检测中'
  if (!s.tokenFileExists) return '未绑定'
  switch (s.authState) {
    case 'AUTHENTICATED': return '已认证'
    case 'SMS_SENT': return `验证码已发送${s.pendingPhoneMasked ? `（${s.pendingPhoneMasked}）` : ''}`
    case 'VERIFY_REQUIRED': return '待安全验证'
    default: return '待校验'
  }
}

function authTone(s: CouponStatus | null): 'success' | 'warn' | 'info' | 'muted' {
  if (!s) return 'muted'
  if (!s.tokenFileExists) return 'warn'
  switch (s.authState) {
    case 'AUTHENTICATED': return 'success'
    case 'SMS_SENT': return 'info'
    case 'VERIFY_REQUIRED': return 'warn'
    default: return 'muted'
  }
}

function badgeOf(status: CouponRecordItem['status']): string {
  switch (status) {
    case 'SUCCESS': return '成功'
    case 'ALREADY': return '已领'
    default: return '失败'
  }
}

function recordTone(status: CouponRecordItem['status']): 'success' | 'info' | 'danger' | 'muted' {
  switch (status) {
    case 'SUCCESS': return 'success'
    case 'ALREADY': return 'info'
    case 'FAILED': return 'danger'
    default: return 'muted'
  }
}
