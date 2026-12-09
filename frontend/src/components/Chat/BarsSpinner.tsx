/**
 * 三竖条脉冲 spinner（equalizer 风格）：opacity 1→0.2 交错闪烁，负 delay 免冷启动等待。
 * 动画类在 MessageItem.css（.spinner_GmWz/_NuDr/_OlQ0 + bars-pulse keyframes），
 * fill=currentColor —— 颜色跟随调用点容器的 color。
 * 用于：流式光标角标（.streaming-cursor，AI 三角色）、思考行尾部光标。
 */
export default function BarsSpinner({ size = 24, className }: { size?: number; className?: string }) {
  return (
    <svg
      className={`bars-spinner${className ? ` ${className}` : ''}`}
      width={size}
      height={size}
      viewBox="0 0 24 24"
      fill="currentColor"
      xmlns="http://www.w3.org/2000/svg"
      aria-hidden="true"
    >
      <rect className="spinner_GmWz" x="1" y="4" width="6" height="14" />
      <rect className="spinner_GmWz spinner_NuDr" x="9" y="4" width="6" height="14" />
      <rect className="spinner_GmWz spinner_OlQ0" x="17" y="4" width="6" height="14" />
    </svg>
  )
}
