package top.dddpeter.himate.channel;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Queue;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FeishuCardStreamer 生命周期单测（PLAN-FEISHU-STREAMING-CARD §3.6）：fake FeishuCardApi +
 * 同步 executor（评审 P1-2 测试缝），调用序列完全确定，覆盖开卡/节流/200850 降级/封卡三兜底/空卡。
 */
class FeishuCardStreamerTest {

    // ==================== fake 基建 ====================

    /** 同线程 executor：execute 即运行，使所有卡片网络调用发生在调用线程上，断言无需等待。 */
    private static ExecutorService directExecutor() {
        return new AbstractExecutorService() {
            @Override
            public void execute(Runnable command) {
                command.run();
            }

            @Override
            public void shutdown() {
            }

            @Override
            public List<Runnable> shutdownNow() {
                return List.of();
            }

            @Override
            public boolean isShutdown() {
                return false;
            }

            @Override
            public boolean isTerminated() {
                return false;
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) {
                return true;
            }
        };
    }

    /** fake 传输：记录全部调用；错误码队列按次注入（elementContent/updateCard/settings）。 */
    static class FakeCardApi implements FeishuCardApi {
        record Call(String op, String a, String b, Integer seq, String extra) {
        }

        final List<Call> calls = new CopyOnWriteArrayList<>();
        boolean failCreate;
        final Queue<Integer> elementFailCodes = new ConcurrentLinkedDeque<>();
        final Queue<Integer> updateFailCodes = new ConcurrentLinkedDeque<>();
        final Queue<Integer> settingsFailCodes = new ConcurrentLinkedDeque<>();

        @Override
        public ApiResult createCard(String cardJson) {
            calls.add(new Call("createCard", cardJson, null, null, null));
            return failCreate ? ApiResult.fail(99991672, "permission denied") : ApiResult.ok("card_1");
        }

        @Override
        public ApiResult sendCardMessage(String chatId, String cardId, String replyToMessageId) {
            calls.add(new Call("sendCard", chatId, cardId, null, replyToMessageId));
            return ApiResult.ok("om_1");
        }

        @Override
        public ApiResult elementContent(String cardId, String elementId, String content, int sequence) {
            calls.add(new Call("elementContent", content, elementId, sequence, null));
            Integer code = elementFailCodes.poll();
            return code == null ? ApiResult.ok(null) : ApiResult.fail(code, "err");
        }

        @Override
        public ApiResult updateCard(String cardId, String cardJson, int sequence) {
            calls.add(new Call("updateCard", cardJson, cardId, sequence, null));
            Integer code = updateFailCodes.poll();
            return code == null ? ApiResult.ok(null) : ApiResult.fail(code, "err");
        }

        @Override
        public ApiResult cardSettings(String cardId, String settingsJson, int sequence) {
            calls.add(new Call("settings", settingsJson, cardId, sequence, null));
            Integer code = settingsFailCodes.poll();
            return code == null ? ApiResult.ok(null) : ApiResult.fail(code, "err");
        }

        @Override
        public ApiResult deleteMessage(String messageId) {
            calls.add(new Call("deleteMessage", messageId, null, null, null));
            return ApiResult.ok(null);
        }

        @Override
        public ApiResult sendTextMessage(String chatId, String replyToMessageId, String text) {
            calls.add(new Call("sendText", chatId, text, null, replyToMessageId));
            return ApiResult.ok(null);
        }

        List<Call> byOp(String op) {
            return calls.stream().filter(c -> c.op().equals(op)).toList();
        }

        Call lastOp(String op) {
            List<Call> all = byOp(op);
            return all.isEmpty() ? null : all.get(all.size() - 1);
        }
    }

    private static FeishuCardStreamer newStreamer(FakeCardApi api) {
        return newStreamer(api, () -> {
        });
    }

    private static FeishuCardStreamer newStreamer(FakeCardApi api, Runnable onDone) {
        // 直接包级构造器注入同步 executor（tryCreate 恒用异步 executor，生命周期断言需要确定性）
        return new FeishuCardStreamer(api, "oc_chat", "om_trigger", "card_1", "om_1", onDone, directExecutor());
    }

