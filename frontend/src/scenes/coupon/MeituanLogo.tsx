import meituanLogo from '../../assets/meituan-logo.png'

/**
 * 美团官方 logo（横幅图截取的黄色圆角方块，自带透明圆角）。
 * 仅用于美团领券场景，侧边栏 HiMate 品牌区仍是 Icon.Logo。
 */
export function MeituanLogo({ size = 22 }: { size?: number }) {
  return (
    <img
      src={meituanLogo}
      width={size}
      height={size}
      alt=""
      draggable={false}
      style={{ flexShrink: 0, verticalAlign: 'middle' }}
    />
  )
}
