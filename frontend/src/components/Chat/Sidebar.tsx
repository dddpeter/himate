import { useCallback, useEffect, memo, useReducer, useMemo, useRef, useState } from 'react'
import { useShallow } from 'zustand/react/shallow'
import { useChatStore, getSessionMessageStats, visibleActiveStreams, type SessionMeta } from '../../stores/chatStore'
import { useUiStore, SIDEBAR_WIDTH_MAX, SIDEBAR_WIDTH_MIN } from '../../stores/uiStore'
import { health, fetchAppVersion, compactSession, type ProjectDto, getConfig, putConfig } from '../../api/client'
import { sortSessionsByCreated } from '../../utils/sessionOrder'
import { attentionSessionIds, hidesAttentionFromGroups } from './attentionGroup'
import ProjectDialog from './ProjectDialog'
import AboutDialog from './AboutDialog'
import './Sidebar.scss';
// 新会话按钮图标：coworker 设计稿 SVG（fill=currentColor，可吃主题色）
import newSessionIcon from '../../assets/icon-new-session.svg?raw'
// 新建项目按钮图标：文件夹+加号专属图形（stroke=currentColor，跟主题色）
import projectAddIcon from '../../assets/icon-project-add.svg?raw'

/** 相对时间：刚刚 / n 分钟前 / n 小时前 / 昨天 / n 天前 / M/D */
function relTime(ts: number): string {
  const mins = Math.floor((Date.now() - ts) / 60_000)
  if (mins < 1) return '刚刚'
  if (mins < 60) return `${mins} 分钟前`
  const hours = Math.floor(mins / 60)
  if (hours < 24) return `${hours} 小时前`
  const days = Math.floor(hours / 24)
  if (days === 1) return '昨天'
  if (days < 7) return `${days} 天前`
  return new Date(ts).toLocaleDateString('zh-CN', { month: 'numeric', day: 'numeric' })
}

/** 距上次收尾的间隔（会话行行尾）：刚刚 / n 秒前 / n 分钟前 / n 小时前 / n 天前 / n 月前 / 超过 1 年 */
function agoText(ts: number, now: number = Date.now()): string {
  const s = Math.max(0, Math.floor((now - ts) / 1000))
  if (s < 10) return '刚刚'
  if (s < 60) return `${s} 秒前`
  const m = Math.floor(s / 60)
  if (m < 60) return `${m} 分钟前`
  const h = Math.floor(m / 60)
  if (h < 24) return `${h} 小时前`
  const d = Math.floor(h / 24)
  if (d < 30) return `${d} 天前`
  const mo = Math.floor(d / 30)
  if (mo < 12) return `${mo} 月前`
  return '超过 1 年'
}

/** 会话行尾的创建至今间隔：自带 30s 自计时——SessionRow 是 memo，props 不变时不会因时间流逝重渲染 */
function SessionAgo({ ts }: { ts: number }) {
  const [, tick] = useReducer((n: number) => n + 1, 0)
  useEffect(() => {
    const t = setInterval(tick, 30_000)
    return () => clearInterval(t)
  }, [])
  return <span className="sidebar__session-ago">{agoText(ts)}</span>
}

