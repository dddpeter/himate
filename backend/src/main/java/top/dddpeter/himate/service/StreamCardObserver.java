package top.dddpeter.himate.service;

/**
 * 流式回合观察者（PLAN-FEISHU-STREAMING-CARD §3.2）：飞书流式卡片等非 SSE 订阅面从
 * {@link HiMateService#chatStreamObserved} 挂进既有 TokenStream 链路，接收与本地聊天窗
 * 完全同源的事件（同一条流，两个订阅面互不干扰）。
 *
 * <p>实现方约定：所有回调必须快操作（只做状态更新与提交，网络调用走自己的线程）；
 * {@link #onFinal} 保证全局恰好一次（notifyObserverFinal 幂等 + 实现方 done 双守卫），
 * 且<b>永不抛异常、不阻塞调用线程</b>——终态收尾（封卡等网络动作）由实现方自行异步完成。
 *
 * <p>依赖方向：接口在 service 包、实现在 channel 包（channel → service 单向，不成环）。
 */
public interface StreamCardObserver {

    /** 正文增量 token（onPartialResponse 同点，与本地聊天窗同一来源）。 */
    void onToken(String token);

    /** 思考流增量（onPartialThinking 同点，增量语义由实现方累积）。 */
    void onThinking(String text);

    /** 工具边界（beforeToolExecution 同点）——实现方补段落分隔，与 hub.ensureParagraphBreak 视觉一致。 */
    void onBeforeTool();

    /** 工具调用开始（beforeToolExecution 同点）。 */
    void onToolCall(String id, String name, String args, int round);

    /** 工具调用结束（onToolExecuted 同点）；durationMs 起点缺失时为 null。 */
    void onToolResult(String id, String name, String output, Long durationMs);

    /** agent 轮次推进（roundTracker 回调同点）。 */
    void onRound(int round);

    /**
     * 会话记忆折叠进度（AutoCompactingChatMemory.CompactionListener 同点）。
     * phase ∈ compacting/compacted/compaction_failed/degraded——compacting 期间模型请求被
     * 挡在折叠后（同步 add()），卡片必须有可见状态否则用户以为卡死（2026-12-10 飞书反馈）。
     * 实现方自行节流，失败静默。
     */
    default void onCompaction(String phase, int messageCount, int estTokens) {
    }

    /**
     * 生成中插话上卡（渠道观察者专属；桌面走 SSE interjected 气泡标记）。
     * 文本已经 {@code registry.injectInterjection} 注入活跃流，模型从下一轮看到——
     * 旧卡面板推一行「📩 已插话」即可（不建新卡、不推进游标），失败静默。
     */
    default void onInterjection(String text) {
    }

    /**
     * 回合用量（onCompleteResponse 同点，终态封卡 footer 展示用）。载荷键：
     * {@code model / reasoningEffort(可缺省) / inputTokens / outputTokens / cachedTokens(可缺省) /
     * contextTokens(可缺省) / contextWindow(可缺省) / rounds / durationMs}，值可能缺项，实现方判空。
     */
    void onUsage(java.util.Map<String, Object> usage);

    /** 危险操作确认卡出现（面板提示行用；v1 不做远端批准）。 */
    void onConfirmRequired(String confirmId, String description, String kind);

    /**
     * 回合终态（全局恰好一次）。
     *
     * @param fullText    权威收尾正文；null=用实现方自身 onToken 累积值（媒体等同步分支才非空）
     * @param errorCode   null=正常完成；USER_STOPPED/SESSION_BUSY/BUDGET_EXHAUSTED/
     *                    UPSTREAM_TRANSIENT/UPSTREAM_PARAM_ERROR/UPSTREAM_FAIL/INTERNAL
     * @param errorMessage 面向人的错误文案（可空）
     */
    void onFinal(String fullText, String errorCode, String errorMessage);
}
