import './ProviderBadge.css'

/** 模型提供商徽章：品牌色圆点 + 短名。三处统一复用（输入框选择器 / 聊天气泡 / 设置页）。
 *  color/name 缺省时优雅降级为无圆点的中性标签。size="sm" 用于聊天气泡等紧凑场景。
 */
export default function ProviderBadge({ name, color, size }: {
  name?: string
  color?: string
  size?: 'sm' | 'md'
}) {
  if (!name) {
    return null
  }
  return (
    <em className={`provider-badge provider-badge--${size ?? 'md'}`} data-tip={`提供商：${name}`}>
      {color && <i className="provider-badge__dot" style={{ background: color }} aria-hidden="true" />}
      <span className="provider-badge__name">{name}</span>
    </em>
  )
}
