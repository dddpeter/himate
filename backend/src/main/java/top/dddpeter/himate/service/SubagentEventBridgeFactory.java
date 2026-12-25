package top.dddpeter.himate.service;

import org.springframework.stereotype.Component;

/**
 * 子代理过程事件桥门面（PLAN-SUBAGENT-VISUAL）。
 *
 * <p>{@link StreamHub} 是包私有类（service 包内），{@code ScoutService} 在
 * {@code agent.scout} 包，拿不到它——本门面放在 service 包里做一次转手：
 * 对外只暴露「按会话建桥」与「建工具转发包装」，不把 StreamHub 类型泄露出去。
 *
 * <p>无活动流时返回 null（子代理照旧只落库审计，不因可视化被打断）。
 */
@Component
public class SubagentEventBridgeFactory {

    private final HiMateService hiMateService;

    /**
     * 构造器参数 @Lazy：{@code HiMateService → AssistantRegistry → TodoTools → ScoutService
     * → 本工厂} 构成 bean 环（子代理链在 assistantRegistry 之下，hub 又在 hiMateService 里）。
     * 与 {@code ScoutService} 构造器的 {@code @Lazy AssistantRegistry} 同款破环手法——
     * 运行期首次取 hub 时（子代理已开跑）代理才解析真身，不影响启动。
     */
    public SubagentEventBridgeFactory(
            @org.springframework.context.annotation.Lazy HiMateService hiMateService) {
        this.hiMateService = hiMateService;
    }

    /**
     * 按主会话 id 建桥；该会话当前无活动流时返回 null。
     *
     * @param sessionId 主会话 id（子代理工具的 memoryId 就是它）
     * @param workerId  子代理标识（scout-/worker- 前缀）
     * @param tier      档位（scout/worker）
     */
    public SubagentEventBridge bridgeFor(String sessionId, String workerId, String tier) {
        StreamHub hub = hiMateService.hubForSession(sessionId);
        return hub == null ? null : new SubagentEventBridge(hub, workerId, tier);
    }
}
