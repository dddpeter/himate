package top.dddpeter.himate.llm;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 输出重复循环检测器（收尾式中断的检测层，2026-12-12）：流式增量扫描模型输出，
 * 判定「同一段内容在短跨度内反复出现」的生成循环。
 *
 * <p>事故形态（2026-12-11）：纯推理打转——单次响应内同一段分析（「让我检查 newToken()…」）
 * 循环重复十几遍，全程无工具调用，{@code ToolRepetitionGuard} 的工具重放闸够不着
 * （没有工具调用可拦），模型一路烧到输出上限。纯文本响应中途无法给模型注入引导
 * （一次请求已在流式生成中），只能展示侧止损 + 自然收尾——即「收尾式中断」：
 * 触发后调用方停止把该通道后续内容推给用户，补一条说明，流自然完成，收尾链路零改动。
 *
 * <p>算法：段落级重复计数。流式文本按空行边界（\n{2,}）切出完整段，归一（剥全部
 * 空白 + 小写）后按哈希计数；同一段出现 ≥ {@link #TRIGGER_COUNT} 次即判定循环。
 * 段内容天然是完整重复单元（模型打转时重发整段），计数直接命中，无滑动窗口的
 * 相位对齐延迟；滑动跟踪最近 {@link #KEEP_SEGS} 段，更早的历史不复燃——最终回答
 * 里对先前内容的合法复述（一两次）不会误判。无空行的墙状重复（同句无限拼接、
 * 段落边界迟迟不出现）由句切兜底：缓冲超过 {@link #WALL_FLUSH_CHARS} 仍无段落
 * 边界，按句末标点逐句切开计数。
 *
 * <p>检测必然滞后一个重复单元（第 3 遍完整写出后才判定）——止损丢掉的是第 4 遍
 * 起的内容，事故样本重复十几遍，损失可控。未做近似重复（编辑距离/相似度）检测：
 * v1 只拦逐字重复（事故样本即逐字循环），近似重复误报风险高，留待真实样本再定。
 *
 * <p>线程契约：langchain4j 流回调按事件序串行，feed 无并发；synchronized 仅作防御。
 * 单实例只服务一个通道（thinking / content 分开实例，互不串扰）。
 */
public final class OutputRepetitionDetector {

    /** 段落边界：连续两个及以上换行。 */
    private static final Pattern PARA_BREAK = Pattern.compile("\n{2,}");
    /** 句末标点（墙状重复兜底的强制切分点）。 */
    private static final Pattern SENT_END = Pattern.compile("[。！？.!?；;]");
    /** 归一后最短计数段：过短的重复（「好的。」「继续」）不算循环。 */
    static final int MIN_SEG_CHARS = 24;
    /** 触发阈值：同一完整段出现第 3 次 → 循环。 */
    static final int TRIGGER_COUNT = 3;
    /** 保留段数：最近 64 个完整段——更早的历史不复燃，防最终总结合法复述被误判。 */
    static final int KEEP_SEGS = 64;
    /** 无边界缓冲上限：超过即强制按句切（墙状重复兜底）。 */
    static final int WALL_FLUSH_CHARS = 512;

    private final StringBuilder pending = new StringBuilder();
    /** 已计数完整段的滑窗（FIFO 出窗减计数）。 */
    private final ArrayDeque<Integer> segWindow = new ArrayDeque<>();
    private final Map<Integer, Integer> counts = new HashMap<>();
    private boolean triggered;

    /**
     * 喂入一段增量。
     *
     * @return true = 本次喂入使循环判定首次成立（此后本实例永远返回 false，调用方应止损）
     */
    public synchronized boolean feed(String delta) {
        if (triggered || delta == null || delta.isEmpty()) {
            return false;
        }
        pending.append(delta);
        drainParagraphs();
        return triggered;
    }

    /** 是否已触发（触发后保持 true）。 */
    public synchronized boolean triggered() {
        return triggered;
    }

    /** 响应边界重置（新一轮 LLM 响应开始）：清空累积与计数，不复用上一响应的历史。 */
    public synchronized void reset() {
        pending.setLength(0);
        segWindow.clear();
        counts.clear();
        triggered = false;
    }

    /** 切出 pending 中所有已封闭段（空行边界）计数；墙状缓冲超限时按句切分兜底。 */
    private void drainParagraphs() {
        int brk;
        while ((brk = nextParaBreak(pending)) >= 0 && !triggered) {
            String seg = pending.substring(0, brk);
            pending.delete(0, brk + 2);
            countSeg(seg);
        }
        if (triggered) {
            return;
        }
        // 墙状兜底：无段落边界的连续长缓冲，按句末标点逐句切分计数（保留尾部未完句继续累积）
        if (pending.length() > WALL_FLUSH_CHARS) {
            int flushEnd = -1;
            Matcher m = SENT_END.matcher(pending);
            while (m.find()) {
                flushEnd = m.end();
            }
            if (flushEnd > 0) {
                String flushed = pending.substring(0, flushEnd);
                pending.delete(0, flushEnd);
                Matcher sm = SENT_END.matcher(flushed);
                int prev = 0;
                while (sm.find() && !triggered) {
                    countSeg(flushed.substring(prev, sm.end()));
                    prev = sm.end();
                }
            }
        }
    }

    /**
     * 计一个完整段的重复次数。
     *
     * @return true = 本次计数使循环判定成立
     */
    private boolean countSeg(String seg) {
        String norm = normalize(seg);
        // 过短段（含空段）不计：重复「好的。」「继续」这类短响应不是循环
        if (norm.length() < MIN_SEG_CHARS) {
            return false;
        }
        Integer key = norm.hashCode();
        counts.merge(key, 1, Integer::sum);
        segWindow.addLast(key);
        if (segWindow.size() > KEEP_SEGS) {
            Integer evicted = segWindow.removeFirst();
            counts.computeIfPresent(evicted, (k, n) -> n <= 1 ? null : n - 1);
        }
        if (counts.get(key) >= TRIGGER_COUNT) {
            triggered = true;
            return true;
        }
        return false;
    }

    /** 下一个段落边界（≥2 连续换行）位置；无则 -1。 */
    private static int nextParaBreak(StringBuilder sb) {
        for (int i = 0; i < sb.length() - 1; i++) {
            if (sb.charAt(i) == '\n' && sb.charAt(i + 1) == '\n') {
                return i;
            }
        }
        return -1;
    }

    /** 归一：剥全部空白 + 小写。 */
    private static String normalize(String s) {
        return s.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }
}