/** 绝对时间（tooltip 创建时间用）：12/05 14:30 */
function fmtDateTime(ts: number): string {
  return new Date(ts).toLocaleString('zh-CN', { month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit' })
}

/** 会话行 tooltip（\n 分行，原生 title 多行显示）：标题 / 归属+条数 / 最近消息预览 / 更新+创建时间 */
function sessionTooltip(s: SessionMeta, projectName?: string): string {
  const { count, lastPreview } = getSessionMessageStats(s.id)
  const lines = [
    s.title,
    `${projectName ? `项目：${projectName}` : '未分组'} · ${count} 条消息`,
    lastPreview ? `最近：${lastPreview}` : '',
    `创建：${relTime(s.createdAt ?? s.updatedAt)}${s.createdAt ? ` · ${fmtDateTime(s.createdAt)}` : ''}`,
  ]
  return lines.filter(Boolean).join('\n')
}

/** 会话状态指示器：三态常驻占位（条件渲染会让标题左右跳动）。
 *  loading=环形轨道 + 缺口弧线旋转（ring spinner）；
 *  done=成功勾（--color-success 主题色，静态）——本轮对话完成后的稳定终态；
 *  空闲=不显示。切换只动 opacity/类名，位置不跳。
 *  位置（2026-12-19）：固定在标题之前，与上级项目组头的 folder icon 同一 14px 槽位；
 *  行尾原位置改放「距上次收尾」间隔（SessionAgo），悬停让位给 ⋯ 的行为不变。 */
function LiveIndicator({ on, done }: { on: boolean; done?: boolean }) {
  return (
    <svg
      className={`sidebar__session-live ${on ? 'sidebar__session-live--on' : ''} ${done && !on ? 'sidebar__session-live--done' : ''}`}
      width="14"
      height="14"
      viewBox="0 0 24 24"
      fill="none"
      aria-hidden="true"
    >
      {/* 成功勾：终态专用（与 loading 互斥渲染） */}
      {done && !on ? (
        <path
          className="sidebar__session-done-check"
          d="M5 12.5l4.5 4.5L19 7.5"
          stroke="var(--color-success)"
          strokeWidth="2.4"
          strokeLinecap="round"
          strokeLinejoin="round"
        />
      ) : (
        <>
          {/* 底环：淡色轨道 */}
          <path
            d="M12,1A11,11,0,1,0,23,12,11,11,0,0,0,12,1Zm0,19a8,8,0,1,1,8-8A8,8,0,0,1,12,20Z"
            fill="currentColor"
            opacity="0.25"
          />
          {/* 旋转弧：缺口光弧 */}
          <path
            className="sidebar__session-live-arc"
            d="M10.14,1.16a11,11,0,0,0-9,8.92A1.59,1.59,0,0,0,2.46,12,1.52,1.52,0,0,0,4.11,10.7a8,8,0,0,1,6.66-6.61A1.42,1.42,0,0,0,12,2.69h0A1.57,1.57,0,0,0,10.14,1.16Z"
            fill="currentColor"
          />
        </>
      )}
    </svg>
  )
}

/** 极简线性图标 (遵循 UI/UX 规范: 不用 emoji 作结构图标)。 */
const Icon = {
  /** 会话操作溢出菜单（lucide ellipsis）——四动作收纳后行尾唯一入口 */
  Dots: () => (
    <svg width="14" height="14" viewBox="0 0 24 24" fill="currentColor" stroke="none">
      <circle cx="5" cy="12" r="1.8" /><circle cx="12" cy="12" r="1.8" /><circle cx="19" cy="12" r="1.8" />
    </svg>
  ),
  /** 新会话：coworker 设计稿聊天气泡 SVG（fill=currentColor），rail 态也用它 */
  NewChat: () => (
    <span
      className="icon-new-session"
      style={{ display: 'inline-flex', width: '1em', height: '1em' }}
      // 设计稿 SVG 无内边距，直接注入；颜色随按钮主题色（currentColor）
      dangerouslySetInnerHTML={{ __html: newSessionIcon }}
    />
  ),
  /** 项目归档（lucide archive：箱体+盖板）——与已有 Archive 图标同形，项目分组复用 */
  ArchiveBox: () => (
    <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <rect x="2" y="3" width="20" height="5" rx="1" /><path d="M4 8v11a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8" /><path d="M10 12h4" />
    </svg>
  ),
  Plus: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <line x1="12" y1="5" x2="12" y2="19" /><line x1="5" y1="12" x2="19" y2="12" />
    </svg>
  ),
  Search: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <circle cx="11" cy="11" r="8" /><line x1="21" y1="21" x2="16.65" y2="16.65" />
    </svg>
  ),
  Image: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <rect x="3" y="3" width="18" height="18" rx="2" /><circle cx="8.5" cy="8.5" r="1.5" /><path d="M21 15l-5-5L5 21" />
    </svg>
  ),
  Slides: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <rect x="3" y="4" width="18" height="12" rx="2" /><line x1="12" y1="16" x2="12" y2="20" /><line x1="8" y1="20" x2="16" y2="20" />
    </svg>
  ),
  Doc: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z" /><polyline points="14 2 14 8 20 8" />
    </svg>
  ),
  Paperclip: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <path d="M21.44 11.05l-9.19 9.19a6 6 0 0 1-8.49-8.49l9.19-9.19a4 4 0 0 1 5.66 5.66l-9.2 9.19a2 2 0 0 1-2.83-2.83l8.49-8.48" />
    </svg>
  ),
  Chat: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <path d="M21 15a2 2 0 0 1-2 2H7l-4 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2z" />
    </svg>
  ),
  Logo: () => (
    <svg width="22" height="22" viewBox="0 0 24 24" fill="none">
      <rect width="24" height="24" rx="6" fill="#FA6125" />
      <path d="M7.4 5 H16.6 Q19.8 5 19.8 8.2 V12.4 Q19.8 15.6 16.6 15.6 H16.3 L16.3 17.9 L13.6 15.6 H7.4 Q4.2 15.6 4.2 12.4 V8.2 Q4.2 5 7.4 5 Z" fill="#fff" />
      <rect x="6.9" y="7.6" width="2.1" height="6" rx="0.6" fill="#F43F2E" />
      <rect x="11.1" y="7.6" width="2.1" height="6" rx="0.6" fill="#F43F2E" />
      <rect x="6.9" y="9.55" width="6.3" height="2.1" rx="0.6" fill="#F43F2E" />
      <rect x="15" y="9.9" width="2.1" height="3.7" rx="0.6" fill="#F43F2E" />
      <circle cx="16.05" cy="8.3" r="1.15" fill="#FFA51E" />
    </svg>
  ),
  Scenes: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <polygon points="13 2 3 14 12 14 11 22 21 10 12 10 13 2" />
    </svg>
  ),
  /** 键盘：快捷键入口 */
  Keyboard: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <rect x="2" y="6" width="20" height="12" rx="2" />
      <path d="M6 10h.01M10 10h.01M14 10h.01M18 10h.01M8 14h8" />
    </svg>
  ),
  /** 用量统计（lucide chart-column-big）：三根竖柱代表 token/调用/耗时三维度 */
  Stats: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <path d="M3 3v18h18" /><rect x="8" y="10" width="3" height="8" rx="0.5" /><rect x="14" y="6" width="3" height="12" rx="0.5" />
    </svg>
  ),
  Ticket: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <path d="M2 9a3 3 0 0 1 0 6v2a2 2 0 0 0 2 2h16a2 2 0 0 0 2-2v-2a3 3 0 0 1 0-6V7a2 2 0 0 0-2-2H4a2 2 0 0 0-2 2Z" />
      <path d="M13 5v2" /><path d="M13 11v2" /><path d="M13 17v2" />
    </svg>
  ),
  /** 开发快捷动作（lucide git-branch）：分支+提交点 */
  Git: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <line x1="6" y1="3" x2="6" y2="15" /><circle cx="18" cy="6" r="3" /><circle cx="6" cy="18" r="3" />
      <path d="M18 9a9 9 0 0 1-9 9" />
    </svg>
  ),
  /** 开发快捷动作（lucide terminal）：终端窗口提示符 */
  Terminal: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <polyline points="4 17 10 11 4 5" /><line x1="12" y1="19" x2="20" y2="19" />
    </svg>
  ),
  /** 设置（lucide settings 齿轮）：宽栏品牌区尾部 / rail 态底部入口 */
  Settings: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <circle cx="12" cy="12" r="3" />
      <path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 1 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 1 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 1 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9a1.65 1.65 0 0 0 1.51 1H21a2 2 0 1 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z" />
    </svg>
  ),
  /* ---- 设置页分类图标（lucide 线性，16px，跟文字色） ---- */
  /** 微调滑杆：常规组 / 界面 */
  Sliders: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <line x1="21" y1="4" x2="14" y2="4" /><line x1="10" y1="4" x2="3" y2="4" /><line x1="21" y1="12" x2="12" y2="12" /><line x1="8" y1="12" x2="3" y2="12" /><line x1="21" y1="20" x2="16" y2="20" /><line x1="12" y1="20" x2="3" y2="20" /><line x1="14" y1="2" x2="14" y2="6" /><line x1="8" y1="10" x2="8" y2="14" /><line x1="16" y1="18" x2="16" y2="22" />
    </svg>
  ),
  /** 立方体：模型 */
  Box: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <path d="M21 8a2 2 0 0 0-1-1.73l-7-4a2 2 0 0 0-2 0l-7 4A2 2 0 0 0 3 8v8a2 2 0 0 0 1 1.73l7 4a2 2 0 0 0 2 0l7-4A2 2 0 0 0 21 16Z" /><path d="m3.3 7 8.7 5 8.7-5" /><path d="M12 22V12" />
    </svg>
  ),
  /** 摊开的书：记忆 */
  BookOpen: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <path d="M12 7v14" /><path d="M3 18a1 1 0 0 1-1-1V4a1 1 0 0 1 1-1h5a4 4 0 0 1 4 4 4 4 0 0 1 4-4h5a1 1 0 0 1 1 1v13a1 1 0 0 1-1 1h-6a3 3 0 0 0-3 3 3 3 0 0 0-3-3z" />
    </svg>
  ),
  /** 插头：能力组 / MCP */
  Plug: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <path d="M12 22v-5" /><path d="M9 8V2" /><path d="M15 8V2" /><path d="M18 8v5a4 4 0 0 1-4 4h-4a4 4 0 0 1-4-4V8Z" />
    </svg>
  ),
  /** 星芒：Skill */
  Sparkles: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <path d="M9.937 15.5A2 2 0 0 0 8.5 14.063l-6.135-1.582a.5.5 0 0 1 0-.962L8.5 9.936A2 2 0 0 0 9.937 8.5l1.582-6.135a.5.5 0 0 1 .963 0L14.063 8.5A2 2 0 0 0 15.5 9.937l6.135 1.581a.5.5 0 0 1 0 .964L15.5 14.063a2 2 0 0 0-1.437 1.437l-1.582 6.135a.5.5 0 0 1-.963 0z" /><path d="M20 3v4" /><path d="M22 5h-4" /><path d="M4 17v2" /><path d="M5 18H3" />
    </svg>
  ),
  /** 钩环：Hooks */
  Webhook: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <path d="M18 16.98h-5.99c-1.1 0-1.95.94-2.48 1.9A4 4 0 0 1 2 17c.01-.7.2-1.4.57-2" /><path d="m6 17 3.13-5.78c.53-.97.1-2.18-.5-3.1a4 4 0 1 1 6.89-4.02" /><path d="M12 6l3.13 5.73C15.66 12.7 16.9 13 18 13a4 4 0 0 1 0 8" />
    </svg>
  ),
  /** 纸飞机：渠道 */
  Send: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <path d="M14.536 21.686a.5.5 0 0 0 .937-.024l6.5-19a.496.496 0 0 0-.635-.635l-19 6.5a.5.5 0 0 0-.024.937l7.93 3.18a2 2 0 0 1 1.112 1.11z" /><path d="m21.854 2.147-10.94 10.939" />
    </svg>
  ),
  /** 时钟：定时任务 */
  Clock: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <circle cx="12" cy="12" r="10" /><polyline points="12 6 12 12 16 14" />
    </svg>
  ),
  /** 沙漏：消息排队中 */
  Hourglass: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <path d="M5 22h14" /><path d="M5 2h14" /><path d="M17 22v-4.172a2 2 0 0 0-.586-1.414L12 12l-4.414 4.414A2 2 0 0 0 7 17.828V22" /><path d="M7 2v4.172a2 2 0 0 0 .586 1.414L12 12l4.414-4.414A2 2 0 0 0 17 6.172V2" />
    </svg>
  ),
  /** 活动脉冲（lucide activity）：侧栏「进行中」分区头——运行中/待看的会话聚合 */
  Activity: () => (
    <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <path d="M22 12h-4l-3 9L9 3l-3 9H2" />
    </svg>
  ),
  /** 地球：联网 */
  Globe: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <circle cx="12" cy="12" r="10" /><path d="M12 2a14.5 14.5 0 0 0 0 20 14.5 14.5 0 0 0 0-20" /><path d="M2 12h20" />
    </svg>
  ),
  /** 胶片：媒体 */
  Film: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <rect x="2" y="2" width="20" height="20" rx="2.18" /><path d="M7 2v20" /><path d="M17 2v20" /><path d="M2 12h20" /><path d="M2 7h5" /><path d="M2 17h5" /><path d="M17 17h5" /><path d="M17 7h5" />
    </svg>
  ),
  /** 机架：系统组 / 运行环境 */
  Server: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <rect x="2" y="2" width="20" height="8" rx="2" /><rect x="2" y="14" width="20" height="8" rx="2" /><line x1="6" y1="6" x2="6.01" y2="6" /><line x1="6" y1="18" x2="6.01" y2="18" />
    </svg>
  ),
  /** 机器人（lucide bot）：Agent 设置 */
  Bot: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <path d="M12 8V4H8" /><rect width="16" height="12" x="4" y="8" rx="2" /><path d="M2 14h2" /><path d="M20 14h2" /><path d="M15 13v2" /><path d="M9 13v2" />
    </svg>
  ),
  /** 分享节点：连接组 */
  Share: () => (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <circle cx="18" cy="5" r="3" /><circle cx="6" cy="12" r="3" /><circle cx="18" cy="19" r="3" /><line x1="8.59" y1="13.51" x2="15.42" y2="17.49" /><line x1="15.41" y1="6.51" x2="8.59" y2="10.49" />
    </svg>
  ),
  /** 项目分区头（lucide layers）：层叠表示一个项目聚合多个工作目录 */
  Folder: () => (
    <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <polygon points="12 2 2 7 12 12 22 7 12 2" />
      <polyline points="2 17 12 22 22 17" />
      <polyline points="2 12 12 17 22 12" />
    </svg>
  ),
  /** 项目条目（lucide folder）：与顶部分区头的 layers 区分——分区头是「一组」，条目是一个具体项目 */
  Project: () => (
    <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <path d="M22 19a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h5l2 3h9a2 2 0 0 1 2 2z" />
    </svg>
  ),
  /** 未分组 / 历史会话分区头（lucide inbox）：与项目 Folder 区分，收容未归档会话 */
  Inbox: () => (
    <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <polyline points="22 12 16 12 14 15 10 15 8 12 2 12" />
      <path d="M5.45 5.11 2 12v6a2 2 0 0 0 2 2h16a2 2 0 0 0 2-2v-6l-3.45-6.89A2 2 0 0 0 16.76 4H7.24a2 2 0 0 0-1.79 1.11z" />
    </svg>
  ),
  Archive: () => (
    <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <rect x="2" y="4" width="20" height="5" rx="1" /><path d="M4 9v10a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V9" /><line x1="10" y1="13" x2="14" y2="13" />
    </svg>
  ),
  Restore: () => (
    <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <path d="M3 12a9 9 0 1 0 3-6.7L3 8" /><path d="M3 3v5h5" />
    </svg>
  ),
  Chevron: () => (
    <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <polyline points="6 9 12 15 18 9" />
    </svg>
  ),
  Pencil: () => (
    <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <path d="M17 3a2.828 2.828 0 1 1 4 4L7.5 20.5 2 22l1.5-5.5L17 3z" />
    </svg>
  ),
  Compress: () => (
    <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <line x1="12" y1="3" x2="12" y2="8" /><polyline points="9 5.5 12 8.5 15 5.5" />
      <line x1="12" y1="21" x2="12" y2="16" /><polyline points="9 18.5 12 15.5 15 18.5" />
      <line x1="8" y1="12" x2="16" y2="12" />
    </svg>
  ),
  Move: () => (
    <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <polyline points="9 18 15 12 9 6" transform="rotate(-90 12 12)" />
    </svg>
  ),
  /** 置顶（lucide pin）：菜单项与置顶分区头共用（14px，与 Archive/Restore 同规格） */
  Pin: () => (
    <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <path d="M12 17v5" /><path d="M9 10.76a2 2 0 0 1-1.11 1.79l-1.78.9A2 2 0 0 0 5 15.24V16a1 1 0 0 0 1 1h12a1 1 0 0 0 1-1v-.76a2 2 0 0 0-1.11-1.79l-1.78-.9A2 2 0 0 1 15 10.76V7a1 1 0 0 1 1-1 2 2 0 0 0 0-4H8a2 2 0 0 0 0 4 1 1 0 0 1 1 1z" />
    </svg>
  ),
  /** 技能/能力注入（lucide zap）：闪电，技能 chip 与回合过程技能行共用 */
  Zap: () => (
    <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <polygon points="13 2 3 14 12 14 11 22 21 10 12 10 13 2" />
    </svg>
  ),
  /** 警告（lucide triangle-alert）：错误提示条、执行失败状态共用 */
  AlertTriangle: () => (
    <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <path d="m21.73 18-8-14a2 2 0 0 0-3.48 0l-8 14A2 2 0 0 0 4 21h16a2 2 0 0 0 1.73-3" />
      <path d="M12 9v4" /><path d="M12 17h.01" />
    </svg>
  ),
  /** 文件（lucide file-text）：文件类型标识 */
  FileText: () => (
    <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <path d="M15 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z" />
      <path d="M15 2v6h6" /><path d="M10 9H8" /><path d="M16 13H8" /><path d="M16 17H8" />
    </svg>
  ),
  /** 下载（lucide download）：目录清单行的悬浮下载入口 */
  Download: () => (
    <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4" /><polyline points="7 10 12 15 17 10" /><line x1="12" y1="15" x2="12" y2="3" />
    </svg>
  ),
  /** 对勾（lucide check）：完成态、勾选项共用 */
  Check: () => (
    <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <path d="M20 6 9 17l-5-5" />
    </svg>
  ),
  /** 关闭/移除（lucide x）：各对话框与行内移除按钮共用 */
  X: () => (
    <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <path d="M18 6 6 18" /><path d="m6 6 12 12" />
    </svg>
  ),
  /** 展开箭头（lucide chevron-down）：可折叠区域收起态；CSS rotate 90° 即得右向 */
  ChevronDown: () => (
    <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <path d="m6 9 6 6 6-6" />
    </svg>
  ),
  /** 收起箭头（lucide chevron-right）：可折叠区域展开态 */
  ChevronRight: () => (
    <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <path d="m9 18 6-6-6-6" />
    </svg>
  ),
  /** 圆圈对勾（lucide circle-check）：任务卡完成徽标 */
  CheckCircle: () => (
    <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <circle cx="12" cy="12" r="10" /><path d="m9 12 2 2 4-4" />
    </svg>
  ),
  /** 进行中（自绘 half-circle）：圆环右半填充 */
  HalfCircle: () => (
    <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <circle cx="12" cy="12" r="9" /><path d="M12 3a9 9 0 0 1 0 18z" fill="currentColor" stroke="none" />
    </svg>
  ),
  /** 加载中（lucide loader-circle）：配合 animation: spin 作进行中指示 */
  Loader: () => (
    <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <path d="M21 12a9 9 0 1 1-6.219-8.56" />
    </svg>
  ),
  /** 空圈（lucide circle）：未开始状态 */
  Circle: () => (
    <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <circle cx="12" cy="12" r="9" />
    </svg>
  ),
  /** 状态点（实心圆）：健康/在线指示 */
  CircleFilled: () => (
    <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <circle cx="12" cy="12" r="6" fill="currentColor" stroke="none" />
    </svg>
  ),
  /** 停靠切换（自绘 dock）：左半实右半空的双栏矩形 */
  DockPanel: () => (
    <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <rect x="3" y="4" width="18" height="16" rx="2" /><rect x="13" y="4" width="8" height="16" rx="1" fill="currentColor" stroke="none" />
    </svg>
  ),
  /** 布局切换（lucide layout-grid 简化四格） */
  GridSquare: () => (
    <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
      <rect x="3" y="3" width="7" height="7" rx="1" /><rect x="14" y="3" width="7" height="7" rx="1" />
      <rect x="3" y="14" width="7" height="7" rx="1" /><rect x="14" y="14" width="7" height="7" rx="1" />
    </svg>
  ),
}

export interface QuickAction {
  key: string
  label: string
  prompt: string
  icon: React.ReactNode
}

/** 快捷动作（渲染在输入框上方，供 InputArea 复用）。 */
export const QUICK_ACTIONS: QuickAction[] = [
  { key: 'doc', label: '文档', prompt: '请分析这份文档', icon: <Icon.Doc /> },
  { key: 'research', label: '调研', prompt: '帮我调研一下 2026 年 AI Agent 的发展趋势', icon: <Icon.Search /> },
  { key: 'image', label: '画图', prompt: '帮我画一只在月球上的猫', icon: <Icon.Image /> },
  { key: 'ppt', label: 'PPT', prompt: '帮我生成一份关于产品发布的 PPT 大纲', icon: <Icon.Slides /> },
  { key: 'coupon', label: '领美团券', prompt: '帮我领美团券', icon: <Icon.Ticket /> },
  // 开发常用（师兄日常：git 操作、构建验证、测试）。刻意不套同一副模具——句式、长度、
  // 侧重点各不相同，一眼分得出是哪个动作，用起来才不像复制粘贴。
  // 跨项目通用性分两种处理：① git 类命令（status/diff）任何项目都一样，直接写死；
  // ② 真正依赖项目上下文的（构建命令、启动方式、测试分级）才落到「按项目约定」兜底——
  //    不写死具体命令/端口/脚本，先读项目约定文档（AGENTS.md/README，会话归属项目时自动注入）
  //    与构建清单再执行；无项目会话时模型会如实告知缺上下文
  { key: 'commit', label: '提交代码', prompt: '提交改动：git status 看清哪些是本次任务的、哪些是别人并行开发的，只提自己的，按主题拆开提交', icon: <Icon.Git /> },
  { key: 'build', label: '构建验证', prompt: '用项目约定的构建命令构建一遍，失败就把首条报错贴给我', icon: <Icon.Terminal /> },
  { key: 'dev-env', label: '起开发环境', prompt: '按项目约定把开发环境跑起来，起完探一下健康检查，告诉我访问地址', icon: <Icon.Terminal /> },
  { key: 'diff', label: '看改动', prompt: 'git status 加 git diff，看工作区现在改了什么', icon: <Icon.Git /> },
  { key: 'tests', label: '跑单测', prompt: '跑测试，只跑这次改动影响得到的那几个，挂了说首个失败原因', icon: <Icon.Terminal /> },
]

