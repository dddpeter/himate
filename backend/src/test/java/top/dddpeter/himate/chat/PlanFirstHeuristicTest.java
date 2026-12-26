package top.dddpeter.himate.chat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 「复杂任务先规划」规则判定（PLAN-AUTO-PLAN-EXECUTE T1）：五条命中规则各配正反样例，
 * 钉住阈值与误判面（纯写作、闲聊、短命令不得命中）。
 */
class PlanFirstHeuristicTest {

    @Test
    void 明说要计划即命中() {
        assertEquals("explicit", PlanFirstHeuristic.reason("帮我做个计划：下个版本怎么安排"));
        assertEquals("explicit", PlanFirstHeuristic.reason("先出个方案再动手"));
    }

    @Test
    void 编号列表三项以上命中两项不命中() {
        assertEquals("list", PlanFirstHeuristic.reason("1. 检查登录页\n2. 修复样式\n3. 更新文档"));
        assertNull(PlanFirstHeuristic.reason("1. 检查登录页\n2. 修复样式"));
    }

    @Test
    void 文件路径三个命中版本号不算路径() {
        assertEquals("paths", PlanFirstHeuristic.reason(
                "帮我改一下 src/App.tsx 里的样式，顺便看看 src/index.scss 和 backend/pom.xml 要不要一起动"));
        assertNull(PlanFirstHeuristic.reason("把版本号从 1.2 升到 3.14，再看看效果"));
    }

    @Test
    void 步骤连接词累计三个命中() {
        assertEquals("sequence", PlanFirstHeuristic.reason("先打开设置页，然后切到安全标签，接着点修改密码，最后保存"));
    }

    @Test
    void 带体量动作词且够长命中短命令不命中() {
        String longOne = "重构用户模块的登录流程：把验证逻辑从控制器里抽到独立的服务类，补上单元测试，"
                + "第三方登录和验证码登录都要覆盖，改完跑一遍全量测试确认没有回归，最后更新接口文档里的说明";
        assertTrue(longOne.length() >= PlanFirstHeuristic.MIN_SCALE_LENGTH, "样例须达到体量阈值才有意义");
        assertEquals("scale", PlanFirstHeuristic.reason(longOne));
        assertNull(PlanFirstHeuristic.reason("实现一个 hello world"));
    }

    @Test
    void 长消息带工程信号命中纯写作不命中() {
        String engineering = "新增一个数据导出功能，".repeat(30);
        assertTrue(engineering.length() >= PlanFirstHeuristic.MIN_LONG_MESSAGE);
        assertEquals("long", PlanFirstHeuristic.reason(engineering));

        String writing = "请写一篇关于秋天的散文，要求语言优美、情感真挚、画面感强，".repeat(11);
        assertTrue(writing.length() >= PlanFirstHeuristic.MIN_LONG_MESSAGE);
        assertNull(PlanFirstHeuristic.reason(writing), "长文写作不是工程任务");
    }

    @Test
    void 闲聊与空消息不命中() {
        assertNull(PlanFirstHeuristic.reason("今天天气怎么样"));
        assertNull(PlanFirstHeuristic.reason("   "));
        assertNull(PlanFirstHeuristic.reason(null));
        assertFalse(PlanFirstHeuristic.shouldPlanFirst("把 README 里的错别字改一下"));
    }

    @Test
    void 明说不要规划才判定跳过() {
        assertTrue(PlanFirstHeuristic.skipPlanRequested("直接做，不用规划了"));
        assertTrue(PlanFirstHeuristic.skipPlanRequested("跳过计划，现在就改"));
        assertFalse(PlanFirstHeuristic.skipPlanRequested("先出个计划"));
        assertFalse(PlanFirstHeuristic.skipPlanRequested(null));
    }
}
