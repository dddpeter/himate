import type { ScenePayload } from '../types'
import { findScene } from './registry'
import './scenes.scss';

/**
 * 消息内场景卡分发器（MessageItem 渲染链路挂载点）。
 *
 * <p>按 scene.type 的前缀在注册表（scenes/registry.ts）里找场景定义，
 * 未知场景渲染兜底卡（展示原始 type，不渲染内部数据——场景数据只对注册场景可见）。
 */
export default function SceneCard({ scene }: { scene: ScenePayload }) {
  const def = findScene(scene.type)
  if (!def) {
    return (
      <div className="scene-card scene-card--unknown">
        <span className="scene-card__badge scene-card__badge--muted">场景</span>
        <span className="scene-card__unknown-type">{scene.type}</span>
      </div>
    )
  }
  const Card = def.Card
  return <Card scene={scene} />
}