interface SidebarProps {
  /** 窄屏覆盖层的完全隐藏态（历史语义，独立于桌面 rail） */
  collapsed: boolean
  /** 桌面窄侧栏（icon 栏）：只留 logo/新会话/场景中心，会话列表收起 */
  rail?: boolean
  /** rail 态点击 logo 展开 */
  onExpand?: () => void
  onToggle?: () => void
  /** 是否允许拖拽调宽（窄屏覆盖层不给：那里固定 260px，拉了也没意义） */
  resizable?: boolean
}

/** 项目分区折叠状态的 localStorage 键 */
const PROJECT_COLLAPSE_KEY = 'sidebar-project-collapsed'

/** 侧栏的聊天导向动作（新建/切换会话）完成后通知 ChatWindow 切回聊天视图
 *  （场景中心页面化后，主区可能停在场景页，不导航用户会以为点了没反应） */
const goChat = () => useUiStore.getState().setView('chat')

/**
 * 会话行（项目内 / 未分组共用）：memo 隔离——sidebar 对 store 全订阅，流式 delta
 * 每 token 都触发整树重渲染；行 props 收成原始值 + 稳定回调后，非目标行浅比较
 * 相等即跳过重渲染，长列表下流式期间不再整栏重画（2026-12-10 卡顿治理）。
 */
interface SessionRowProps {
  session: SessionMeta
  active: boolean
  live: boolean
  done: boolean
  /** 归属项目名（tooltip 用）；未分组为 undefined */
  projectName?: string
  /** 行内重命名中的输入值；null = 未在重命名 */
  renamingValue: string | null
  /** 本行的 ⋯ 操作菜单是否打开（按钮常显高亮；菜单本体在 Sidebar 根级渲染，宽栏/rail 浮层共用） */
  menuOpen: boolean
  onSwitch: (id: string) => void
  onActionsOpen: (id: string, top: number, right: number) => void
  onRenameInput: (id: string, value: string) => void
  onRenameSubmit: (id: string, title: string) => void
  onRenameCancel: () => void
}

const SessionRow = memo(function SessionRow({
  session: s, active, live, done, projectName, renamingValue, menuOpen,
  onSwitch, onActionsOpen, onRenameInput, onRenameSubmit, onRenameCancel,
}: SessionRowProps) {
  return (
    <div
      data-session-id={s.id}
      className={`sidebar__session ${active ? 'sidebar__session--active' : ''} ${menuOpen ? 'sidebar__session--menu-open' : ''}`}
    >
      {renamingValue !== null ? (
        <input
          className="sidebar__session-rename"
          autoFocus
          aria-label="重命名会话"
          value={renamingValue}
          onChange={(e) => onRenameInput(s.id, e.target.value)}
          onBlur={() => onRenameSubmit(s.id, renamingValue)}
          onKeyDown={(e) => {
            if (e.key === 'Enter') {
              onRenameSubmit(s.id, renamingValue)
            } else if (e.key === 'Escape') {
              onRenameCancel()
            }
          }}
        />
      ) : (
        <button
          type="button"
          className="sidebar__session-btn"
          onClick={() => onSwitch(s.id)}
          data-tip={sessionTooltip(s, projectName)}
        >
          <span className="sidebar__session-title-wrap">
            <LiveIndicator on={live} done={done} />
            <span className="sidebar__session-title">{s.title}</span>
          </span>
        </button>
      )}
      {/* 行尾（原 loading 位）：会话创建至今的间隔（不再随访问/改名/发消息变化）；绝对定位不进标题文字流 */}
      <SessionAgo ts={s.createdAt ?? s.updatedAt} />
      {!renamingValue && (
        /* 行尾唯一入口 ⋯：打开根级操作菜单（重命名/移动/压缩/归档+确认态）。
           hover / 菜单打开 / 键盘聚焦时显形，占掉标题尾部 loading 的位置（2026-12-12） */
        <button
          type="button"
          className="sidebar__session-del sidebar__session-more"
          onClick={(e) => {
            const rect = (e.currentTarget as HTMLElement).getBoundingClientRect()
            const top = Math.min(rect.bottom + 4, window.innerHeight - 160)
            const right = Math.max(4, window.innerWidth - rect.right + 4)
            onActionsOpen(s.id, top, right)
          }}
          data-tip="会话操作"
        >
          <Icon.Dots />
        </button>
      )}
    </div>
  )
})

/** 已归档会话行（宽栏已归档分区/浮层归档组共用）：恢复入口，点击也可直接打开聊；同 memo 理由 */
interface ArchivedRowProps {
  session: SessionMeta
  projectName?: string
  onSwitch: (id: string) => void
  onRestore: (id: string) => void
}

const ArchivedRow = memo(function ArchivedRow({ session: s, projectName, onSwitch, onRestore }: ArchivedRowProps) {
  return (
    <div className="sidebar__session sidebar__session--archived">
      <button
        type="button"
        className="sidebar__session-btn"
        onClick={() => onSwitch(s.id)}
        data-tip={`${sessionTooltip(s, projectName)}\n（已归档，点击打开）`}
      >
        <span className="sidebar__session-title-wrap">
          <span className="sidebar__session-title">{s.title}</span>
        </span>
      </button>
      <button
        type="button"
        className="sidebar__session-del"
        onClick={() => onRestore(s.id)}
        data-tip="恢复会话"
      >
        <Icon.Restore />
      </button>
    </div>
  )
})

/** rail 浮层会话行（历史/项目子级/归档三态共用）：独立 memo，流式期间非目标行跳过重渲染。
 *  非归档行的行尾是 ⋯ 操作菜单入口（与宽栏共用根级菜单——rail 态此前只能归档，
 *  重命名/移动/压缩无入口，2026-12-11 补齐）；归档行保持恢复直按 */
interface RailSessionRowProps {
  session: SessionMeta
  active: boolean
  live: boolean
  done: boolean
  tip: string
  variant?: 'normal' | 'sub' | 'archived'
  /** 行内重命名中的输入值；null = 未在重命名 */
  renamingValue: string | null
  /** 本行的 ⋯ 操作菜单是否打开（按钮高亮） */
  menuOpen: boolean
  onSwitch: (id: string) => void
  onActionsOpen: (id: string, top: number, right: number) => void
  onRestore: (id: string) => void
  onRenameInput: (id: string, value: string) => void
  onRenameSubmit: (id: string, title: string) => void
  onRenameCancel: () => void
}

const RailSessionRow = memo(function RailSessionRow({
  session: s, active, live, done, tip, variant = 'normal',
  renamingValue, menuOpen, onSwitch, onActionsOpen, onRestore,
  onRenameInput, onRenameSubmit, onRenameCancel,
}: RailSessionRowProps) {
  const cls = variant === 'normal'
    ? `sidebar__flyout-item ${active ? 'sidebar__flyout-item--active' : ''}`
    : `sidebar__flyout-item sidebar__flyout-item--${variant} ${active ? 'sidebar__flyout-item--active' : ''}`
  return (
    <div className={cls}>
      {renamingValue !== null ? (
        <input
          className="sidebar__session-rename sidebar__flyout-rename"
          autoFocus
          aria-label="重命名会话"
          value={renamingValue}
          onChange={(e) => onRenameInput(s.id, e.target.value)}
          onBlur={() => onRenameSubmit(s.id, renamingValue)}
          onKeyDown={(e) => {
            if (e.key === 'Enter') {
              onRenameSubmit(s.id, renamingValue)
            } else if (e.key === 'Escape') {
              onRenameCancel()
            }
          }}
        />
      ) : (
        <button type="button" className="sidebar__flyout-main-btn" onClick={() => onSwitch(s.id)} data-tip={tip}>
          <span className="sidebar__flyout-main">
            <span className="sidebar__flyout-title">
              {variant !== 'archived' && <LiveIndicator on={live} done={done} />}
              <span className="sidebar__flyout-title-text">{s.title}</span>
              {variant !== 'archived' && <SessionAgo ts={s.createdAt ?? s.updatedAt} />}
            </span>
          </span>
        </button>
      )}
      {variant === 'archived' ? (
        <button type="button" className="sidebar__flyout-act" onClick={() => onRestore(s.id)} data-tip="恢复会话">
          <Icon.Restore />
        </button>
      ) : renamingValue === null && (
        <button
          type="button"
          className={`sidebar__flyout-act ${menuOpen ? 'sidebar__flyout-act--open' : ''}`}
          onClick={(e) => {
            const rect = (e.currentTarget as HTMLElement).getBoundingClientRect()
            const top = Math.min(rect.bottom + 4, window.innerHeight - 200)
            const right = Math.max(4, window.innerWidth - rect.right + 4)
            onActionsOpen(s.id, top, right)
          }}
          data-tip="会话操作"
        >
          <Icon.Dots />
        </button>
      )}
    </div>
  )
})

/** 未分组分区在折叠集合中的哨兵 id：与项目共用同一套持久化与折叠交互 */
const UNGROUPED_ID = '__ungrouped__'
/** 置顶分区在折叠集合中的哨兵 id（同上） */
const PINNED_ID = '__pinned__'
/** 已归档分区在折叠集合中的哨兵 id（同上） */
const ARCHIVED_ID = '__archived__'
/** 已归档项目分组在折叠集合中的哨兵 id（同上） */
const ARCHIVED_PROJECTS_ID = '__archived_projects__'
/** 「进行中」分区在折叠集合中的哨兵 id（同上）：运行中 + 完成未读的会话单独成组 */
const ATTENTION_ID = '__attention__'
/** 飞书渠道会话分区在折叠集合中的哨兵 id（来源会话单独成组） */
const FEISHU_ID = '__feishu__'
/** A2A 会话分区在折叠集合中的哨兵 id（同上） */
const A2A_ID = '__a2a__'
/** 顶层「项目」分区折叠态（一级）：与各项目自己的折叠态互不影响 */
const PROJECTS_SECTION_ID = '__projects_section__'
/** 每个分组（项目/未分组）直接显示的最近会话数：其余进「更早会话」折叠区 */
const RECENT_VISIBLE = 5
/** 分组「更早会话」折叠区在折叠集合中的键（前缀避免与项目 id/哨兵 id 撞车） */
const olderKeyOf = (groupId: string) => `older:${groupId}`
/** 「更早会话」展开态的 app_config 持久化键（存 JSON 数组：各分组的 older:* 键） */
const OLDER_EXPANDED_KEY = 'sidebar.olderExpanded'
/** 服务端 app_config 持久化键：项目/分区折叠态（olderExpanded 同款通道，真源在服务端） */
const COLLAPSE_SERVER_KEY = 'sidebar.collapsedProjects'
function readCollapsedProjects(): Set<string> {
  try {
    const raw = localStorage.getItem(PROJECT_COLLAPSE_KEY)
    // older:* 键已解耦为纯内存默认收起态（刷新后必须自动收起），历史落盘数据一律丢弃
    return new Set(raw ? (JSON.parse(raw) as string[]).filter((k) => !k.startsWith('older:')) : [])
  } catch {
    return new Set()
  }
}