    // ==================== 开卡 ====================

    @Test
    void 开卡成功先建实体再发消息引用触发消息() {
        FakeCardApi api = new FakeCardApi();
        assertNotNull(FeishuCardStreamer.tryCreate(api, "oc_chat", "om_trigger", () -> {
        }));
        assertEquals("card_1", api.byOp("sendCard").get(0).b());
        assertEquals("om_trigger", api.byOp("sendCard").get(0).extra());
        assertTrue(api.byOp("createCard").get(0).a().contains("\"streaming_mode\":true"), "初始卡带流式配置");
    }

    @Test
    void 开卡失败返回null供降级且不发消息() {
        FakeCardApi api = new FakeCardApi();
        api.failCreate = true;
        assertNull(FeishuCardStreamer.tryCreate(api, "oc_chat", "om_trigger", () -> {
        }));
        assertTrue(api.byOp("sendCard").isEmpty(), "建卡失败不应发消息");
    }

    // ==================== 正文流式与节流 ====================

    @Test
    void 首个token立即全量写answer元素() {
        FakeCardApi api = new FakeCardApi();
        FeishuCardStreamer s = newStreamer(api);
        s.onToken("你好");
        assertEquals(1, api.byOp("elementContent").size());
        assertEquals("你好", api.byOp("elementContent").get(0).a());
        assertEquals(FeishuCardJson.ANSWER_ELEMENT_ID, api.byOp("elementContent").get(0).b());
    }

    @Test
    void 节流窗内后续token不重复写过窗再写且全量语义() throws Exception {
        FakeCardApi api = new FakeCardApi();
        FeishuCardStreamer s = newStreamer(api);
        s.onToken("a");
        s.onToken("b");
        assertEquals(1, api.byOp("elementContent").size(), "200ms 节流窗内不重复写");
        TimeUnit.MILLISECONDS.sleep(FeishuCardStreamer.ANSWER_FLUSH_MS + 30);
        s.onToken("c");
        assertEquals(2, api.byOp("elementContent").size());
        assertEquals("abc", api.byOp("elementContent").get(1).a(), "每次写携带累积全文");
    }

    @Test
    void seq严格递增() throws Exception {
        FakeCardApi api = new FakeCardApi();
        FeishuCardStreamer s = newStreamer(api);
        s.onToken("1");
        TimeUnit.MILLISECONDS.sleep(FeishuCardStreamer.ANSWER_FLUSH_MS + 30);
        s.onToken("2");
        TimeUnit.MILLISECONDS.sleep(FeishuCardStreamer.ANSWER_FLUSH_MS + 30);
        s.onToken("3");
        List<Integer> seqs = api.byOp("elementContent").stream().map(FakeCardApi.Call::seq).toList();
        assertEquals(List.of(1, 2, 3), seqs);
    }

    // ==================== 200850 降级链 ====================

    @Test
    void 关流错误重开流式后重试成功不降级() {
        FakeCardApi api = new FakeCardApi();
        FeishuCardStreamer s = newStreamer(api);
        api.elementFailCodes.add(FeishuCardStreamer.STREAMING_CLOSED_CODE);
        s.onToken("恢复");
        assertEquals(2, api.byOp("elementContent").size(), "重开成功后元素重试");
        assertTrue(api.lastOp("settings").a().contains("\"streaming_mode\":true"), "reopen 走 settings API");
        assertFalse(api.byOp("updateCard").stream().anyMatch(c -> c.a().contains("\"update_multi\"")),
                "重试成功不降级");
    }

    @Test
    void 重开重试仍败降级全卡刷新() throws Exception {
        FakeCardApi api = new FakeCardApi();
        FeishuCardStreamer s = newStreamer(api);
        api.elementFailCodes.add(FeishuCardStreamer.STREAMING_CLOSED_CODE);
        api.elementFailCodes.add(FeishuCardStreamer.STREAMING_CLOSED_CODE);
        s.onToken("降级");
        FakeCardApi.Call panel = api.lastOp("updateCard");
        assertNotNull(panel);
        assertTrue(panel.a().contains("\"update_multi\""), "降级卡换 update_multi 配置");
        TimeUnit.MILLISECONDS.sleep(FeishuCardStreamer.PANEL_FLUSH_MS + 30);
        s.onToken("后续");
        assertEquals(2, api.byOp("elementContent").size(), "降级后不再写元素");
        assertTrue(api.lastOp("updateCard").a().contains("后续"), "answer 改由全卡承载");
    }

