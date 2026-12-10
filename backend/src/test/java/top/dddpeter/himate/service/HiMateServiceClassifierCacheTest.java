package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;

import static org.mockito.Mockito.mock;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 意图分类器双维度缓存失效判定（41ef73d 评审补测）：
 * profileId 与 reasoningEffort 任一变更必须重建，否则设置页改了配置分类器不生效。
 */
class HiMateServiceClassifierCacheTest {

    @Test
    void 未初始化即失效() {
        assertTrue(HiMateService.classifierStale(null, "p1", "low", "p1", "low"));
    }

    @Test
    void 改档案id重建() {
        assertTrue(HiMateService.classifierStale(mock(IntentClassifier.class), "p1", "low", "p2", "low"),
                "profileId 变更必须重建");
    }

    @Test
    void 改推理强度重建() {
        assertTrue(HiMateService.classifierStale(mock(IntentClassifier.class), "p1", "low", "p1", "none"),
                "effort 变更必须重建");
        assertTrue(HiMateService.classifierStale(mock(IntentClassifier.class), "p1", "low", "p1", ""),
                "effort 清除（回退默认）也必须重建");
    }

    @Test
    void 双维度都不变复用缓存() {
        assertFalse(HiMateService.classifierStale(mock(IntentClassifier.class), "p1", "low", "p1", "low"));
    }
}
