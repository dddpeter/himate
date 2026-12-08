import type { ScenePayload } from '../../types'
import { MeituanLogo } from './MeituanLogo'

/**
 * 美团券消息内卡片（PLAN-MEITUAN-COUPON M5）。
 *
 * <p>按信封 type 渲染七种变体：claimed（已领取票据卡）/ already（今日已领）/
 * failed（失败原因）/ auth_needed（待认证 CTA）/ sms_sent / verify_required（安全验证链接）/
 * auth_ok / records（记录列表）。数据只来自信封 data，不重复请求后端。
 */
export default function CouponCard({ scene }: { scene: ScenePayload }) {
  const data = scene.data ?? {}
  switch (scene.type) {
    case 'coupon.claimed':
      return (
        <div className="scene-card scene-card--coupon">
          <div className="scene-card__head">
            <span className="scene-card__title"><MeituanLogo /> 美团外卖券</span>
            <span className="scene-card__badge scene-card__badge--success">
              {data.status === 'again' ? '今日已确认' : '领取成功'}
            </span>
          </div>
          <TicketList items={data.items} />
        </div>
      )
    case 'coupon.already':
      return (
        <div className="scene-card scene-card--coupon">
          <div className="scene-card__head">
            <span className="scene-card__title"><MeituanLogo /> 美团外卖券</span>
            <span className="scene-card__badge scene-card__badge--info">今日已领取</span>
          </div>
          <TicketList items={data.items} />
          <div className="scene-card__hint">每天只有一次领券机会，明天再来吧～</div>
        </div>
      )
    case 'coupon.failed':
      return (
        <div className="scene-card scene-card--coupon">
          <div className="scene-card__head">
            <span className="scene-card__title"><MeituanLogo /> 美团外卖券</span>
            <span className="scene-card__badge scene-card__badge--danger">领取失败</span>
          </div>
          <div className="scene-card__hint scene-card__hint--error">
            {str(data.reason) || '领券没有成功，请稍后再试'}
          </div>
        </div>
      )
    case 'coupon.auth_needed':
      return (
        <div className="scene-card scene-card--coupon">
          <div className="scene-card__head">
            <span className="scene-card__title"><MeituanLogo /> 美团账号</span>
            <span className="scene-card__badge scene-card__badge--warn">
              {data.expired ? '登录已失效' : '未绑定'}
            </span>
          </div>
          <div className="scene-card__hint">
            绑定后就能直接说「帮我领美团券」了。手机号只保存在本机。
          </div>
          <button
            type="button"
            className="scene-card__cta"
            onClick={() => window.dispatchEvent(new CustomEvent('quick-prompt', {
              detail: '我要绑定美团账号，我的手机号是 ',
            }))}
          >
            填写手机号开始绑定
          </button>
        </div>
      )
    case 'coupon.sms_sent':
      return (
        <div className="scene-card scene-card--coupon">
          <div className="scene-card__head">
            <span className="scene-card__title"><MeituanLogo /> 验证码已发送</span>
            <span className="scene-card__badge scene-card__badge--info">等待验证</span>
          </div>
          <div className="scene-card__hint">
            验证码已发送到 {str(data.phoneMasked) || '你的手机'}，请回复短信中的验证码完成登录。
          </div>
        </div>
      )
    case 'coupon.verify_required':
      return (
        <div className="scene-card scene-card--coupon">
          <div className="scene-card__head">
            <span className="scene-card__title"><MeituanLogo /> 安全验证</span>
            <span className="scene-card__badge scene-card__badge--warn">需要确认</span>
          </div>
          <div className="scene-card__hint">美团要求先完成一次安全验证，请在浏览器打开：</div>
          <a className="scene-card__link" href={str(data.redirectUrl)} target="_blank" rel="noreferrer">
            {str(data.redirectUrl)}
          </a>
          <div className="scene-card__hint">完成后回复「继续」。</div>
        </div>
      )
    case 'coupon.auth_ok':
      return (
        <div className="scene-card scene-card--coupon">
          <div className="scene-card__head">
            <span className="scene-card__title"><MeituanLogo /> 美团账号</span>
            <span className="scene-card__badge scene-card__badge--success">绑定成功</span>
          </div>
          <div className="scene-card__hint">现在可以直接说「帮我领美团券」了。</div>
        </div>
      )
    case 'coupon.records':
      return (
        <div className="scene-card scene-card--coupon">
          <div className="scene-card__head">
            <span className="scene-card__title"><MeituanLogo /> 领券记录</span>
            <span className="scene-card__badge scene-card__badge--muted">历史</span>
          </div>
          <TicketList items={data.items} />
        </div>
      )
    default:
      return (
        <div className="scene-card scene-card--unknown">
          <span className="scene-card__badge scene-card__badge--muted">美团券</span>
          <span className="scene-card__unknown-type">{scene.type}</span>
        </div>
      )
  }
}

/** 票据列表（面额大字 accent 渐变 + 名称 + 使用条件/有效期 + 使用链接；空列表显示占位）。
 *  数据对齐后端 couponsJson（format_coupon 结构：name/amount/useCondition/validStart/validEnd/jumpUrl）。 */
function TicketList({ items }: { items: unknown }) {
  const list = Array.isArray(items) ? items : []
  if (list.length === 0) {
    return <div className="scene-card__hint">（暂无券明细）</div>
  }
  return (
    <div className="scene-tickets">
      {list.map((raw, i) => {
        const it = (raw ?? {}) as Record<string, unknown>
        const amount = str(it.amount)
        const jumpUrl = str(it.jumpUrl)
        const condition = str(it.useCondition)
        const validStart = str(it.validStart)
        const validEnd = str(it.validEnd)
        const validity = validStart && validEnd
          ? `${shortDate(validStart)} - ${shortDate(validEnd)}`
          : shortDate(validEnd || validStart)
        const fullValidity = validStart && validEnd ? `${validStart} 至 ${validEnd}` : (validEnd || validStart)
        return (
          <div className="scene-ticket" key={i}>
            <span className="scene-ticket__amount">{amount ? `¥${amount}` : '—'}</span>
            <span className="scene-ticket__meta">
              <span className="scene-ticket__name" data-tip={str(it.name)}>{str(it.name) || '未知券'}</span>
              {condition && (
                <span className="scene-ticket__cond" data-tip={condition}>{condition}</span>
              )}
              {validity && (
                <span className="scene-ticket__expiry" data-tip={fullValidity ? `有效期 ${fullValidity}` : ''}>
                  有效期 {validity}
                </span>
              )}
              {jumpUrl && (
                <a className="scene-card__link scene-ticket__link" href={jumpUrl} target="_blank" rel="noreferrer">立即使用</a>
              )}
            </span>
          </div>
        )
      })}
    </div>
  )
}

function str(v: unknown): string {
  return typeof v === 'string' ? v : ''
}

/** 紧凑日期：2026-12-05 → 12.05（非标准格式原样返回）。 */
function shortDate(d: string): string {
  const m = /^\d{4}-(\d{2})-(\d{2})$/.exec(d)
  return m ? `${m[1]}.${m[2]}` : d
}
