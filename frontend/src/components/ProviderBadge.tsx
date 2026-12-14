import './ProviderBadge.scss';

/** 模型提供商徽章：首字文字 logo（品牌色底 + 白字首字）+ 短名。三处统一复用
 *  （输入框选择器 / 聊天气泡 / 设置页）。color/name 缺省时优雅降级为无 logo 的中性标签。
 *  size="sm" 用于聊天气泡等紧凑场景。 */
export default function ProviderBadge({ name, color, size }: {
  name?: string
  color?: string
  size?: 'sm' | 'md'
}) {
  if (!name) {
    return null
  }
  const first = Array.from(name.trim())[0]?.toUpperCase() ?? ''
  return (
    <em className={`provider-badge provider-badge--${size ?? 'md'}`} data-tip={`提供商：${name}`}>
      {first && (
        <span className="provider-badge__logo" style={color ? { background: color } : undefined} aria-hidden="true">
          {first}
        </span>
      )}
      <span className="provider-badge__name">{name}</span>
    </em>
  )
}
