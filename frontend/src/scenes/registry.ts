import type { ComponentType } from 'react'
import type { ScenePayload } from '../types'
import CouponCard from './coupon/CouponCard'
import CouponPanel from './coupon/CouponPanel'

/**
 * 场景注册表（PLAN-MEITUAN-COUPON 场景化前端框架）。
 *
 * <p>personal agent 的场景化功能统一在此注册：消息内卡片（Card）与场景中心面板（Panel）。
 * 新增场景 = 在 src/scenes/<name>/ 下实现组件 + 在 SCENES 追加一行，核心渲染链路零改动。
 *
 * <p>信封契约：后端工具返回 {"copy","scene":{"type":"<sceneId>.<variant>","data":{...}}}，
 * 消息内卡片按 sceneId（type 的第一个 "." 前缀）分发；场景中心按 id 聚合面板。
 */
export interface SceneDef {
  /** 场景 id（信封 type 的前缀，如 coupon） */
  id: string
  /** 展示名（场景中心导航） */
  name: string
  /** 一句话描述（场景中心副标题） */
  description: string
  /** 消息内卡片渲染器（信封 → 卡片） */
  Card: ComponentType<{ scene: ScenePayload }>
  /** 场景中心面板渲染器 */
  Panel: ComponentType
}

export const SCENES: SceneDef[] = [
  {
    id: 'coupon',
    name: '美团领券',
    description: '聊天触发领美团外卖券，每天一码',
    Card: CouponCard,
    Panel: CouponPanel,
  },
]

/** 按信封 type 找场景定义（未知前缀返回 null，由 SceneCard 走兜底卡）。 */
export function findScene(type: string): SceneDef | null {
  const id = type.split('.')[0]
  return SCENES.find((s) => s.id === id) ?? null
}
