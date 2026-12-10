/**
 * 九宫格方块脉冲 spinner（SVG 几何动画：x/y/width/height 走 CSS）。
 * 动画与配色规则在 MessageItem.css（.spinner_* 类 + spinner-* keyframes + .nine-spinner），
 * rect fill=currentColor —— 颜色跟随调用点容器的 color。
 * 用于：流式占位（.message-typing 内，AI 三角色）。流式光标已换 BarsSpinner（三竖条）。
 */
export default function NineSpinner({ size = '1em', className }: { size?: string | number; className?: string }) {
  return (
    <svg
      className={`nine-spinner${className ? ` ${className}` : ''}`}
      width={size}
      height={size}
      viewBox="0 0 24 24"
      fill="currentColor"
      xmlns="http://www.w3.org/2000/svg"
      aria-hidden="true"
    >
      <rect className="spinner_zWVm" x="1" y="1" width="7.33" height="7.33" />
      <rect className="spinner_gfyD" x="8.33" y="1" width="7.33" height="7.33" />
      <rect className="spinner_T5JJ" x="1" y="8.33" width="7.33" height="7.33" />
      <rect className="spinner_E3Wz" x="15.66" y="1" width="7.33" height="7.33" />
      <rect className="spinner_g2vs" x="8.33" y="8.33" width="7.33" height="7.33" />
      <rect className="spinner_ctYB" x="1" y="15.66" width="7.33" height="7.33" />
      <rect className="spinner_BDNj" x="15.66" y="8.33" width="7.33" height="7.33" />
      <rect className="spinner_rCw3" x="8.33" y="15.66" width="7.33" height="7.33" />
      <rect className="spinner_Rszm" x="15.66" y="15.66" width="7.33" height="7.33" />
    </svg>
  )
}