    // ==================== 面板 ====================

    @Test
    void 工具开始与完成进面板并覆盖确认提示() {
        FakeCardApi api = new FakeCardApi();
        FeishuCardStreamer s = newStreamer(api);
        s.onConfirmRequired("cf_1", "删除文件 build/", "shell");
        s.onToolCall("id1", "removeFile", "{\"path\":\"build\"}", 1);
        FakeCardApi.Call running = api.lastOp("updateCard");
        assertTrue(running.a().contains("⏳ `removeFile`（运行中）"), running.a());
        assertTrue(running.a().contains("⚠ 等待确认：删除文件 build/"));
        s.onToolResult("id1", "removeFile", "ok", 900L);
        FakeCardApi.Call done = api.lastOp("updateCard");
        assertTrue(done.a().contains("✓ `removeFile`"), done.a());
        assertTrue(done.a().contains("900ms"), "耗时随行");
        assertFalse(done.a().contains("→ ok"), "结果不上卡");
        assertFalse(done.a().contains("等待确认"), "确认已被处理，提示行清除");
    }

    // ==================== 确认 FIFO 队列（2026-12-26 项 3） ====================

    @Test
    void 两条确认排队显示序号且批准队首后下一条顶上() {
        FakeCardApi api = new FakeCardApi();
        FeishuCardStreamer s = newStreamer(api);
        s.onConfirmRequired("cf_1", "删除 build/", "shell");
        s.onConfirmRequired("cf_2", "重启服务", "shell");
        FakeCardApi.Call queued = api.lastOp("updateCard");
        assertTrue(queued.a().contains("待确认 1/2"), queued.a());
        assertTrue(queued.a().contains("删除 build/"), "队首描述上卡");
        assertEquals("cf_1", s.pendingConfirmId(), "按钮绑定队首");

        s.onConfirmSettled(true);
        FakeCardApi.Call next = api.lastOp("updateCard");
        assertTrue(next.a().contains("✓ 已批准"), "上一条结果可见");
        assertTrue(next.a().contains("重启服务"), "下一条顶上：" + next.a());
        assertEquals("cf_2", s.pendingConfirmId());
    }

    @Test
    void 队列消化完清空提示与按钮() {
        FakeCardApi api = new FakeCardApi();
        FeishuCardStreamer s = newStreamer(api);
        s.onConfirmRequired("cf_1", "删除 build/", "shell");
        s.onConfirmSettled(false);
        FakeCardApi.Call settled = api.lastOp("updateCard");
        assertTrue(settled.a().contains("✗ 已拒绝"), settled.a());
        assertFalse(settled.a().contains("等待确认"), "队列空后无提示");
        assertNull(s.pendingConfirmId());
    }

    @Test
    void 队满后第六条不进队卡面提示溢出() {
        FakeCardApi api = new FakeCardApi();
        FeishuCardStreamer s = newStreamer(api);
        for (int i = 1; i <= 6; i++) {
            s.onConfirmRequired("cf_" + i, "命令" + i, "shell");
        }
        FakeCardApi.Call full = api.lastOp("updateCard");
        assertTrue(full.a().contains("待确认 1/5"), "队列上限 5");
        assertTrue(full.a().contains("另有 1 条待确认"), "溢出计数提示");
        assertEquals("cf_1", s.pendingConfirmId());
    }

