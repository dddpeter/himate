package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 停止信号登记表单测：置位/清除/开工过期清除三态闭环（真停止语义的地基）。
 */
class StopSignalRegistryTest {

    @Test
    void 置位后可感知清除后消失() {
        StopSignalRegistry r = new StopSignalRegistry();
        assertFalse(r.isStopped("s1"), "未置位不可感知");
        r.stop("s1");
        assertTrue(r.isStopped("s1"), "置位后可感知");
        r.clear("s1");
        assertFalse(r.isStopped("s1"), "清除后不可感知");
        assertEquals(0, r.size());
    }

    @Test
    void 置位记录时刻且新回合开工过期清除() {
        StopSignalRegistry r = new StopSignalRegistry();
        r.stop("s2");
        long t = r.stoppedAtOf("s2");
        assertTrue(t > 0, "置位时刻被记录");
        // 新回合开工时刻早于置位：标记仍属于活回合，保留
        assertEquals(0, r.clearIfFresh("s2", t - 1), "开工早于置位不清除");
        assertTrue(r.isStopped("s2"));
        // 新回合开工时刻晚于置位：标记是残留（停止后从未再进工具边界），清除
        assertEquals(1, r.clearIfFresh("s2", t + 1), "开工晚于置位清除残留");
        assertFalse(r.isStopped("s2"));
    }

    @Test
    void 非法与未知会话安全空转() {
        StopSignalRegistry r = new StopSignalRegistry();
        r.stop(null);
        r.stop("");
        r.clear(null);
        assertFalse(r.isStopped(null));
        assertFalse(r.isStopped("unknown"));
        assertEquals(0, r.stoppedAtOf(null));
        assertEquals(0, r.clearIfFresh(null, 1));
        assertTrue(r.sessions().isEmpty());
    }

    @Test
    void 用户停止异常按名匹配Cause链() {
        // 工具异常经 langchain4j Future.get 包装：UserStoppedException 在 cause 链中段
        RuntimeException wrapped = new RuntimeException("Tool execution failed",
                new java.util.concurrent.ExecutionException(new UserStoppedException()));
        assertTrue(HiMateService.isUserStopped(wrapped), "cause 链中段的 UserStoppedException 可识别");
        assertTrue(HiMateService.isUserStopped(new UserStoppedException()), "顶层直接抛出可识别");
        // 反射隔离：按类名匹配（isTransientStreamError 同口径），不依赖编译期耦合
        RuntimeException byName = new RuntimeException("x",
                new RuntimeException("y") {
                    // 匿名类名不含 UserStoppedException——用名称伪造验证按名匹配分支
                });
        assertFalse(HiMateService.isUserStopped(byName), "普通异常不误判");
        assertFalse(HiMateService.isUserStopped(new IllegalStateException("timeout")));
    }
}
