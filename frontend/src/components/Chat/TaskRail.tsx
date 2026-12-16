import TodoCard from './TodoCard'

/**
 * 右侧任务轨道容器（PLAN-TASK-RAIL §4.1）：浮动层，任务卡纵向堆叠。
 *
 * <p>零任务零渲染（无任何卡有内容时不占位）；窄屏（<900px）由样式收成右上角胶囊。
 * 当前仅 TodoCard（todo_write 清单）入驻，后续卡（长命令等）同构追加。
 */
export default function TaskRail() {
  return (
    <div className="task-rail" aria-label="任务轨道">
      <TodoCard />
    </div>
  )
}