    @Test
    void 思考轮按工具边界归档且终态折叠末轮() {
        FakeCardApi api = new FakeCardApi();
        FeishuCardStreamer s = newStreamer(api);
        s.onThinking("先查一下文件。");
        s.onToolCall("id1", "readFile", "path=Main.java", 1);
        s.onToolResult("id1", "readFile", "3 处匹配", 200L);
        s.onThinking("整理答案");
        s.onFinal(null, null, null);
        FakeCardApi.Call seal = api.lastOp("updateCard");
        // 工具边界归档第一轮（✓ + 耗时），终态折叠末轮（✓，picoclaw 封口口径）
        assertTrue(seal.a().contains("✓ 第 1 轮推理"), seal.a());
        assertTrue(seal.a().contains("先查一下文件。"), seal.a());
        assertTrue(seal.a().contains("✓ 第 2 轮推理"), "末轮思考封口归档");
        assertTrue(seal.a().contains("整理答案"), seal.a());
        assertTrue(seal.a().contains("path=Main.java"), "参数摘要上卡");
        assertFalse(seal.a().contains("3 处匹配"), "结果不上卡");
    }

    @Test
    void 工具失败标红且结果走错误标签块() {
        FakeCardApi api = new FakeCardApi();
        FeishuCardStreamer s = newStreamer(api);
        s.onToolCall("id1", "shell", "cmd", 1);
        s.onToolResult("id1", "shell", "执行失败：命令超时\n详情行", 500L);
        FakeCardApi.Call done = api.lastOp("updateCard");
        assertTrue(done.a().contains("✕"), done.a());
        assertTrue(done.a().contains("'red'"), done.a());
        assertTrue(done.a().contains("执行失败：命令超时"), "错误首行上卡");
    }

    @Test
    void 等待模型行随工具反馈出现随思考清除() {
        FakeCardApi api = new FakeCardApi();
        FeishuCardStreamer s = newStreamer(api);
        s.onToolCall("id1", "readFile", "p", 1);
        s.onToolResult("id1", "readFile", "ok", 100L);
        FakeCardApi.Call waiting = api.lastOp("updateCard");
        assertTrue(waiting.a().contains("⏳ 等待模型继续…"), waiting.a());
        s.onThinking("再想想");
        FakeCardApi.Call thinking = api.lastOp("updateCard");
        assertFalse(thinking.a().contains("等待模型继续"), "思考期清除等待行");
        assertTrue(thinking.a().contains("▸ 第 1 轮推理"), thinking.a());
    }

    // ==================== 面板刷新合并（高频道不塞队列） ====================

    /** 排队式 executor：任务只入队不执行（验证「回调线程不发网络」与合并/快照时点）。 */
    private static class QueuedExecutor extends AbstractExecutorService {
        final Queue<Runnable> tasks = new ConcurrentLinkedQueue<>();

        @Override
        public void execute(Runnable command) {
            tasks.add(command);
        }

        int drain() {
            int n = 0;
            Runnable r;
            while ((r = tasks.poll()) != null) {
                r.run();
                n++;
            }
            return n;
        }

        @Override
        public void shutdown() {
        }

        @Override
        public List<Runnable> shutdownNow() {
            return List.of();
        }

        @Override
        public boolean isShutdown() {
            return false;
        }

        @Override
        public boolean isTerminated() {
            return false;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
        }
    }

    @Test
    void 思考高频事件只保留一次整卡刷新() {
        FakeCardApi api = new FakeCardApi();
        FeishuCardStreamer s = newStreamer(api);
        for (int i = 0; i < 50; i++) {
            s.onThinking("思考片段" + i + "。");
        }
        assertEquals(1, api.byOp("updateCard").size(),
                "50 个思考 token 只有首个（phase 变化）上卡，其余被 800ms 节流——否则整卡写会塞满队列");
    }

    @Test
    void 工具边界穿透思考节流立即上卡() {
        FakeCardApi api = new FakeCardApi();
        FeishuCardStreamer s = newStreamer(api);
        for (int i = 0; i < 30; i++) {
            s.onThinking("推理" + i);
        }
        assertEquals(1, api.byOp("updateCard").size());
        s.onToolCall("id1", "readFile", "p", 1);
        assertEquals(2, api.byOp("updateCard").size(), "工具开始是低频高价值变化，穿透节流立即上卡");
        assertTrue(api.lastOp("updateCard").a().contains("⏳ `readFile`（运行中）"));
    }

