import { useCallback, useEffect, useState } from 'react'
import type { CouponRecordItem, CouponStatus } from '../../types'
import { fetchCouponRecords, fetchCouponStatus, setCouponEnabled } from '../../api/client'
import { Icon } from '../../components/Chat/Sidebar'

/**
 * 美团领券场景面板（场景中心抽屉内）：
 * 状态总览（总闸/认证态/今日已领）+ 近 15 天记录 + 去聊天领券入口。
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

  /** 去聊天领券：预填输入框（聊天是领券唯一执行入口）。 */
  const goChat = () => {
    window.dispatchEvent(new CustomEvent('quick-prompt', { detail: '帮我领美团券' }))
  }

  if (loading) {
    return <div className="scene-panel"><div className="scene-panel__empty">加载中…</div></div>
  }

  return (
    <div className="scene-panel">
      {/* 总闸行 */}
      <div className="scene-panel__status-row">
        <span className="scene-panel__status-label">美团领券</span>
        <label className="settings-switch">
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
          {/* 认证状态 */}
          <div className="scene-panel__status-row">
            <span className="scene-panel__status-label">账号认证</span>
            <span className="scene-panel__status-value">{authLabel(status)}</span>
          </div>
          {status.authState === 'VERIFY_REQUIRED' && status.redirectUrl && (
            <a className="scene-card__link" href={status.redirectUrl} target="_blank" rel="noreferrer">
              打开安全验证链接
            </a>
          )}

          {/* 今日状态 */}
          <div className="scene-panel__status-row">
            <span className="scene-panel__status-label">今日领券</span>
            <span className={`scene-card__badge ${status.todayClaimed ? 'scene-card__badge--success' : 'scene-card__badge--muted'}`}>
              {status.todayClaimed ? '已领取' : '未领取'}
            </span>
          </div>

          <button type="button" className="scene-card__cta" onClick={goChat}>
            <Icon.Logo /> 去聊天领券
          </button>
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
            <div className="scene-panel__record" key={r.id}>
              <span className="scene-panel__record-date">{r.claimDate}</span>
              <span className="scene-panel__record-name">
                {r.name}
                {r.status === 'FAILED' && r.errorCode ? `（失败：${r.errorCode}）` : ''}
              </span>
              <span className="scene-panel__record-amount">{r.amount || badgeOf(r.status)}</span>
            </div>
          ))
        )}
      </div>
    </div>
  )
}

function authLabel(s: CouponStatus): string {
  if (!s.tokenFileExists) return '未绑定'
  switch (s.authState) {
    case 'AUTHENTICATED': return '已认证'
    case 'SMS_SENT': return `验证码已发送${s.pendingPhoneMasked ? `（${s.pendingPhoneMasked}）` : ''}`
    case 'VERIFY_REQUIRED': return '待安全验证'
    default: return s.tokenFileExists ? '待校验' : '未绑定'
  }
}

function badgeOf(status: CouponRecordItem['status']): string {
  switch (status) {
    case 'SUCCESS': return '成功'
    case 'ALREADY': return '已领'
    default: return '失败'
  }
}
