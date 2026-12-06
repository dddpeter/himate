package top.dddpeter.himate.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.db.AgentTurnStore;

/**
 * 启动对账：上一次进程遗留的活跃回合（RUNNING / AWAITING_APPROVAL）标记为 INTERRUPTED，
 * 其 PENDING 审批置 EXPIRED。
 *
 * <p>崩溃/重启后回合线程已死、SSE 已断，但 {@code agent_turns} 表里还躺着活跃行——
 * 不对账的话会话的「最近中断回合」查询和对账语义都缺位。分界线取**本进程构造时刻**：
 * 构造之后创建的回合必然属于本进程（Web 服务器先于 ready 事件接客的窗口内也不误伤），
 * 构造之前的一律视为上次进程遗留——严格优于按 30 秒猜测（快速重启 &lt;30s 时旧口径会把
 * 遗留行误当新回合放走）。
 */
@Component
public class AgentTurnReconciler {

    private static final Logger log = LoggerFactory.getLogger(AgentTurnReconciler.class);

    private final AgentTurnStore turnStore;
    /** 本进程构造时刻：早于此创建的活跃回合视为上次进程遗留。 */
    private final long constructedAt = System.currentTimeMillis();

    public AgentTurnReconciler(AgentTurnStore turnStore) {
        this.turnStore = turnStore;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void reconcileOnStartup() {
        try {
            int count = turnStore.interruptAllActive(System.currentTimeMillis() - constructedAt);
            if (count > 0) {
                log.info("启动对账：{} 个上次遗留的进行中回合已标记为 INTERRUPTED（其待确认审批一并失效）", count);
            }
        } catch (Exception e) {
            // 对账失败不阻断启动，下次启动会重试
            log.warn("启动对账失败（忽略）: {}", e.getMessage());
        }
    }
}
