import React from 'react'
import { createRoot } from 'react-dom/client'
import '../../src/index.css'
import '../../src/scenes/scenes.css'
import SceneCard from '../../src/scenes/SceneCard'

const tickets = {
  type: 'coupon.claimed',
  data: {
    items: [
      { name: '外卖满 20 减 8 神券', amount: '8', useCondition: '满 20 元可用，限外卖订单', validStart: '2026-12-05', validEnd: '2026-12-12', jumpUrl: 'https://i.meituan.com/x' },
      { name: '外卖满 30 减 12', amount: '12', useCondition: '满 30 元可用', validStart: '2026-12-05', validEnd: '2026-12-09' },
      { name: '饮品 6 元无门槛', amount: '6', useCondition: '无门槛，限饮品', validStart: '2026-12-05', validEnd: '2026-12-06' },
    ],
  },
}
const records = [
  { d: '2026-12-05', s: '成功', a: '¥8', n: '外卖满 20 减 8 神券', tone: 'success' },
  { d: '2026-12-04', s: '成功', a: '¥12', n: '外卖满 30 减 12', tone: 'success' },
  { d: '2026-12-04', s: '已领', a: '¥6', n: '饮品 6 元无门槛', tone: 'info' },
  { d: '2026-12-03', s: '失败', a: '—', n: '外卖满 20 减 8', tone: 'danger', err: 'CODE_EXPIRED' },
  { d: '2026-12-02', s: '成功', a: '¥5', n: '拼好饭 5 元券', tone: 'success' },
  { d: '2026-12-01', s: '成功', a: '¥10', n: '商超满 40 减 10', tone: 'success' },
  { d: '2026-11-30', s: '已领', a: '¥7', n: '早餐 7 元券', tone: 'info' },
]

function Demo() {
  return (
    <div style={{ background: 'var(--color-bg)', minHeight: '100vh', padding: 18, width: 700 }}>
      <div className="message-item__main" style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
        <div style={{ marginLeft: 46, fontSize: 11, color: 'var(--color-muted)' }}>聊天消息列（700px 容器）</div>
        <div style={{ marginLeft: 46 }}><SceneCard scene={tickets as any} /></div>
        <div style={{ marginLeft: 46 }}>
          <SceneCard scene={{ type: 'coupon.already', data: { items: tickets.data.items.slice(0, 2) } } as any} />
        </div>
        <div style={{ marginLeft: 46 }}>
          <SceneCard scene={{ type: 'coupon.auth_needed', data: { expired: true } } as any} />
        </div>
        <div style={{ marginLeft: 46, marginTop: 10, fontSize: 11, color: 'var(--color-muted)' }}>场景中心面板（560px 抽屉）</div>
        <div style={{ marginLeft: 46, width: 540, padding: 14, background: 'var(--color-bg)', border: '1px solid var(--color-border)', borderRadius: 12 }}>
          <div className="scene-panel scene-panel--coupon">
            <div className="scene-hero">
              <div>
                <div className="scene-hero__title">美团领券
                  <span className="scene-card__badge scene-card__badge--success">已认证</span>
                </div>
                <div className="scene-hero__sub">已开启 · 聊天触发执行</div>
              </div>
            </div>
            <div className="scene-stats">
              <div className="scene-stat"><span className="scene-stat__label">今日领券</span><span className="scene-stat__value"><span className="scene-card__badge scene-card__badge--success">已领取</span></span></div>
              <div className="scene-stat"><span className="scene-stat__label">近 15 天记录</span><span className="scene-stat__value">7 条</span></div>
            </div>
            <button type="button" className="scene-card__cta">去聊天领券</button>
            <div className="scene-panel__status-row">
              <span className="scene-panel__status-label">领券记录（近 15 天）</span>
              <span className="scene-card__badge scene-card__badge--muted">7 条</span>
            </div>
            <div className="scene-panel__records">
              {records.map((r, i) => (
                <div className={`scene-panel__record scene-panel__record--${r.tone}`} key={i}>
                  <div className="scene-panel__record-head">
                    <span className="scene-panel__record-date">{r.d}</span>
                    <span className="scene-panel__record-flag">{r.s}</span>
                  </div>
                  <div className="scene-panel__record-amount">{r.a}</div>
                  <div className="scene-panel__record-name">{r.n}</div>
                  {r.err && <div className="scene-panel__record-err">{r.err}</div>}
                </div>
              ))}
            </div>
          </div>
        </div>
      </div>
    </div>
  )
}

createRoot(document.getElementById('root')!).render(<Demo />)