    @Test
    void 排队期间的状态并入执行时快照不丢最新() {
        FakeCardApi api = new FakeCardApi();
        QueuedExecutor exec = new QueuedExecutor();
        FeishuCardStreamer s = new FeishuCardStreamer(api, "oc_chat", "om_trigger", "card_1", "om_1",
                () -> {
                }, exec);
        s.onToolCall("id1", "readFile", "p", 1);
        s.onToolResult("id1", "readFile", "ok", 120L);
        s.onToolCall("id2", "shell", "cmd", 1);
        assertEquals(0, api.byOp("updateCard").size(), "回调线程只入队，不发网络");
        assertEquals(1, exec.drain(), "三个事件合并成一次刷新");
        FakeCardApi.Call only = api.lastOp("updateCard");
        assertTrue(only.a().contains("✓ `readFile`"), "执行时快照包含排队期间完成的工具: " + only.a());
        assertTrue(only.a().contains("⏳ `shell`（运行中）"), only.a());
    }

    // ==================== 封卡三兜底 ====================

    @Test
    void 正常完成封卡关流式并回调onDone() {
        FakeCardApi api = new FakeCardApi();
        AtomicBoolean finished = new AtomicBoolean(false);
        FeishuCardStreamer s = newStreamer(api, () -> finished.set(true));
        s.onToken("最终答案");
        s.onFinal(null, null, null);
        FakeCardApi.Call seal = api.lastOp("updateCard");
        assertTrue(seal.a().contains("\"streaming_mode\":false"));
        assertTrue(seal.a().contains("最终答案"));
        assertTrue(api.lastOp("settings").a().contains("最终答案"), "summary 取答案首行");
        assertTrue(finished.get(), "onDone 在封卡后执行");
    }

    @Test
    void 用量落卡footer含模型强度token上下文缓存() {
        FakeCardApi api = new FakeCardApi();
        FeishuCardStreamer s = newStreamer(api);
        s.onToken("答案");
        java.util.Map<String, Object> usage = new java.util.LinkedHashMap<>();
        usage.put("model", "glm-5.3-flash");
        usage.put("reasoningEffort", "high");
        usage.put("inputTokens", 12_345);
        usage.put("outputTokens", 678);
        usage.put("cachedTokens", 9_000);
        usage.put("contextTokens", 34_000);
        s.onUsage(usage);
        s.onFinal(null, null, null);
        FakeCardApi.Call seal = api.lastOp("updateCard");
        assertTrue(seal.a().contains("glm-5.3-flash"), seal.a());
        assertTrue(seal.a().contains("强度 高"), seal.a());
        assertTrue(seal.a().contains("↑12.3K ↓678"), seal.a());
        assertTrue(seal.a().contains("缓存 73%"), seal.a());
        assertTrue(seal.a().contains("上下文 34K"), seal.a());
    }

    @Test
    void 无用量事件footer优雅省略统计段() {
        FakeCardApi api = new FakeCardApi();
        FeishuCardStreamer s = newStreamer(api);
        s.onToken("答案");
        s.onFinal(null, null, null);
        FakeCardApi.Call seal = api.lastOp("updateCard");
        assertTrue(seal.a().contains("强度 默认"));
        assertFalse(seal.a().contains("↑"), "无用量事件不显示 token 段");
    }

    @Test
    void onFinal后的用量不回填已封卡() {
        FakeCardApi api = new FakeCardApi();
        FeishuCardStreamer s = newStreamer(api);
        s.onToken("答案");
        s.onFinal(null, null, null);
        int updates = api.byOp("updateCard").size();
        java.util.Map<String, Object> usage = new java.util.LinkedHashMap<>();
        usage.put("model", "late-model");
        s.onUsage(usage);
        assertEquals(updates, api.byOp("updateCard").size(), "done 后用量丢弃");
        assertFalse(api.lastOp("updateCard").a().contains("late-model"));
    }

