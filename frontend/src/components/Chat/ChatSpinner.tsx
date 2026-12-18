/**
 * 聊天处理中指示器（2026-12-18 第四版改名）：环形 spinner——外轨道淡圈 + 1/4 弧旋转 + 中心点脉冲。
 *
 * 演进史：九宫格方块（CSS geometry 动画）→ 渐变四芒星（SMIL，useId 防串色）→ 环形 → 改名 ChatSpinner
 * （原名 NineSpinner 是九宫格时代的遗留，与实际形态已完全无关，故正名）。
 *
 * 实现要点：
 * - 动画全走 SVG 原生 SMIL（animateTransform / animate），不依赖 CSS；
 *   弧线旋转用 from/to 带旋转中心 "14 14"，无需 g 包装修正缩放原点。
 * - 颜色走 currentColor：由容器 color 决定（.message-typing-line 给 --color-primary），
 *   跟随主题主色，亮/暗主题自动适配。
 * - 已知限制：SMIL 不响应 prefers-reduced-motion（CSS media query 管不到 SVG 原生动画），
 *   如需无障碍降级须 JS 检测后条件渲染，当前从简不做。
 *
 * 用于：流式占位（.message-typing-line 独占行）。流式光标另用 BarsSpinner。
 */
export default function ChatSpinner({
  size = 28,
  className,
}: {
  size?: string | number
  className?: string
}) {
  return (
    <svg
      className={`chat-spinner${className ? ` ${className}` : ''}`}
      width={size}
      height={size}
      viewBox="0 0 28 28"
      fill="none"
      xmlns="http://www.w3.org/2000/svg"
      role="img"
      aria-label="处理中"
    >
      {/* 外轨道：淡色静止圈，撑出环形轮廓 */}
      <circle cx="14" cy="14" r="10" stroke="currentColor" strokeOpacity="0.16" strokeWidth="1.8" />
      {/* 1/4 弧：绕圆心匀速旋转 */}
      <circle cx="14" cy="14" r="10" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeDasharray="16 48">
        <animateTransform
          attributeName="transform"
          type="rotate"
          from="0 14 14"
          to="360 14 14"
          dur="1.3s"
          repeatCount="indefinite"
        />
      </circle>
      {/* 中心点：半径与透明度同步呼吸 */}
      <circle cx="14" cy="14" r="3.6" fill="currentColor">
        <animate attributeName="r" values="2.6;4.2;2.6" dur="1.3s" repeatCount="indefinite" />
        <animate attributeName="opacity" values="0.5;1;0.5" dur="1.3s" repeatCount="indefinite" />
      </circle>
    </svg>
  )
}
