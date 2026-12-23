/** HiMate 主题调色板：与 index.scss 的 `[data-theme]` 块一一对应的颜色槽位。 */

export type ThemeId =
  | 'dark-klein' | 'dark-warm' | 'dark-green' | 'dark-pink' | 'dark-purple'
  | 'light-klein' | 'light-warm' | 'light-green' | 'light-pink' | 'light-purple'

/**
 * 一套调色板的颜色槽位。
 *
 * 只收录「重染会改动」的槽位——中性色（bg / surface / text / border）刻意
 * 不在其中：它们读起来是应用的表面，不是品牌。跟着 accent 一起旋转会让每套
 * 主题变成单色水洗。这与 retint 的设计前提一致。
 */
export interface ThemePalette {
  /** accent 种子本身 */
  primary: string
  /** 承载 accent 的派生槽位：换种子时跟着走 */
  primaryHover: string
  primaryDark: string
  icon: string
  iconHover: string
  roleUser: string
  /** 动效主色（HiMate 里叫 cyan，实际是主题的次强调色） */
  cyan: string
  /** 三角配色：accent +120° / +240° */
  triadA: string
  triadB: string
  /** accent +180° */
  complement: string
  /** 语义色：默认不跟 accent 走（见 harmonize） */
  roleAi: string
  roleTool: string
  /** 混合槽位：由种子按固定比例向背景混出 */
  primaryLight: string
  primaryLighter: string
  cyanSoft: string
  userBubble: string
}

/** 一套主题：亮/暗两套调色板 + 重染所需的背景基准 */
export interface Theme {
  id: ThemeId
  label: string
  /** 该主题是暗色还是亮色（决定对比度校正方向） */
  dark: boolean
  /** 对比度校正的基准面：accent 要在它上面可读 */
  surface: string
  colors: ThemePalette
}

/** 重染结果：只含被改动的槽位，便于按需写回 CSS 变量 */
export type RetintResult = Partial<ThemePalette>