/** 左侧边栏: 品牌区 + 新会话 + 项目分组会话列表 + 场景中心 + 底部；rail 态收成 64px icon 栏。 */
export default function Sidebar({ collapsed, rail, onExpand, resizable = false }: SidebarProps) {
  // 逐字段 selector（rerender-derived-state）：messages 逐 token 变化不该重渲染侧栏——
  // 这里每次重渲染都要 O(n) 分组排序，流式期间纯白跑。动作引用稳定，shallow 合并一条。
  const sessionId = useChatStore((s) => s.sessionId)
  const sessions = useChatStore((s) => s.sessions)
  const busySessions = useChatStore((s) => s.busySessions)
  const streamingSessions = useChatStore((s) => s.streamingSessions)
  const activeStreams = useChatStore((s) => s.activeStreams)
  const dismissedStreams = useChatStore((s) => s.dismissedStreams)
  const projects = useChatStore((s) => s.projects)
  const archivedProjects = useChatStore((s) => s.archivedProjects)
  const draft = useChatStore((s) => s.draft)
  const { newSession, switchSession, archiveSession, restoreSession, loadProjects, archiveProject, restoreProject, assignSession, renameSession, togglePinned } = useChatStore(
    useShallow((s) => ({
      newSession: s.newSession, switchSession: s.switchSession, archiveSession: s.archiveSession,
      restoreSession: s.restoreSession, loadProjects: s.loadProjects, archiveProject: s.archiveProject,
      restoreProject: s.restoreProject, assignSession: s.assignSession, renameSession: s.renameSession,
      togglePinned: s.togglePinned,
    })),
  )
  const [online, setOnline] = useState<boolean | null>(null)
  /** 后端应用版本（侧边栏底部展示 + 关于弹窗入口）；取不到时不显示假版本 */
  const [appVersion, setAppVersion] = useState<string | null>(null)
  const [aboutOpen, setAboutOpen] = useState(false)
  // 手动压缩记忆：进行中的会话 id + 瞬时结果提示（2.5s 自动消退）
  const [compactBusyId, setCompactBusyId] = useState<string | null>(null)
  const [compactHint, setCompactHint] = useState<{ id: string; text: string; ok: boolean } | null>(null)
  const [collapsedProjects, setCollapsedProjects] = useState<Set<string>>(readCollapsedProjects)
  /** 服务端水合前用户已手动切换过 → 服务端旧值（读请求发出时刻之前的快照）不得覆盖本地 */
  const collapseDirtyRef = useRef(false)
  // 服务端水合：项目/分区折叠态以 app_config 为持久真源（localStorage 随桌面壳端口漂移
  // 换 origin 整库清空，18089/18090/33933 三库并存实证）；localStorage 仅为首帧缓存
  useEffect(() => {
    let mounted = true
    void (async () => {
      const raw = await getConfig(COLLAPSE_SERVER_KEY)
      if (!mounted || collapseDirtyRef.current || !raw) return
      try {
        const keys = JSON.parse(raw) as unknown
        if (Array.isArray(keys)) {
          setCollapsedProjects(new Set(keys.filter((k): k is string => typeof k === 'string')))
        }
      } catch { /* 服务端脏数据保持本地缓存值 */ }
    })()
    return () => { mounted = false }
  }, [])
  /** 更早会话展开态（持久化）：展开/收起刷新后保持一致；获取不到持久化值时默认收起 */
  const [autoExpandedOlder, setAutoExpandedOlder] = useState<Set<string>>(() => new Set())
  /** 挂载期读回完成前，persist effect 不写回，避免把后端旧值清空 */
  const olderLoadedRef = useRef(false)

  // 组件挂载时从后端读取更早会话展开态持久化值
  useEffect(() => {
    let mounted = true
    void (async () => {
      const raw = await getConfig(OLDER_EXPANDED_KEY)
      if (!mounted) return
      if (raw) {
        try {
          const keys = JSON.parse(raw) as string[]
          setAutoExpandedOlder(new Set(keys.filter((k) => typeof k === 'string')))
        } catch {
          // 解析失败保持默认空集（收起）
        }
      }
      olderLoadedRef.current = true
    })()
    return () => { mounted = false }
  }, [])

  // 更早会话展开态变化时持久化到后端（读回完成前不写，防首帧空集盖掉旧值）
  useEffect(() => {
    if (!olderLoadedRef.current) return
    void putConfig(OLDER_EXPANDED_KEY, JSON.stringify([...autoExpandedOlder]))
  }, [autoExpandedOlder])
  /** 会话标题搜索词（空 = 非搜索态；宽栏与 rail 浮层共用，输入即时过滤） */
  const [search, setSearch] = useState('')
  /** 搜索框聚焦前保持只读：字段不可写时浏览器自动填充/密码管理器填不进来（聚焦即解除） */
  const [searchEditable, setSearchEditable] = useState(false)
  const searchInputRef = useRef<HTMLInputElement>(null)

  /** 全局快捷键 Ctrl+K：聚焦会话搜索框。rail 模式下搜索框不渲染，先切宽栏再聚焦
   *  （下一帧才有 DOM，故用 rAF 等一次渲染）。 */
  useEffect(() => {
    const onFocusSearch = () => {
      if (useUiStore.getState().sidebarMode !== 'wide') useUiStore.getState().setSidebarMode('wide')
      requestAnimationFrame(() => {
        const el = searchInputRef.current
        if (el) {
          el.readOnly = false
          el.focus()
          el.select()
        }
      })
    }
    window.addEventListener('himate:focus-session-search', onFocusSearch)
    return () => window.removeEventListener('himate:focus-session-search', onFocusSearch)
  }, [])

  /** 打开中的会话行溢出操作菜单：会话 id + 视口锚点（fixed 定位，同移动菜单通道） */
  const [actionsMenu, setActionsMenu] = useState<{ sessionId: string; top: number; right: number } | null>(null)
  /** 打开中的「移动到项目」菜单：会话 id + 视口锚点（fixed 定位，避免被侧栏滚动容器裁剪） */
  const [moveMenu, setMoveMenu] = useState<{ sessionId: string; top: number; right: number } | null>(null)
  // 菜单开着时列表一滚就关掉：锚点是点击瞬间的视口坐标快照，滚动后菜单悬空，
  // 还会让人误认菜单属于当前行（rail 浮层尤其明显——那里行高只 28px，滚动几像素就错行）。
  // 捕获阶段监听覆盖所有滚动容器（宽栏列表、rail 浮层、页面本身）；
  // 菜单自身的滚动（项目多时菜单内滚动）不算，否则会关掉正在用的菜单。
  useEffect(() => {
    if (!actionsMenu && !moveMenu) return
    const onScroll = (e: Event) => {
      const t = e.target as HTMLElement | null
      if (!t?.closest) return
      // 菜单自身的滚动（项目多时菜单内滚动）不算，否则会关掉正在用的菜单
      if (t.closest('.sidebar__move-menu')) return
      // 只处理侧栏内的滚动：主聊天区滚动不影响菜单锚点，不该打断
      if (!t.closest('.sidebar') && !t.closest('.sidebar__flyout')) return
      setActionsMenu(null)
      setMoveMenu(null)
    }
    // passive（client-passive-event-listeners）：handler 只关菜单不 preventDefault
    window.addEventListener('scroll', onScroll, { capture: true, passive: true })
    return () => window.removeEventListener('scroll', onScroll, true)
  }, [actionsMenu, moveMenu])
  /** 行内重命名中的会话：id + 当前输入值（Enter/失焦提交，Esc 取消） */
  const [renaming, setRenaming] = useState<{ id: string; value: string } | null>(null)
  const [dialogOpen, setDialogOpen] = useState(false)
  const [editingProject, setEditingProject] = useState<ProjectDto | null>(null)
  /** rail 态弹出菜单：'projects'=项目清单 / 'history'=会话清单；top=锚定按钮的视口 Y（fixed 定位防裁剪） */
  const [railMenu, setRailMenu] = useState<{ kind: 'projects' | 'history'; top: number } | null>(null)
  /** rail 项目浮层里展开的项目集合（浮层临时态不持久化）；打开时自动带上当前会话所属项目 */
  const [expandedProjects, setExpandedProjects] = useState<Set<string>>(new Set())
  // 主区当前视图：点亮「场景中心」导航项（宽栏/rail 共用）
  const view = useUiStore((s) => s.view)
  const setView = useUiStore((s) => s.setView)
  const sidebarWidth = useUiStore((s) => s.sidebarWidth)
  // 聊天视图下的归属指示：草稿（没发过消息）=新会话、无归属会话=历史会话、项目会话=项目。
  // 仅在聊天视图点亮——停在场景中心页时只亮「场景中心」
  const onDraft = view === 'chat' && draft?.id === sessionId
  const currentMeta = sessions.find((s) => s.id === sessionId)
  const inHistory = view === 'chat' && !onDraft && !!currentMeta && !currentMeta.projectId
  const inProject = view === 'chat' && !onDraft && !!currentMeta?.projectId
  /** 会话行 tooltip：标题/归属/条数/最近消息/更新与创建时间；archived 追加提示 */
  const tooltipOf = (s: SessionMeta, archived = false) => {
    const name = s.projectId ? projects.find((p) => p.id === s.projectId)?.name : undefined
    const base = sessionTooltip(s, name)
    return archived ? `${base}\n（已归档，点击打开）` : base
  }
  const sessionListRef = useRef<HTMLDivElement>(null)
  /** rail 浮层切换会话：切换 + 收浮层 + 回聊天视图。
   *  浮层行可点时（z 高于菜单遮罩）先收掉可能开着的操作/移动菜单，避免菜单悬空指向旧会话 */
  const railSwitch = useCallback((id: string) => {
    setActionsMenu(null)
    setMoveMenu(null)
    userNavTargetRef.current = id
    switchSession(id)
    setRailMenu(null)
    goChat()
  }, [switchSession])

  // 正在聊天的会话 = 本浏览器标记 ∪ 服务端活跃流（跨浏览器可见）；
  // 用户已叫停的旧流不计入（停止按钮语义：UI 不再转，后端余热生成不算）
  const liveSessionIds = new Set<string>([
    ...Object.keys(streamingSessions),
    ...visibleActiveStreams({ activeStreams, dismissedStreams }).map((s) => s.sessionId),
  ])

  // ---- 「进行中」分区（2026-12-25）----
  // 用户口径（原话）：显示正在运行、或完成后没有点击的会话；完成的会话后来被点进去了，
  // 要等 active 离开该会话才移出分组——点进那一刻不移出（正在看的行从组里消失会让人
  // 以为会话丢了）。
  // 成员 = 运行中 ∪ 完成未读，全部推导，只保留一个「看过并离开」的集合：
  //   运行中                    → 必在组内（正在跑就是要看）
  //   完成 且 未「看过并离开」   → 在组内
  //   会话重新跑起来            → 清其「看过并离开」记录（下一轮完成还能再进组）
  const [attentionLeft, setAttentionLeft] = useState<Set<string>>(() => new Set())
  const prevActiveRef = useRef<string | null>(null)
  // 离开检测：sessionId 从 A 变 B 时，把 A 记为「看过并离开」。
  // 用 effect 而非渲染期写 ref——StrictMode 下渲染可能被丢弃/重放，副作用必须留在 effect。
  useEffect(() => {
    const prev = prevActiveRef.current
    prevActiveRef.current = sessionId
    if (!prev || prev === sessionId) return
    setAttentionLeft((p) => (p.has(prev) ? p : new Set(p).add(prev)))
  }, [sessionId])
  // 会话重新 live：清掉「看过并离开」，否则它跑完这一轮也进不了组。
  // 同时剪掉已不在列表里的 id——否则长跑进程里这个集合只增不减（每个会话最多一条）。
  const liveKey = [...liveSessionIds].sort().join(',')
  const sessionIdKey = sessions.map((s) => s.id).join(',')
  useEffect(() => {
    setAttentionLeft((p) => {
      if (p.size === 0) return p
      const known = new Set(sessionIdKey ? sessionIdKey.split(',') : [])
      const liveNow = new Set(liveKey ? liveKey.split(',') : [])
      let next: Set<string> | null = null
      for (const id of p) {
        // 会话已删除/归档出列表，或重新跑起来了：都该从记录里移除
        if (!known.has(id) || liveNow.has(id)) {
          next = next ?? new Set(p)
          next.delete(id)
        }
      }
      return next ?? p
    })
  }, [liveKey, sessionIdKey])

  // 完成勾 = 「完成且未看过」标记（评审 2026-12-08 定稿语义）：会话从 live 变非 live
  // 即显示成功勾，看过后即消，没看过就一直留着（未读完成信息不丢）。隐去触发器：
  // ① 完成时正在查看 → 留 4 秒（完成反馈需要被注意到）再消；
  // ② 切进已勾会话 → 秒消；重新进入 live 清全部记录，同会话下一轮勾照常显示
  const recentlyLive = useRef<Set<string>>(new Set())
  const dismissedDone = useRef<Set<string>>(new Set())
  const armedDismiss = useRef<Set<string>>(new Set())
  const prevSessionIdRef = useRef(sessionId)
  const [, tickDone] = useReducer((n: number) => n + 1, 0)
  for (const id of liveSessionIds) {
    // 重新进入 live：清「已看过/已计时」记录——同一会话下一轮完成勾照常显示
    dismissedDone.current.delete(id)
    armedDismiss.current.delete(id)
    recentlyLive.current.add(id)
  }
  const doneSessionIds = new Set<string>()
  for (const id of recentlyLive.current) {
    if (liveSessionIds.has(id)) continue
    const meta = sessions.find((s) => s.id === id)
    if (!meta) {
      // 会话已从列表移除（删除/归档过滤）：记录一并清掉，不无限滞留
      recentlyLive.current.delete(id)
      dismissedDone.current.delete(id)
      continue
    }
    if (dismissedDone.current.has(id)) continue
    doneSessionIds.add(id)
  }
  /**
   * 「本轮已跑完」的事实集合（与上面的完成勾不同，这里不看是否已被看过）：
   * 勾的集合含「切进去即消」语义，若拿它算分区成员，点进会话那一刻就会被移出分组——
   * 与「点进去后要等 active 离开才移出」正好相反。分区成员只认事实 + 离开记录。
   */
  const finishedIds = new Set<string>()
  for (const id of recentlyLive.current) {
    if (liveSessionIds.has(id)) continue
    finishedIds.add(id)
  }
  /** 「进行中」分区成员：运行中 ∪ 完成未读（看过并离开的已排除、置顶的不进） */
  const attentionIds = new Set(attentionSessionIds({
    liveIds: liveSessionIds,
    doneIds: finishedIds,
    leftIds: attentionLeft,
    sessions,
    pinnedOnly: true,
  }))

  // 勾的隐去定时器：完成时正在查看 → 4s 后隐去（计时锚定首次出现，集合抖动不重置时钟）；
  // 切进已勾会话 → effect 因 sessionId 变化重跑，switchedIn 分支立即隐去
  const doneKey = [...doneSessionIds].join(',')
  useEffect(() => {
    const switchedIn = prevSessionIdRef.current !== sessionId
    prevSessionIdRef.current = sessionId
    if (!doneKey) return
    const timers: number[] = []
    for (const id of doneKey.split(',')) {
      if (id === sessionId && !dismissedDone.current.has(id)) {
        if (switchedIn) {
          dismissedDone.current.add(id)
          armedDismiss.current.delete(id)
        } else if (!armedDismiss.current.has(id)) {
          armedDismiss.current.add(id)
          timers.push(window.setTimeout(() => {
            dismissedDone.current.add(id)
            armedDismiss.current.delete(id)
            tickDone()
          }, 4000))
        }
      }
    }
    return () => timers.forEach((t) => clearTimeout(t))
  }, [doneKey, sessionId])

  // 项目清单：挂载时拉取一次（创建/编辑/删除后由 store 同步更新）
  useEffect(() => {
    void loadProjects()
  }, [loadProjects])

  // 选中项滚进可视区：分区折叠 / 长列表下切中的会话可能在滚动区外（block:nearest 对已可见的不动）
  useEffect(() => {
    const list = sessionListRef.current
    if (!list) return
    list.querySelector<HTMLElement>(`[data-session-id="${CSS.escape(sessionId)}"]`)
      ?.scrollIntoView({ block: 'nearest' })
  }, [sessionId, collapsedProjects, autoExpandedOlder])

  // 服务健康轮询（30s；失败也反映真实状态而非硬编码"在线"）
  useEffect(() => {
    let alive = true
    const check = async () => {
      const [ok, v] = await Promise.all([health(), fetchAppVersion()])
      if (alive) {
        setOnline(ok)
        if (v) setAppVersion(v)
      }
    }
    check()
    const timer = setInterval(check, 30_000)
    return () => {
      alive = false
      clearInterval(timer)
    }
  }, [])

  /** 归档会话：点「归档会话」直接执行（2026-12-11 去掉两段式确认，用户要求即点即归档）；
   *  生成中的会话不允许归档（后台流还挂着） */
  const handleArchiveRequest = useCallback((id: string) => {
    if (busySessions[id] || streamingSessions[id]) return
    setActionsMenu(null)
    archiveSession(id)
  }, [archiveSession, busySessions, streamingSessions])

  /** 手动触发会话记忆压缩：生成中的会话拒绝（前后端双重把关），结果以瞬时提示展示 */
  const handleCompact = useCallback(async (id: string) => {
    if (busySessions[id] || streamingSessions[id] || compactBusyId) return
    setCompactBusyId(id)
    setCompactHint(null)
    try {
      const res = await compactSession(id)
      setCompactHint({
        id,
        text: res.ok ? '记忆已压缩' : (res.error || '没有可压缩的内容'),
        ok: res.ok,
      })
    } catch (e) {
      setCompactHint({ id, text: e instanceof Error ? e.message : '压缩请求失败', ok: false })
    } finally {
      setCompactBusyId(null)
    }
    window.setTimeout(() => setCompactHint((cur) => (cur?.id === id ? null : cur)), 2500)
  }, [busySessions, streamingSessions, compactBusyId])

  // —— 行级 memo 支撑（2026-12-10）：会话行抽成 memo 组件，行内 UI 态全部走稳定句柄，
  // 流式 delta 期间父级重渲染时非目标行浅比较相等即跳过；store 动作（switchSession/
  // renameSession/archiveSession/assignSession/restoreSession）是稳定引用，直接透传
  const handleSwitch = useCallback((id: string) => {
    userNavTargetRef.current = id
    switchSession(id)
    goChat()
  }, [switchSession])
  const handleRenameStart = useCallback((id: string, title: string) => setRenaming({ id, value: title }), [])
  const handleRenameInput = useCallback((id: string, value: string) => setRenaming({ id, value }), [])
  const handleRenameSubmit = useCallback((id: string, title: string) => { renameSession(id, title); setRenaming(null) }, [renameSession])
  const handleRenameCancel = useCallback(() => setRenaming(null), [])
  /** ⋯ 按钮 toggle：同行再点收起 */
  const handleActionsOpen = useCallback((id: string, top: number, right: number) => {
    setActionsMenu((cur) => (cur?.sessionId === id ? null : { sessionId: id, top, right }))
  }, [])
  /** 关操作菜单（遮罩点击/执行动作后） */
  const handleActionsClose = useCallback(() => {
    setActionsMenu(null)
  }, [])
  const handleMoveOpen = useCallback((id: string, top: number, right: number) => setMoveMenu({ sessionId: id, top, right }), [])
  const handleMovePick = useCallback((id: string, projectId: string | null) => { assignSession(id, projectId); setMoveMenu(null) }, [assignSession])

  /** 归档项目：点一次直接归档（归档不删，其下会话入口随项目隐藏，可恢复） */
  const handleArchiveProject = archiveProject

  const toggleProjectCollapse = (id: string) => {
    collapseDirtyRef.current = true
    setCollapsedProjects((prev) => {
      const next = new Set(prev)
      if (next.has(id)) {
        next.delete(id)
      } else {
        next.add(id)
      }
      // localStorage 首帧缓存 + 服务端真源双写（失败静默）
      try { localStorage.setItem(PROJECT_COLLAPSE_KEY, JSON.stringify([...next])) } catch { /* ignore */ }
      void putConfig(COLLAPSE_SERVER_KEY, JSON.stringify([...next]))
      return next
    })
  }

  // 会话按项目分组（已归档的不进常规分区）；各区一律按创建日期倒序展示——
  // 排序键稳定，点开/发消息/流式更新都不动顺序，列表不再因交互跳动。
  // 不能依赖 sessions 自身有序：store 各写入路径只 bump updatedAt 不重排数组
  // （syncServerSessions 排序也只覆盖它那一条写入路径）。
  // useMemo 按 sessions 引用缓存：流式 delta、hover、菜单开关等无关重渲染不重排。
  const sortedSessions = useMemo(() => sortSessionsByCreated(sessions), [sessions])
  // 单遍分桶（js-combine-iterations）：归档/置顶/未归档一次循环分流，不反复 filter 全表
  const visibleSessions: SessionMeta[] = []
  const archivedSessions: SessionMeta[] = []
  for (const s of sortedSessions) (s.archived ? archivedSessions : visibleSessions).push(s)
  /** 置顶分区：只在置顶区出现一次（从原分组移出），顺序同源（创建日期倒序） */
  const pinnedSessions = visibleSessions.filter((s) => s.pinned)
  /** 「进行中」分区：运行中 + 完成未读；非置顶才进（置顶已有常驻入口，不重复占两处）。
   *  分区折叠时这些会话回落到各自原分组——否则折叠一下会话就从列表里消失，等于藏东西 */
  /** 「进行中」分区折叠态：成员是否从原分组隐去依赖它，故须先于分桶声明 */
  const attentionCollapsed = collapsedProjects.has(ATTENTION_ID)
  const attentionSessions = visibleSessions.filter((s) => attentionIds.has(s.id) && !s.pinned)
  const hideAttentionFromGroups = hidesAttentionFromGroups(attentionSessions.length, attentionCollapsed)
  const byProject = new Map<string, SessionMeta[]>()
  const ungrouped: SessionMeta[] = []
  const feishuSessions: SessionMeta[] = []
  const a2aSessions: SessionMeta[] = []
  for (const s of visibleSessions) {
    if (s.pinned) continue
    // 已进「进行中」分区的不再进下方分组：同一会话两处出现会让人分不清哪个是主入口
    if (hideAttentionFromGroups && attentionIds.has(s.id)) continue
    if (s.projectId && projects.some((p) => p.id === s.projectId)) {
      const list = byProject.get(s.projectId!) ?? []
      list.push(s)
      byProject.set(s.projectId!, list)
    } else if (s.source === 'feishu') {
      feishuSessions.push(s)
    } else if (s.source === 'a2a') {
      a2aSessions.push(s)
    } else {
      ungrouped.push(s)
    }
  }
  /** 「更早会话」区是否处于收起视图：展开态落盘（app_config：sidebar.olderExpanded），
   *  刷新后保持上次展开/收起；从未落过盘时默认收起。
   *  变更仅来自「用户点击折叠头」或「点击 older 会话临时展开」，不再依赖 collapsedProjects */
  const olderViewCollapsed = (groupId: string) => {
    const key = olderKeyOf(groupId)
    return !autoExpandedOlder.has(key)
  }

  /** 「更早会话」折叠区头（分组尾部）：与分区头同交互，缩进一档 */
  const renderOlderBar = (groupId: string, count: number) => {
    const key = olderKeyOf(groupId)
    const collapsed = olderViewCollapsed(groupId)
    return (
      <button
        type="button"
        className="sidebar__older-bar"
        data-tip={collapsed ? `展开更早的 ${count} 条会话` : '折叠更早会话'}
        aria-expanded={!collapsed}
        onClick={() => {
          // 展开/收起落盘（app_config：sidebar.olderExpanded）——刷新后保持上次的展开态；
          // 与项目分区折叠彻底解耦，也免去旧语义"临时展开下点击只清临时态"的双态叠加复杂度
          setAutoExpandedOlder((prev) => {
            const next = new Set(prev)
            if (next.has(key)) {
              next.delete(key)
            } else {
              next.add(key)
            }
            return next
          })
        }}
      >
        <span className={`sidebar__project-chevron ${collapsed ? '' : 'sidebar__project-chevron--open'}`}>
          <Icon.Chevron />
        </span>
        <span>更早会话</span>
        <span className="sidebar__section-count">{count}</span>
      </button>
    )
  }

  /** 分组内会话按活跃度拆分渲染：最近 {@link RECENT_VISIBLE} 条直接展示，
   *  其余进「更早会话」折叠区（点击展开） */
  const renderGroupSessions = (groupId: string, list: SessionMeta[]) => {
    const recent = list.slice(0, RECENT_VISIBLE)
    const older = list.slice(RECENT_VISIBLE)
    return (
      <>
        {recent.map(renderSession)}
        {older.length > 0 && renderOlderBar(groupId, older.length)}
        {older.length > 0 && !olderViewCollapsed(groupId) && older.map(renderSession)}
      </>
    )
  }

  const ungroupedCollapsed = collapsedProjects.has(UNGROUPED_ID)
  const pinnedCollapsed = collapsedProjects.has(PINNED_ID)
  const archivedCollapsed = collapsedProjects.has(ARCHIVED_ID)
  const archivedProjectsCollapsed = collapsedProjects.has(ARCHIVED_PROJECTS_ID)

  /** 搜索态：非空词启用——宽栏平铺匹配结果替代分组树（归档会话一并搜），折叠区不再参与 */
  const searchActive = search.trim().length > 0
  const query = search.trim().toLowerCase()
  const matchesQuery = useCallback((s: SessionMeta) => !query || s.title.toLowerCase().includes(query), [query])
  const matchedActive = searchActive ? visibleSessions.filter(matchesQuery) : []
  const matchedArchived = searchActive ? archivedSessions.filter(matchesQuery) : []

  // 选中会话落在某组「更早」折叠区时自动展开：切到旧会话必须立刻可见，否则选中高亮
  // 消失（选中高亮随行隐藏）会让人以为会话丢了。
  // 口径（2026-12-12 二次修订）：只有「本组件用户点击」切到折叠区内会话才撑开，
  // 刷新恢复/服务端恢复 sessionId/跨窗口同步等一切非点击变化一律不动折叠态——
  // 桌面版实测：sessions 同步初始化后 activeId 仍会经服务端水合再变一次，
  // 「首帧快照」挡不住，必须验「点击来源」才行。撑开后会随 autoExpandedOlder 落盘，
  // 刷新后仍保持该组展开（与手动点折叠头展开同一持久化通道）。
  const userNavTargetRef = useRef<string | null>(null)
  useEffect(() => {
    if (!sessionId || searchActive) return
    if (userNavTargetRef.current !== sessionId) return
    userNavTargetRef.current = null
    const meta = sessions.find((s) => s.id === sessionId && !s.archived)
    if (!meta) return
    const inProject = !!meta.projectId && projects.some((p) => p.id === meta.projectId)
    const groupId = inProject ? meta.projectId! : UNGROUPED_ID
    const list = inProject ? (byProject.get(groupId) ?? []) : ungrouped
    const olderKey = olderKeyOf(groupId)
    if (list.findIndex((s) => s.id === sessionId) >= RECENT_VISIBLE) {
      // 用户点击来源直切 older 会话时撑开该组；用户点折叠头收起后本 effect 不会重跑
      // （autoExpandedOlder 不在依赖里），收起态保持
      setAutoExpandedOlder((prev) => (prev.has(olderKey) ? prev : new Set(prev).add(olderKey)))
    } else {
      // 当前会话不在该组 older 区：清掉同组残留的展开，视图回到该组的持久化折叠态
      setAutoExpandedOlder((prev) => {
        if (!prev.has(olderKey)) return prev
        const next = new Set(prev)
        next.delete(olderKey)
        return next
      })
    }
    // byProject/ungrouped 由 sessions/projects 派生，effect 重跑成本可忽略
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [sessionId, sessions, projects, searchActive])

  /** 「项目」分区自身是否折叠（一级）：只控制项目条目这一层的显隐，
   *  不动各项目内部的会话展开状态——它们由 collapsedProjects 里各自的 id 独立记忆 */
  const projectsSectionCollapsed = collapsedProjects.has(PROJECTS_SECTION_ID)

  /** 会话行 → memo 组件装配：props 全为原始值/稳定回调，流式 delta 期间非目标行
   *  浅比较相等直接跳过重渲染（2026-12-10 会话多时 sidebar 卡顿治理）。
   *  归属项目名在此处查好（Map 替代逐行 find，消掉行数×项目数的重复扫描）；
   *  操作菜单本体在根级渲染，行只负责触发（menuOpen 高亮 ⋯ 按钮） */
  const projectNameById = new Map(projects.map((p) => [p.id, p.name]))
  const renderSession = (s: SessionMeta) => (
    <SessionRow
      key={s.id}
      session={s}
      active={s.id === sessionId}
      live={liveSessionIds.has(s.id)}
      done={doneSessionIds.has(s.id)}
      projectName={s.projectId ? projectNameById.get(s.projectId) : undefined}
      renamingValue={renaming?.id === s.id ? renaming.value : null}
      menuOpen={actionsMenu?.sessionId === s.id}
      onSwitch={handleSwitch}
      onActionsOpen={handleActionsOpen}
      onRenameInput={handleRenameInput}
      onRenameSubmit={handleRenameSubmit}
      onRenameCancel={handleRenameCancel}
    />
  )

  /** 已归档会话行（宽栏已归档分区/浮层归档组共用）：恢复入口，点击也可直接打开聊 */
  const renderArchivedSession = (s: SessionMeta) => (
    <ArchivedRow
      key={s.id}
      session={s}
      projectName={s.projectId ? projectNameById.get(s.projectId) : undefined}
      onSwitch={handleSwitch}
      onRestore={restoreSession}
    />
  )

  /** 顶层分区头（未分组/渠道/A2A 共用）：整行即折叠开关，计数随列表变化 */
  const renderSectionHead = (groupId: string, label: string, count: number, icon: React.ReactNode) => {
    const collapsed = collapsedProjects.has(groupId)
    return (
      <button
        type="button"
        className="sidebar__section-bar"
        data-tip={collapsed ? '展开' : '折叠'}
        aria-expanded={!collapsed}
        onClick={() => toggleProjectCollapse(groupId)}
      >
        <span className="sidebar__nav-title">
          <span className="sidebar__section-icon sidebar__section-icon--ungrouped" aria-hidden="true">{icon}</span>
          {label}
          <span className="sidebar__section-count">{count}</span>
        </span>
        <span className={`sidebar__project-chevron ${collapsed ? '' : 'sidebar__project-chevron--open'}`}>
          <Icon.Chevron />
        </span>
      </button>
    )
  }

  /** 未分组分区头（无项目时叫「历史会话」）：与「项目」同级的顶层标题行，可折叠，计数随列表变化 */
  const renderUngroupedHead = (label: string) => (
    /* 整行即折叠开关（曾只有行尾小箭头可点，点击目标太小） */
    <button
      type="button"
      className="sidebar__section-bar"
      data-tip={ungroupedCollapsed ? '展开' : '折叠'}
      aria-expanded={!ungroupedCollapsed}
      onClick={() => toggleProjectCollapse(UNGROUPED_ID)}
    >
      <span className="sidebar__nav-title">
        <span className="sidebar__section-icon sidebar__section-icon--ungrouped" aria-hidden="true"><Icon.Inbox /></span>
        {label}
        <span className="sidebar__section-count">{ungrouped.length}</span>
      </span>
      <span className={`sidebar__project-chevron ${ungroupedCollapsed ? '' : 'sidebar__project-chevron--open'}`}>
        <Icon.Chevron />
      </span>
    </button>
  )

  /** 根级操作菜单的派生数据：菜单本体不挂在行内，宽栏行与 rail 浮层行共用同一实例；
   *  目标会话可能已被删除（另一窗口同步）——查不到就不渲染菜单 */
  const menuSession = actionsMenu ? (sessions.find((s) => s.id === actionsMenu.sessionId) ?? null) : null
  const moveSession = moveMenu ? (sessions.find((s) => s.id === moveMenu.sessionId) ?? null) : null
  const menuBusy = !!menuSession && (!!busySessions[menuSession.id] || !!streamingSessions[menuSession.id])
  const menuCompactBusy = !!menuSession && compactBusyId === menuSession.id
  const menuCompactHint = menuSession && compactHint?.id === menuSession.id ? compactHint.text : null

  /** 会话操作菜单（⋯ 触发，根级渲染）：宽栏行与 rail 浮层行共用——任意会话都能
   *  重命名/移动/压缩/归档，不再限于选中的会话。归档点一次直接执行（无两段式确认）。
   *  提取成渲染函数：anchor 参数非空，规避 JSX 内联闭包里 actionsMenu 的 TS 窄化丢失 */
  const renderActionsMenu = (session: SessionMeta, anchor: { top: number; right: number }) => (
    <div
      className="sidebar__move-menu sidebar__actions-menu"
      role="menu"
      style={{ top: anchor.top, right: anchor.right }}
    >
      <button type="button" role="menuitem" className="sidebar__move-item"
        onClick={() => { handleActionsClose(); handleRenameStart(session.id, session.title) }}>
        <Icon.Pencil /><span>重命名</span>
      </button>
      {/* 置顶开关：菜单项文案随当前状态切换（置顶 / 取消置顶）；已归档会话不提供该入口 */}
      {!session.archived && (
        <button type="button" role="menuitem" className="sidebar__move-item"
          onClick={() => { togglePinned(session.id); handleActionsClose() }}>
          <Icon.Pin /><span>{session.pinned ? '取消置顶' : '置顶'}</span>
        </button>
      )}
      {projects.length > 0 && (
        <button type="button" role="menuitem" className="sidebar__move-item"
          onClick={() => {
            // 二级菜单复用同一锚点坐标：actions → move 叠层切换
            handleMoveOpen(session.id, anchor.top, anchor.right)
            setActionsMenu(null)
          }}>
          <Icon.Move /><span>移动到项目</span>
        </button>
      )}
      {/* 压缩不关菜单：结果提示直接替换菜单项文案（2.5s 消退），关了菜单就没人看得见 */}
      <button type="button" role="menuitem" className="sidebar__move-item"
        disabled={menuBusy || menuCompactBusy}
        onClick={() => handleCompact(session.id)}>
        <Icon.Compress /><span>{menuCompactHint ?? '压缩记忆'}</span>
      </button>
      <button type="button" role="menuitem" className="sidebar__move-item"
        disabled={menuBusy}
        onClick={() => handleArchiveRequest(session.id)}>
        <Icon.Archive /><span>{menuBusy ? '生成中，不能归档' : '归档会话'}</span>
      </button>
    </div>
  )

  /** 「移动到项目」菜单（根级渲染，与操作菜单同一通道）：归属变化即时生效 */
  const renderMoveMenu = (session: SessionMeta, anchor: { top: number; right: number }) => (
    <div
      className="sidebar__move-menu"
      role="menu"
      style={{ top: anchor.top, right: anchor.right }}
    >
      {projects.map((p) => (
        <button
          key={p.id}
          type="button"
          role="menuitem"
          className={`sidebar__move-item ${session.projectId === p.id ? 'sidebar__move-item--current' : ''}`}
          onClick={() => handleMovePick(session.id, p.id)}
        >
          <Icon.Folder />
          <span>{p.name}</span>
          {session.projectId === p.id && <span className="sidebar__move-current-tag">当前</span>}
        </button>
      ))}
      {session.projectId && (
        <button
          type="button"
          role="menuitem"
          className="sidebar__move-item"
          onClick={() => handleMovePick(session.id, null)}
        >
          <span className="sidebar__move-sep" />
          <span>移出项目（未分组）</span>
        </button>
      )}
    </div>
  )

  const openCreateDialog = () => {
    setEditingProject(null)
    setDialogOpen(true)
  }

  /** rail 项目浮层：展开/收起单个项目的会话清单 */
  const toggleProjectExpand = (id: string) => {
    setExpandedProjects((prev) => {
      const next = new Set(prev)
      if (next.has(id)) next.delete(id)
      else next.add(id)
      return next
    })
  }

  const openEditDialog = (p: ProjectDto) => {
    setEditingProject(p)
    setDialogOpen(true)
  }

  // ===== 拖拽调宽（宽栏 only）：move 直写 DOM 不重渲染侧栏树，up 才落 store =====
  // 侧栏每重渲染都要 O(n) 分组排序，拖拽期间逐帧 setState 会让列表明显卡顿
  const asideRef = useRef<HTMLElement | null>(null)

  const onResizeStart = (e: React.PointerEvent) => {
    if (!resizable || rail || collapsed) return
    e.preventDefault()
    const el = asideRef.current
    if (!el) return
    el.setAttribute('data-sidebar-resizing', 'true')
    const startX = e.clientX
    const startW = el.getBoundingClientRect().width
    const onMove = (ev: PointerEvent) => {
      const w = Math.min(SIDEBAR_WIDTH_MAX, Math.max(SIDEBAR_WIDTH_MIN, startW + (ev.clientX - startX)))
      el.style.width = `${w}px`
    }
    const cleanup = () => {
      el.removeAttribute('data-sidebar-resizing')
      window.removeEventListener('pointermove', onMove)
      window.removeEventListener('pointerup', onUp)
      window.removeEventListener('pointercancel', onCancel)
    }
    // 触摸/系统打断时也清理监听，避免悬挂到下一次 pointerup
    const onCancel = () => cleanup()
    const onUp = () => {
      cleanup()
      const w = el.getBoundingClientRect().width
      // state 与 DOM 存同一钳制值：下次拖拽从落库值起算，不会读回未钳制的中间态
      useUiStore.getState().setSidebarWidth(w)
      el.style.width = `${useUiStore.getState().sidebarWidth}px`
    }
    window.addEventListener('pointermove', onMove)
    window.addEventListener('pointerup', onUp)
    window.addEventListener('pointercancel', onCancel)
  }

  return (
    <aside
      ref={asideRef}
      className={`sidebar ${collapsed ? 'sidebar--collapsed' : ''} ${rail ? 'sidebar--rail' : ''}`}
      /* 收起态（.sidebar--collapsed 60px）由 CSS 定宽，这里不能再给内联宽度——
         内联样式优先级高于类选择器，会给 60px 强行套上拖拽宽度，收起等于没收起 */
      style={resizable && !rail && !collapsed ? { width: sidebarWidth } : undefined}
    >
      {resizable && !rail && !collapsed && (
        <div
          className="sidebar__resizer"
          onPointerDown={onResizeStart}
          role="separator"
          aria-orientation="vertical"
          aria-label="拖动调整侧边栏宽度"
          aria-valuemin={SIDEBAR_WIDTH_MIN}
          aria-valuemax={SIDEBAR_WIDTH_MAX}
          aria-valuenow={sidebarWidth}
        />
      )}
      {/* 品牌区：rail 态下 logo 即「展开」按钮 */}
      <div className="sidebar__brand">
        {rail ? (
          <button type="button" className="sidebar__brand-logo" onClick={onExpand} data-tip="展开侧边栏" aria-label="展开侧边栏">
            <Icon.Logo />
          </button>
        ) : (
          <>
            <Icon.Logo />
            <span className="sidebar__brand-name">HiMate</span>
            {/* 设置入口：宽栏钉在品牌区尾部（2026-12-18 从底部服务状态区上移）；rail 态仍在底部 */}
            {!collapsed && (
              <button
                type="button"
                className="sidebar__brand-settings"
                onClick={() => window.dispatchEvent(new Event('open-settings'))}
                data-tip="设置"
                aria-label="设置"
              >
                <Icon.Settings />
              </button>
            )}
          </>
        )}
      </div>

      {/* 新会话；草稿聊天中保持点亮（会话此刻还不存在，发送首条消息才创建） */}
      <button
        type="button"
        className={`sidebar__new ${onDraft ? 'sidebar__new--active' : ''}`}
        onClick={() => {
          newSession()
          // 未分组收起时先展开：新会话要立刻可见（与项目 + 按钮只展开不折叠同理）
          if (collapsedProjects.has(UNGROUPED_ID)) toggleProjectCollapse(UNGROUPED_ID)
          goChat()
        }}
        data-tip="新会话"
      >
        <Icon.NewChat />
        {!collapsed && <span>新会话</span>}
      </button>

      {/* rail 态项目/历史会话入口：弹出浮层菜单（不直接展开宽栏） */}
      {rail && (
        <nav className="sidebar__rail-nav">
          <button
            type="button"
            className={`sidebar__nav-item ${inProject || railMenu?.kind === 'projects' ? 'sidebar__nav-item--active' : ''}`}
            onClick={(e) => {
              const rect = (e.currentTarget as HTMLElement).getBoundingClientRect()
              if (railMenu?.kind !== 'projects') {
                // 打开时自动展开当前会话所属项目，续聊少一次点击
                const currentProject = visibleSessions.find((s) => s.id === sessionId)?.projectId
                setExpandedProjects(currentProject ? new Set([currentProject]) : new Set())
              }
              setRailMenu(railMenu?.kind === 'projects' ? null : { kind: 'projects', top: Math.min(rect.top, window.innerHeight - 300) })
            }}
            data-tip="项目列表"
          >
            <span className="sidebar__nav-icon"><Icon.Folder /></span>
            <span>项目</span>
          </button>
          <button
            type="button"
            className={`sidebar__nav-item ${inHistory || railMenu?.kind === 'history' ? 'sidebar__nav-item--active' : ''}`}
            onClick={(e) => {
              const rect = (e.currentTarget as HTMLElement).getBoundingClientRect()
              setRailMenu(railMenu?.kind === 'history' ? null : { kind: 'history', top: Math.min(rect.top, window.innerHeight - 300) })
            }}
            data-tip="历史会话列表"
          >
            <span className="sidebar__nav-icon"><Icon.Chat /></span>
            <span>历史会话</span>
          </button>
        </nav>
      )}

      {/* 项目 + 会话列表（窄屏完全隐藏态与桌面 rail 态都收起） */}
      {!collapsed && !rail && (
        <div className="sidebar__sessions" ref={sessionListRef}>
          {/* 会话标题搜索：钉在滚动区顶部（不随列表滚动），搜索态下平铺结果替代分组树 */}
          <div className="sidebar__search">
            <span className="sidebar__search-icon" aria-hidden="true"><Icon.Search /></span>
            <input
              type="text"
              id="sidebar-search-main"
              ref={searchInputRef}
              name="session-search"
              role="searchbox"
              className="sidebar__search-input"
              placeholder="搜索会话标题"
              autoComplete="off"
              readOnly={!searchEditable}
              onFocus={() => setSearchEditable(true)}
              onBlur={() => setSearchEditable(false)}
              value={search}
              onChange={(e) => setSearch(e.target.value)}
            />
            {search && (
              <button type="button" className="sidebar__search-clear" onClick={() => setSearch('')} data-tip="清除" aria-label="清除搜索">
                <Icon.X />
              </button>
            )}
          </div>

          {/* 进行中分区（2026-12-25）：运行中 + 完成未读的会话聚合到顶部，静置于此不干扰
              下方项目/未分组的创建时间排序；点进去看过并离开后自动移出 */}
          {!searchActive && attentionSessions.length > 0 && (
            <div className="sidebar__attention">
              <button
                type="button"
                className="sidebar__section-bar"
                data-tip={attentionCollapsed ? '展开' : '折叠'}
                aria-expanded={!attentionCollapsed}
                onClick={() => toggleProjectCollapse(ATTENTION_ID)}
              >
                <span className="sidebar__nav-title">
                  <span className="sidebar__section-icon sidebar__section-icon--attention" aria-hidden="true"><Icon.Activity /></span>
                  进行中
                  <span className="sidebar__section-count">{attentionSessions.length}</span>
                </span>
                <span className={`sidebar__project-chevron ${attentionCollapsed ? '' : 'sidebar__project-chevron--open'}`}>
                  <Icon.Chevron />
                </span>
              </button>
              {!attentionCollapsed && attentionSessions.map(renderSession)}
            </div>
          )}

          {/* 置顶分区（搜索态不参与：平铺结果里置顶会话自然在列）——全量渲染不做
              「最近 N 条 + 更早会话」切分：置顶本身就是要常驻可见 */}
          {!searchActive && pinnedSessions.length > 0 && (
            <div className="sidebar__pinned">
              <button
                type="button"
                className="sidebar__section-bar"
                data-tip={pinnedCollapsed ? '展开' : '折叠'}
                aria-expanded={!pinnedCollapsed}
                onClick={() => toggleProjectCollapse(PINNED_ID)}
              >
                <span className="sidebar__nav-title">
                  <span className="sidebar__section-icon sidebar__section-icon--pinned" aria-hidden="true"><Icon.Pin /></span>
                  置顶
                  <span className="sidebar__section-count">{pinnedSessions.length}</span>
                </span>
                <span className={`sidebar__project-chevron ${pinnedCollapsed ? '' : 'sidebar__project-chevron--open'}`}>
                  <Icon.Chevron />
                </span>
              </button>
              {!pinnedCollapsed && pinnedSessions.map(renderSession)}
            </div>
          )}

          {/* 项目区常驻：保证零项目时也有创建入口；有项目时带「全部展开/折叠」一键操作 */}
          <div className="sidebar__project-bar">
            <button
              type="button"
              className="sidebar__nav-title sidebar__project-bar__toggle"
              aria-expanded={!projectsSectionCollapsed}
              aria-label={projectsSectionCollapsed ? '展开项目区' : '折叠项目区'}
              onClick={() => toggleProjectCollapse(PROJECTS_SECTION_ID)}
            >
              <span className="sidebar__section-icon sidebar__section-icon--project" aria-hidden="true"><Icon.Folder /></span>
              项目
            </button>
            {projects.length > 0 && (
              <button
                type="button"
                className="sidebar__project-add"
                data-tip={projectsSectionCollapsed ? '展开项目列表' : '折叠项目列表'}
                aria-label={projectsSectionCollapsed ? '展开项目列表' : '折叠项目列表'}
                aria-expanded={!projectsSectionCollapsed}
                onClick={() => toggleProjectCollapse(PROJECTS_SECTION_ID)}
              >
                <span className={`sidebar__project-chevron ${projectsSectionCollapsed ? '' : 'sidebar__project-chevron--open'}`}>
                  <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
                    <polyline points="6 9 12 15 18 9" />
                  </svg>
                </span>
              </button>
            )}
            <button type="button" className="sidebar__project-add" onClick={openCreateDialog} data-tip="新建项目">
              <span className="icon-project-add" dangerouslySetInnerHTML={{ __html: projectAddIcon }} />
            </button>
          </div>
          {projects.length === 0 && !searchActive && (
            <button type="button" className="sidebar__project-cta" onClick={openCreateDialog}>
              <Icon.Plus />
              <span>新建项目（分组会话 · 绑定工作目录）</span>
            </button>
          )}
          {searchActive && (
            <div className="sidebar__search-results">
              <p className="sidebar__search-summary">匹配 {matchedActive.length} 条会话{matchedArchived.length > 0 ? ` · 已归档 ${matchedArchived.length} 条` : ''}</p>
              {matchedActive.map(renderSession)}
              {matchedArchived.length > 0 && (
                <p className="sidebar__search-summary sidebar__search-summary--archived">已归档</p>
              )}
              {matchedArchived.map(renderArchivedSession)}
              {matchedActive.length === 0 && matchedArchived.length === 0 && (
                <p className="sidebar__search-summary">无匹配会话</p>
              )}
            </div>
          )}
          {!searchActive && projects.length > 0 && !projectsSectionCollapsed && (
            <>
              {projects.map((p) => {
                const list = byProject.get(p.id) ?? []
                const isCollapsed = collapsedProjects.has(p.id)
                return (
                  <div key={p.id} className="sidebar__project">
                    <div className="sidebar__project-head">
                      <button
                        type="button"
                        className="sidebar__project-toggle"
                        onClick={() => toggleProjectCollapse(p.id)}
                        data-tip={isCollapsed ? '展开' : '折叠'}
                      >
                        <span className={`sidebar__project-chevron ${isCollapsed ? '' : 'sidebar__project-chevron--open'}`}>
                          <Icon.Chevron />
                        </span>
                        <Icon.Project />
                        <span className="sidebar__project-name" data-tip={p.dirs.length ? p.dirs.join(" ; ") : p.name}>{p.name}</span>
                      </button>
                      <span className="sidebar__project-actions">
                        <button type="button" className="sidebar__session-del"
                          onClick={() => {
                            newSession(p.id)
                            // 只展开不折叠：新会话要立刻可见地出现在该项目分区里
                            if (collapsedProjects.has(p.id)) toggleProjectCollapse(p.id)
                            goChat()
                          }} data-tip="在此项目下新建会话">
                          <Icon.NewChat />
                        </button>
                        <button type="button" className="sidebar__session-del" onClick={() => openEditDialog(p)} data-tip="编辑项目">
                          <Icon.Pencil />
                        </button>
                        <button type="button" className="sidebar__session-del"
                          onClick={() => handleArchiveProject(p.id)} data-tip="归档项目（其下会话入口隐藏，可恢复）">
                          <Icon.ArchiveBox />
                        </button>
                      </span>
                      {/* 会话数放动作按钮之后（2026-12-09 提案）：独立于 actions 容器——
                          容器 hover 才显身，徽标是数据要常驻；放里面会被容器 opacity:0 连带隐藏 */}
                      <span className="sidebar__project-count">{list.length}</span>
                    </div>
                    {!isCollapsed && renderGroupSessions(p.id, list)}
                    {!isCollapsed && !list.length && (
                      <p className="sidebar__project-empty">暂无会话，点 + 在此项目下开始</p>
                    )}
                  </div>
                )
              })}
            </>
          )}
          {/* 未分组：与「项目」同级的顶层分区（曾缩在项目列表内部，层级与视觉都低了一档） */}
          {!searchActive && renderUngroupedHead(projects.length > 0 ? '未分组' : '历史会话')}

          {!searchActive && !ungroupedCollapsed && renderGroupSessions(UNGROUPED_ID, ungrouped)}
          {!searchActive && !ungroupedCollapsed && projects.length > 0 && !ungrouped.length && (
            <p className="sidebar__project-empty">全部会话都已归类到项目</p>
          )}

          {/* 渠道/A2A 分区：来源会话从「未分组」移出单独成组（PLAN-A2A 后续），
              折叠态沿用 collapsedProjects（哨兵 id 各自独立记忆） */}
          {!searchActive && feishuSessions.length > 0 && (
            <div className="sidebar__channel-group">
              {renderSectionHead(FEISHU_ID, '飞书', feishuSessions.length, <Icon.Chat />)}
              {!collapsedProjects.has(FEISHU_ID) && renderGroupSessions(FEISHU_ID, feishuSessions)}
            </div>
          )}
          {!searchActive && a2aSessions.length > 0 && (
            <div className="sidebar__channel-group">
              {renderSectionHead(A2A_ID, 'A2A', a2aSessions.length, <Icon.Project />)}
              {!collapsedProjects.has(A2A_ID) && renderGroupSessions(A2A_ID, a2aSessions)}
            </div>
          )}

          {/* 已归档分区（「删除」的新语义：隐藏不删，可恢复）；搜索态下归档匹配并入平铺结果 */}
          {!searchActive && archivedSessions.length > 0 && (
            <div className="sidebar__archived">
              <button
                type="button"
                className="sidebar__section-bar"
                data-tip={archivedCollapsed ? '展开' : '折叠'}
                aria-expanded={!archivedCollapsed}
                onClick={() => toggleProjectCollapse(ARCHIVED_ID)}
              >
                <span className="sidebar__nav-title">
                  <span className="sidebar__section-icon sidebar__section-icon--archived" aria-hidden="true"><Icon.Archive /></span>
                  已归档
                  <span className="sidebar__section-count">{archivedSessions.length}</span>
                </span>
                <span className={`sidebar__project-chevron ${archivedCollapsed ? '' : 'sidebar__project-chevron--open'}`}>
                  <Icon.Chevron />
                </span>
              </button>
              {!archivedCollapsed && archivedSessions.map(renderArchivedSession)}
            </div>
          )}

          {/* 已归档项目分组（「删除项目」的新语义）：只露条目数，不露会话；可整体恢复到项目列表 */}
          {archivedProjects.length > 0 && (
            <div className="sidebar__archived-projects">
              <button
                type="button"
                className="sidebar__section-bar"
                data-tip={archivedProjectsCollapsed ? '展开' : '折叠'}
                aria-expanded={!archivedProjectsCollapsed}
                onClick={() => toggleProjectCollapse(ARCHIVED_PROJECTS_ID)}
              >
                <span className="sidebar__nav-title">
                  <span className="sidebar__section-icon sidebar__section-icon--archived" aria-hidden="true"><Icon.ArchiveBox /></span>
                  已归档项目
                  <span className="sidebar__section-count">{archivedProjects.length}</span>
                </span>
                <span className={`sidebar__project-chevron ${archivedProjectsCollapsed ? '' : 'sidebar__project-chevron--open'}`}>
                  <Icon.Chevron />
                </span>
              </button>
              {!archivedProjectsCollapsed && archivedProjects.map((p) => (
                <div key={p.id} className="sidebar__archived-project-row">
                  <span className="sidebar__session-title" data-tip={`已归档 · ${p.sessionCount} 条会话`}>{p.name}</span>
                  <span className="sidebar__project-count">{p.sessionCount}</span>
                  <button type="button" className="sidebar__session-del" data-tip="恢复到项目列表"
                    onClick={() => void restoreProject(p.id)}>
                    <Icon.Restore />
                  </button>
                </div>
              ))}
            </div>
          )}
        </div>
      )}

      {/* 操作/移动菜单打开时的透明遮罩：点任何其他位置都收起菜单（归档确认态一并清掉） */}
      {(moveMenu || actionsMenu) && (
        <div className="sidebar__move-backdrop" onClick={() => { setMoveMenu(null); handleActionsClose() }} aria-hidden="true" />
      )}

      {/* rail 弹出菜单的遮罩 */}
      {railMenu && (
        <div className="sidebar__move-backdrop" onClick={() => setRailMenu(null)} aria-hidden="true" />
      )}

      {/* rail·历史会话浮层：全部会话平铺（含项目内，已归档单独成组），点击直达；底部新会话 */}
      {railMenu?.kind === 'history' && (
        <div className="sidebar__flyout" style={{ top: railMenu.top }}>
          <p className="sidebar__flyout-head">历史会话</p>
          <div className="sidebar__search sidebar__search--flyout">
            <span className="sidebar__search-icon" aria-hidden="true"><Icon.Search /></span>
            <input
              type="text"
              id="sidebar-search-flyout"
              name="session-search"
              role="searchbox"
              className="sidebar__search-input"
              placeholder="搜索会话标题"
              autoComplete="off"
              readOnly={!searchEditable}
              onFocus={() => setSearchEditable(true)}
              onBlur={() => setSearchEditable(false)}
              value={search}
              onChange={(e) => setSearch(e.target.value)}
            />
            {search && (
              <button type="button" className="sidebar__search-clear" onClick={() => setSearch('')} data-tip="清除" aria-label="清除搜索">
                <Icon.X />
              </button>
            )}
          </div>
          <div className="sidebar__flyout-list">
            {(searchActive ? [...matchedActive, ...matchedArchived] : [...visibleSessions, ...archivedSessions]).length === 0 && (
              <p className="sidebar__flyout-empty">{searchActive ? '无匹配会话' : '还没有会话'}</p>
            )}
            {visibleSessions.filter(matchesQuery).map((s) => (
              <RailSessionRow
                key={s.id}
                session={s}
                active={s.id === sessionId}
                live={liveSessionIds.has(s.id)}
                done={doneSessionIds.has(s.id)}
                tip={tooltipOf(s)}
                renamingValue={renaming?.id === s.id ? renaming.value : null}
                menuOpen={actionsMenu?.sessionId === s.id}
                onSwitch={railSwitch}
                onActionsOpen={handleActionsOpen}
                onRestore={restoreSession}
                onRenameInput={handleRenameInput}
                onRenameSubmit={handleRenameSubmit}
                onRenameCancel={handleRenameCancel}
              />
            ))}
            {archivedSessions.filter(matchesQuery).length > 0 && (
              <>
                <p className="sidebar__flyout-head sidebar__flyout-head--group">已归档</p>
                {archivedSessions.filter(matchesQuery).map((s) => (
                  <RailSessionRow
                    key={s.id}
                    session={s}
                    active={s.id === sessionId}
                    live={false}
                    done={false}
                    tip={tooltipOf(s, true)}
                    variant="archived"
                    renamingValue={null}
                    menuOpen={false}
                    onSwitch={railSwitch}
                    onActionsOpen={handleActionsOpen}
                    onRestore={restoreSession}
                    onRenameInput={handleRenameInput}
                    onRenameSubmit={handleRenameSubmit}
                    onRenameCancel={handleRenameCancel}
                  />
                ))}
              </>
            )}
          </div>
          <button
            type="button"
            className="sidebar__flyout-foot"
            onClick={() => { newSession(); setRailMenu(null); goChat() }}
          >
            <Icon.Plus />新会话
          </button>
        </div>
      )}

      {/* rail·项目浮层：项目行可展开看会话清单（点击续聊），行尾 + 直接基于项目建会话；底部新建项目 */}
      {railMenu?.kind === 'projects' && (
        <div className="sidebar__flyout" style={{ top: railMenu.top }}>
          <p className="sidebar__flyout-head">项目</p>
          <div className="sidebar__flyout-list">
            {projects.length === 0 && <p className="sidebar__flyout-empty">还没有项目</p>}
            {projects.map((p) => {
              const list = byProject.get(p.id) ?? []
              const expanded = expandedProjects.has(p.id)
              return (
                <div key={p.id} className="sidebar__flyout-group">
                  <div className="sidebar__flyout-item">
                    <button
                      type="button"
                      className="sidebar__flyout-main-btn"
                      onClick={() => toggleProjectExpand(p.id)}
                      data-tip={p.dirs.length ? p.dirs.join(' ; ') : p.name}
                    >
                      <span className={`sidebar__flyout-chevron ${expanded ? 'sidebar__flyout-chevron--open' : ''}`}>
                        <Icon.Chevron />
                      </span>
                      <span className="sidebar__flyout-icon"><Icon.Project /></span>
                      <span className="sidebar__flyout-main">
                        <span className="sidebar__flyout-title">{p.name}</span>
                        <span className="sidebar__flyout-meta">{list.length} 个会话</span>
                      </span>
                    </button>
                    <button
                      type="button"
                      className="sidebar__flyout-act"
                      onClick={() => { newSession(p.id); setRailMenu(null); goChat() }}
                      data-tip="在此项目下新建会话"
                    >
                      <Icon.NewChat />
                    </button>
                  </div>
                  {expanded && (
                    <div className="sidebar__flyout-sub">
                      {list.length === 0 && <p className="sidebar__flyout-subempty">暂无会话，点 + 新建</p>}
                      {list.map((s) => (
                        <RailSessionRow
                          key={s.id}
                          session={s}
                          active={s.id === sessionId}
                          live={liveSessionIds.has(s.id)}
                          done={doneSessionIds.has(s.id)}
                          tip={tooltipOf(s)}
                          variant="sub"
                          renamingValue={renaming?.id === s.id ? renaming.value : null}
                          menuOpen={actionsMenu?.sessionId === s.id}
                          onSwitch={railSwitch}
                          onActionsOpen={handleActionsOpen}
                          onRestore={restoreSession}
                          onRenameInput={handleRenameInput}
                          onRenameSubmit={handleRenameSubmit}
                          onRenameCancel={handleRenameCancel}
                        />
                      ))}
                    </div>
                  )}
                </div>
              )
            })}
          </div>
          <button
            type="button"
            className="sidebar__flyout-foot"
            onClick={() => { setRailMenu(null); openCreateDialog() }}
          >
            <Icon.Plus />新建项目
          </button>
        </div>
      )}

      {/* 会话操作/移动菜单（根级实例，宽栏行与 rail 浮层行共用同一套） */}
      {actionsMenu && menuSession && renderActionsMenu(menuSession, actionsMenu)}
      {moveMenu && moveSession && renderMoveMenu(moveSession, moveMenu)}

      <ProjectDialog open={dialogOpen} project={editingProject} onClose={() => setDialogOpen(false)} />
      <AboutDialog open={aboutOpen} onClose={() => setAboutOpen(false)} />

      {/* 场景中心（快捷动作已迁至输入框上方 chip 行）；rail 态图标在上文字在下 */}
      <nav className="sidebar__nav">
        {/* 场景中心：personal agent 场景化功能的聚合入口（切 uiStore.view → ChatWindow 渲染场景页） */}
        <button
          type="button"
          className={`sidebar__nav-item ${view === 'scenes' ? 'sidebar__nav-item--active' : ''}`}
          onClick={() => setView('scenes')}
          data-tip="场景中心"
        >
          <span className="sidebar__nav-icon"><Icon.Scenes /></span>
          <span>场景中心</span>
        </button>
        {/* 用量统计：LLM token 与工具调用的账本页面（PLAN-USAGE-STATS） */}
        <button
          type="button"
          className={`sidebar__nav-item ${view === 'stats' ? 'sidebar__nav-item--active' : ''}`}
          onClick={() => setView('stats')}
          data-tip="用量统计"
        >
          <span className="sidebar__nav-icon"><Icon.Stats /></span>
          <span>用量统计</span>
        </button>
      </nav>

      {/* 底部；rail 态缩成状态点+短文字，仍钉在底部 */}
      {!collapsed && !rail && (
        <div className="sidebar__footer">
          <div className={`sidebar__footer-status ${online === false ? 'sidebar__footer-status--down' : ''}`}>
            <span className={`sidebar__dot ${online === false ? 'sidebar__dot--down' : ''}`} />
            <span>{online === null ? '检测中…' : online ? '服务在线' : '服务离线'}</span>
          </div>
          <button
            type="button"
            className="sidebar__footer-ver sidebar__footer-ver--btn"
            onClick={() => setAboutOpen(true)}
            data-tip="查看版本与运行信息"
          >
            {appVersion ? `v${appVersion}` : 'v—'} · AI 助手
          </button>
        </div>
      )}
      {rail && (
        /* rail（窄菜单）态：设置入口与在线状态一起钉在侧栏底部，设置在其上方（2026-12-17） */
        <div className="sidebar__rail-bottom">
          <button
            type="button"
            className="sidebar__rail-settings"
            onClick={() => window.dispatchEvent(new CustomEvent('himate:toggle-shortcuts-help'))}
            data-tip="快捷键（Ctrl+/）"
            aria-label="快捷键"
          >
            <Icon.Keyboard />
          </button>
          <button
            type="button"
            className="sidebar__rail-settings"
            onClick={() => window.dispatchEvent(new Event('open-settings'))}
            data-tip="设置"
            aria-label="设置"
          >
            <Icon.Settings />
          </button>
          <div className={`sidebar__rail-foot ${online === false ? 'sidebar__rail-foot--down' : ''}`} data-tip={(online === null ? '检测中…' : online ? '服务在线' : '服务离线') + (appVersion ? ` · v${appVersion}` : '')}>
            <span className={`sidebar__rail-dot ${online === false ? 'sidebar__rail-dot--down' : ''}`} />
            <span className={`sidebar__rail-status ${online === false ? 'sidebar__rail-status--down' : ''}`}>
              {online === null ? '检测中' : online ? '在线' : '离线'}
            </span>
          </div>
        </div>
      )}
    </aside>
  )
}

export { Icon }
