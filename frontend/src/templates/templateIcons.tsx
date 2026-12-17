/**
 * 内置提示词模板图标渲染器：icon 字段存语义键（ASCII 字符串），命中即渲染
 * 16px lucide 风格 SVG（currentColor 跟随主题）；未命中的值（用户自定义图标文本）
 * 原样展示，向后兼容旧数据与自由编辑。默认兜底键为 pin（图钉）。
 */
import type { ReactNode } from 'react'

const svg = (children: ReactNode) => (
  <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
    {children}
  </svg>
)

const ICONS: Record<string, ReactNode> = {
  /** 深度调研 */
  telescope: svg(<><polygon points="2.5 8.5 9 3.5 13.5 9.5 7 14" /><line x1="10" y1="12.5" x2="7.5" y2="21" /><line x1="10" y1="12.5" x2="14" y2="21" /><line x1="9" y1="16" x2="5" y2="14.5" /></>),
  /** PPT 生成：屏幕 + 支架 + 柱状示意 */
  presentation: svg(<><rect x="3" y="4" width="18" height="11" rx="2" /><line x1="8" y1="12" x2="8" y2="10" /><line x1="12" y1="12" x2="12" y2="8" /><line x1="16" y1="12" x2="16" y2="11" /><line x1="12" y1="15" x2="12" y2="18" /><polyline points="8 21 12 18 16 21" /></>),
  /** 图片生成 */
  image: svg(<><rect x="3" y="3" width="18" height="18" rx="2" /><circle cx="9" cy="9" r="2" /><path d="m21 15-3.086-3.086a2 2 0 0 0-2.828 0L6 21" /></>),
  /** 文档问答 */
  'file-text': svg(<><path d="M15 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z" /><path d="M15 2v6h6" /><path d="M10 9H8" /><path d="M16 13H8" /><path d="M16 17H8" /></>),
  /** 语音合成：扬声器 + 声波 */
  'volume-2': svg(<><polygon points="11 5 6 9 3 9 3 15 6 15 11 19 11 5" /><path d="M15.54 8.46a5 5 0 0 1 0 7.07" /><path d="M19.07 4.93a10 10 0 0 1 0 14.14" /></>),
  /** 项目上下文 */
  folder: svg(<path d="M22 19a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h5l2 3h9a2 2 0 0 1 2 2z" />),
  /** 仓库初始化 */
  wrench: svg(<path d="M14.7 6.3a1 1 0 0 0 0 1.4l1.6 1.6a1 1 0 0 0 1.4 0l3.77-3.77a6 6 0 0 1-7.94 7.94l-6.91 6.91a2.12 2.12 0 0 1-3-3l6.91-6.91a6 6 0 0 1 7.94-7.94l-3.76 3.76z" />),
  /** 技能导航 */
  compass: svg(<><circle cx="12" cy="12" r="10" /><polygon points="16.24 7.76 14.12 14.12 7.76 16.24 9.88 9.88" /></>),
  /** 需求拷问·落档 */
  flame: svg(<path d="M8.5 14.5A2.5 2.5 0 0 0 11 12c0-1.38-.5-2-1-3-1.072-2.143-.224-4.054 2-6 .5 2.5 2 4.9 4 6.5 2 1.6 3 3.5 3 5.5a7 7 0 1 1-14 0c0-1.153.433-2.294 1-3a2.5 2.5 0 0 0 2.5 2.5z" />),
  /** 转规格说明：文件 + 对勾 */
  'file-check': svg(<><path d="M15 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z" /><path d="M15 2v6h6" /><path d="m9 15 2 2 4-4" /></>),
  /** 拆工单 */
  ticket: svg(<><path d="M2 9a3 3 0 0 1 0 6v2a2 2 0 0 0 2 2h16a2 2 0 0 0 2-2v-2a3 3 0 0 1 0-6V7a2 2 0 0 0-2-2H4a2 2 0 0 0-2 2Z" /><path d="M13 5v2" /><path d="M13 11v2" /><path d="M13 17v2" /></>),
  /** 规格落地 */
  code: svg(<><polyline points="16 18 22 12 16 6" /><polyline points="8 6 2 12 8 18" /></>),
  /** 代码审查：放大镜内代码尖括号 */
  'search-code': svg(<><circle cx="11" cy="11" r="8" /><line x1="21" y1="21" x2="16.65" y2="16.65" /><path d="m9 9-2 2 2 2" /><path d="m13 9 2 2-2 2" /></>),
  /** 大任务地图 */
  map: svg(<><path d="M14.106 5.553a2 2 0 0 0 1.788 0l3.659-1.83A1 1 0 0 1 21 4.619v12.764a1 1 0 0 1-.553.894l-4.553 2.277a2 2 0 0 1-1.788 0l-4.212-2.106a2 2 0 0 0-1.788 0l-3.659 1.83A1 1 0 0 1 3 19.381V6.618a1 1 0 0 1 .553-.894l4.553-2.277a2 2 0 0 1 1.788 0z" /><line x1="15" y1="5.764" x2="15" y2="20.764" /><line x1="9" y1="3.236" x2="9" y2="18.236" /></>),
  /** 快速原型：验证假设的瞬时一击 */
  zap: svg(<polygon points="13 2 3 14 12 14 11 22 21 10 12 10 13 2" />),
  /** 有据调研：一手来源 */
  'book-open': svg(<><path d="M2 3h6a4 4 0 0 1 4 4v14a3 3 0 0 0-3-3H2z" /><path d="M22 3h-6a4 4 0 0 0-4 4v14a3 3 0 0 1 3-3h7z" /></>),
  /** 架构体检 */
  landmark: svg(<><line x1="3" y1="22" x2="21" y2="22" /><line x1="6" y1="18" x2="6" y2="11" /><line x1="10" y1="18" x2="10" y2="11" /><line x1="14" y1="18" x2="14" y2="11" /><line x1="18" y1="18" x2="18" y2="11" /><polygon points="12 2 20 7 4 7" /></>),
  /** 系统化排错 */
  bug: svg(<><path d="M12 8a4 4 0 0 1 4 4v4a4 4 0 0 1-8 0v-4a4 4 0 0 1 4-4z" /><path d="M8 12H5" /><path d="M8 16H5" /><path d="M16 12h3" /><path d="M16 16h3" /><path d="m9.5 5.5-1.5-2" /><path d="m14.5 5.5 1.5-2" /></>),
  /** 解决合并冲突 */
  'git-merge': svg(<><circle cx="18" cy="18" r="3" /><circle cx="6" cy="6" r="3" /><path d="M6 21V9a9 9 0 0 0 9 9" /></>),
  /** 工单分流：漏斗 */
  filter: svg(<polygon points="22 3 2 3 10 12.46 10 19 14 21 14 12.46 22 3" />),
  /** 设置向导：魔杖 + 星点 */
  wand: svg(<><path d="m21.64 3.64-1.28-1.28a1.21 1.21 0 0 0-1.72 0L2.36 18.64a1.21 1.21 0 0 0 0 1.72l1.28 1.28a1.2 1.2 0 0 0 1.72 0L21.64 5.36a1.2 1.2 0 0 0 0-1.72Z" /><path d="m14 7 3 3" /><path d="M5 6v4" /><path d="M19 14v4" /><path d="M10 2v2" /><path d="M7 8H3" /><path d="M21 16h-4" /><path d="M11 3H9" /></>),
  /** 需求拷问：问号圈 */
  'help-circle': svg(<><circle cx="12" cy="12" r="10" /><path d="M9.09 9a3 3 0 0 1 5.83 1c0 2-3 3-3 3" /><path d="M12 17h.01" /></>),
  /** 交接：双向箭头 */
  'arrows-left-right': svg(<><path d="m16 3 4 4-4 4" /><path d="M20 7H4" /><path d="m8 21-4-4 4-4" /><path d="M4 17h16" /></>),
  /** 转问卷 */
  'clipboard-list': svg(<><rect x="8" y="2" width="8" height="4" rx="1" /><path d="M16 4h2a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2h2" /><path d="M12 11h4" /><path d="M12 16h4" /><path d="M8 11h.01" /><path d="M8 16h.01" /></>),
  /** 持续学习 */
  'graduation-cap': svg(<><path d="M21.42 10.922a1 1 0 0 0-.019-1.838L12.83 5.18a2 2 0 0 0-1.66 0L2.6 9.08a1 1 0 0 0 0 1.832l8.57 3.908a2 2 0 0 0 1.66 0z" /><path d="M22 10v6" /><path d="M6 12.5V16a6 3 0 0 0 12 0v-3.5" /></>),
  /** 说人话：对话气泡 */
  'message-circle': svg(<path d="M7.9 20A9 9 0 1 0 4 16.1L2 22Z" />),
  /** 写给 agent 的文档 */
  'pen-line': svg(<><path d="M12 20h9" /><path d="M16.376 3.622a1 1 0 0 1 3.002 3.002L7.368 18.635a2 2 0 0 1-.855.506l-2.872.818.818-2.872a2 2 0 0 1 .506-.854z" /></>),
  /** 深模块设计：层叠 */
  layers: svg(<><polygon points="12 2 2 7 12 12 22 7 12 2" /><polyline points="2 17 12 22 22 17" /><polyline points="2 12 12 17 22 12" /></>),
  /** 领域建模：术语书 */
  'book-text': svg(<><path d="M4 19.5v-15A2.5 2.5 0 0 1 6.5 2H20v20H6.5a2.5 2.5 0 0 1 0-5H20" /><path d="M9 8h6" /><path d="M9 12h6" /></>),
  /** 拷问流程：压力表 */
  gauge: svg(<><path d="m12 14 4-4" /><path d="M3.34 19a10 10 0 1 1 17.32 0" /></>),
  /** 测试驱动：锥形瓶 */
  'flask-conical': svg(<><path d="M10 2v7.31" /><path d="M14 9.3V2" /><path d="M8.5 2h7" /><path d="M14 9.3a6.5 6.5 0 1 1-4 0" /><path d="M5.52 16h12.96" /></>),
  /** 默认兜底：图钉 */
  pin: svg(<><path d="M12 17v5" /><path d="M9 10.76a2 2 0 0 1-1.11 1.79l-1.78.9A2 2 0 0 0 5 15.24V16a1 1 0 0 0 1 1h12a1 1 0 0 0 1-1v-.76a2 2 0 0 0-1.11-1.79l-1.78-.9A2 2 0 0 1 15 10.76V7a1 1 0 0 1 1-1 2 2 0 0 0 0-4H8a2 2 0 0 0 0 4 1 1 0 0 1 1 1z" /></>),
}

export const TEMPLATE_ICON_KEYS = Object.keys(ICONS)

/** 语义键 → SVG；未命中（用户自定义图标文本）原样返回。 */
export function TemplateIcon({ icon }: { icon: string }): ReactNode {
  return ICONS[icon] ?? icon
}
