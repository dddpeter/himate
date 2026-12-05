import type { ComponentType } from 'react'
import type { ScenePayload } from '../types'
import CouponCard from './coupon/CouponCard'
import CouponPanel from './coupon/CouponPanel'
import { MeituanLogo } from './coupon/MeituanLogo'
import { fetchCouponStatus } from '../api/client'

/**
 * 场景注册表（PLAN-MEITUAN-COUPON 场景化前端框架，v1.5 规模化重设计）。
 *
 * <p>personal agent 的场景化功能统一在此注册：消息内卡片（Card）与场景中心面板（Panel）。
 * 新增场景 = 在 src/scenes/<name>/ 下实现组件 + 在 SCENES 追加一行，核心渲染链路与
 * 场景中心零改动。设计目标：**几十到几百个场景**下依然可用——场景中心靠
 * 分类（category）+ 搜索 + 卡片网格承载规模，不依赖平铺 tab。
 *
 * <p>信封契约：后端工具返回 {"copy","scene":{"type":"<sceneId>.<variant>","data":{...}}}，
 * 消息内卡片按 sceneId（type 的第一个 "." 前缀）分发；场景中心按 id 聚合面板。
 */
export interface SceneBadge {
  label: string
  tone: 'success' | 'warn' | 'info' | 'muted'
}

export interface SceneDef {
  /** 场景 id（信封 type 的前缀，如 coupon） */
  id: string
  /** 展示名（卡片/详情标题） */
  name: string
  /** 一句话描述（卡片副标题，搜索命中字段） */
  description: string
  /** 分类（场景中心分组筛选，如 生活服务/出行/账单；缺省「未分类」） */
  category: string
  /** 场景图标（卡片网格用；来自 Sidebar 的 Icon 集） */
  icon: ComponentType
  /** 消息内卡片渲染器（信封 → 卡片） */
  Card: ComponentType<{ scene: ScenePayload }>
  /** 场景中心详情面板渲染器 */
  Panel: ComponentType
  /**
   * 卡片徽章加载器（异步，可缺省）：返回 null/undefined 不显示徽章。
   * 建议轻量实现（一次状态 GET），场景中心首页打开时并行拉取。
   */
  status?: () => Promise<SceneBadge | null>
}

export const SCENES: SceneDef[] = [
  {
    id: 'coupon',
    name: '美团领券',
    description: '聊天触发领美团外卖券，每天一码',
    category: '生活服务',
    icon: MeituanLogo,
    Card: CouponCard,
    Panel: CouponPanel,
    status: async () => {
      const s = await fetchCouponStatus()
      if (!s) return null
      if (!s.enabled) return { label: '未开启', tone: 'muted' }
      if (s.todayClaimed) return { label: '今日已领', tone: 'success' }
      if (!s.tokenFileExists) return { label: '待绑定', tone: 'warn' }
      return { label: '未领取', tone: 'info' }
    },
  },
]

/** 卡片上的分类兜底值。 */
export const DEFAULT_CATEGORY = '未分类'

/** 按 id 找场景定义（未知前缀返回 null，由 SceneCard 走兜底卡）。 */
export function findScene(type: string): SceneDef | null {
  const id = type.split('.')[0]
  return SCENES.find((s) => s.id === id) ?? null
}
