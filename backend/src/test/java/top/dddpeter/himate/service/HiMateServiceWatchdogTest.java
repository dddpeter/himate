package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;

import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 前置叫停看门狗身份判定单测（评审 R1 复审）：到点时停止标记已被消费或 hub 已被新流顶替
 * → 会话已被接管，看门狗必须空转——漏掉这层会误杀健康回合或双流并发写记忆。
 */
class HiMateServiceWatchdogTest {

    private final ConcurrentHashMap<String, Boolean> stoppedTurns = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, StreamHub> streamHubs = new ConcurrentHashMap<>();
    private final StreamHub hubA = new StreamHub(null, "msg", null, null, "");
    private final StreamHub hubB = new StreamHub(null, "msg2", null, null, "");

    @Test
    void 幽灵仍在_标记与hub都在_不跳过() {
        stoppedTurns.put("s", Boolean.TRUE);
        streamHubs.put("s", hubA);
        assertFalse(HiMateService.watchdogSessionTakenOver(stoppedTurns, streamHubs, "s", hubA),
                "幽灵场景成立，看门狗应照常强制放锁");
    }

    @Test
    void 停止标记已被新回合消费_跳过() {
        streamHubs.put("s", hubA);
        assertTrue(HiMateService.watchdogSessionTakenOver(stoppedTurns, streamHubs, "s", hubA),
                "stoppedTurns 已被拿锁清掉 → 会话已接管，看门狗空转");
    }

    @Test
    void hub已被新流顶替_跳过() {
        stoppedTurns.put("s", Boolean.TRUE);
        streamHubs.put("s", hubB);
        assertTrue(HiMateService.watchdogSessionTakenOver(stoppedTurns, streamHubs, "s", hubA),
                "hub 快照不匹配 → 新回合接管，看门狗空转");
    }

    @Test
    void 会话条目完全清空_跳过() {
        assertTrue(HiMateService.watchdogSessionTakenOver(stoppedTurns, streamHubs, "s", hubA),
                "标记与 hub 均无 → 会话已收尾/删除，空转");
    }
}
