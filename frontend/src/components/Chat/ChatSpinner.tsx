/**
 * 聊天处理中指示器（2026-12-19 第五版）：12 点放射涟漪——圆点顺时针依次绽放收缩。
 *
 * 演进史：九宫格方块（CSS geometry 动画）→ 渐变四芒星（SMIL）→ 环形弧线 + 中心脉冲 →
 * 12 点涟漪（师兄指定的 SVG Repo 形态，CSS keyframes 逐点翻成 SMIL 复刻）。
 *
 * 实现要点：
 * - 动画全走 SVG 原生 SMIL（animate），不依赖 CSS——桌面 WebKitGTK 对「CSS 动画
 *   SVG 几何属性（r）」支持参差，SMIL 三端行为一致（延续本文件既有约定）。
 * - 单点节奏：0→10% 绽放到 r=2（加速贝塞尔 0 1 0 1），10%→50% 收缩归零（减速
 *   贝塞尔 .53 0 .61 .73），50%→100% 静默；12 点顺时针 begin 依次错开 0.1s，
 *   周期 1.2s，形成环形涟漪。
 * - 颜色走 currentColor：由容器 color 决定（.message-typing-line 给 --color-primary），
 *   跟随主题主色，亮/暗主题自动适配。
 * - 已知限制：SMIL 不响应 prefers-reduced-motion（CSS media query 管不到 SVG 原生动画），
 *   如需无障碍降级须 JS 检测后条件渲染，当前从简不做。
 *
 * 用于：流式占位（.message-typing-line 独占行）。流式光标另用 BarsSpinner。
 */

/** 12 个圆点的坐标与起始延迟（顺时针，自顶部起每点错开 0.1s） */
const DOTS: Array<{ cx: number; cy: number; begin: number }> = [
  { cx: 12, cy: 3, begin: 0 },
  { cx: 16.5, cy: 4.21, begin: 0.1 },
  { cx: 19.79, cy: 7.5, begin: 0.2 },
  { cx: 21, cy: 12, begin: 0.3 },
  { cx: 19.79, cy: 16.5, begin: 0.4 },
  { cx: 16.5, cy: 19.79, begin: 0.5 },
  { cx: 12, cy: 21, begin: 0.6 },
  { cx: 7.5, cy: 19.79, begin: 0.7 },
  { cx: 4.21, cy: 16.5, begin: 0.8 },
  { cx: 3, cy: 12, begin: 0.9 },
  { cx: 4.21, cy: 7.5, begin: 1 },
  { cx: 7.5, cy: 4.21, begin: 1.1 },
]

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
      viewBox="0 0 24 24"
      fill="none"
      xmlns="http://www.w3.org/2000/svg"
      role="img"
      aria-label="处理中"
    >
      {DOTS.map(({ cx, cy, begin }) => (
        <circle key={`${cx}-${cy}`} cx={cx} cy={cy} r={0} fill="currentColor">
          <animate
            attributeName="r"
            values="0;2;0;0"
            keyTimes="0;0.1;0.5;1"
            calcMode="spline"
            keySplines="0 1 0 1;0.53 0 0.61 0.73;0 0 1 1"
            dur="1.2s"
            begin={`${begin}s`}
            repeatCount="indefinite"
          />
        </circle>
      ))}
    </svg>
  )
}