    @Test
    void 超长答案封卡clamp余量分段补发() {
        FakeCardApi api = new FakeCardApi();
        FeishuCardStreamer s = newStreamer(api);
        s.onToken("字".repeat(12_000)); // ≈36KB > 24KB 预算（picoclaw B1 复现口径）
        s.onFinal(null, null, null);
        assertTrue(api.lastOp("updateCard").a().contains("⏬ 内容过长"), "卡内截断带尾注");
        assertFalse(api.byOp("sendText").isEmpty(), "余量分段补发");
        int remainderChars = api.byOp("sendText").stream()
                .mapToInt(c -> c.b() == null ? 0 : c.b().length()).sum();
        assertTrue(remainderChars > 3000, "余量确实送达");
    }

    @Test
    void final被拒走minimal兜底() {
        FakeCardApi api = new FakeCardApi();
        FeishuCardStreamer s = newStreamer(api);
        s.onToken("正常答案");
        api.updateFailCodes.add(999);
        s.onFinal(null, null, null);
        List<FakeCardApi.Call> updates = api.byOp("updateCard");
        assertEquals(2, updates.size(), "final 失败后重试 minimal");
        assertFalse(updates.get(1).a().contains("collapsible_panel"), "minimal 卡无面板");
    }

    @Test
    void minimal也被拒走全文sendText兜底() {
        FakeCardApi api = new FakeCardApi();
        FeishuCardStreamer s = newStreamer(api);
        s.onToken("保底答案");
        api.updateFailCodes.add(999);
        api.updateFailCodes.add(999);
        s.onFinal(null, null, null);
        FakeCardApi.Call fallback = api.lastOp("sendText");
        assertNotNull(fallback, "封卡彻底失败必须全文兜底（B1 零反馈绝不允许）");
        assertEquals("保底答案", fallback.b());
    }

    // ==================== 空卡与取消 ====================

    @Test
    void 空卡用户停止删卡且静默不回文案() {
        FakeCardApi api = new FakeCardApi();
        FeishuCardStreamer s = newStreamer(api);
        s.onFinal(null, "USER_STOPPED", null);
        assertNotNull(api.lastOp("deleteMessage"), "空卡撤回");
        // 评审 R2 契约锁定：撤回必须携带真实 messageId（生产 postInteractive 提取 om_xxx，
        // fake 的 ok("om_1") 即生产契约镜像——此前生产 ok(null) 时撤回必失败、卡永久残留）
        assertEquals("om_1", api.lastOp("deleteMessage").a(), "撤回携带卡片消息 id");
        assertTrue(api.byOp("sendText").isEmpty(), "停止已有命令回执，不重复发文案");
    }

    @Test
    void 空卡忙态删卡并回忙文案() {
        FakeCardApi api = new FakeCardApi();
        FeishuCardStreamer s = newStreamer(api);
        s.onFinal(null, "SESSION_BUSY", "该会话正在处理上一个请求，请稍候再发送。");
        assertNotNull(api.lastOp("deleteMessage"));
        assertEquals("该会话正在处理上一个请求，请稍候再发送。", api.lastOp("sendText").b());
    }

    @Test
    void 有内容的停止封卡带已停止脚注() {
        FakeCardApi api = new FakeCardApi();
        FeishuCardStreamer s = newStreamer(api);
        s.onToken("停前的部分输出");
        s.onFinal(null, "USER_STOPPED", null);
        assertTrue(api.lastOp("updateCard").a().contains("已停止"));
        assertTrue(api.lastOp("updateCard").a().contains("停前的部分输出"));
    }

    // ==================== 幂等 ====================

    @Test
    void onFinal全局恰好一次() {
        FakeCardApi api = new FakeCardApi();
        AtomicInteger doneCount = new AtomicInteger();
        FeishuCardStreamer s = newStreamer(api, doneCount::incrementAndGet);
        s.onToken("答案");
        s.onFinal(null, null, null);
        s.onFinal(null, "USER_STOPPED", null);
        s.onFinal(null, "SESSION_BUSY", null);
        assertEquals(1, api.byOp("updateCard").size(), "多次 onFinal 只封一次卡");
        assertEquals(1, doneCount.get());
    }
}
