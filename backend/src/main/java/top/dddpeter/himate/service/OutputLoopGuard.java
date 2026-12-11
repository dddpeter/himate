package top.dddpeter.himate.service;

import java.util.concurrent.atomic.AtomicBoolean;
import top.dddpeter.himate.llm.OutputRepetitionDetector;

/**
 * 回合级输出循环守卫（收尾式中断的检测+止损状态，2026-12-12）：thinking / content
 * 双通道各持一个 {@code top.dddpeter.himate.llm.OutputRepetitionDetector}，触发即标记
 * 该通道静音——后续内容不再转发给用户。触发侧动作（正文说明一次 + 下一轮换行动引导
 * 注入）由 {@code HiMateService.handleOutputLoopDetected} 执行；本类只管检测与静音状态，
 * 让 streamToken 保持精简（Checkstyle 方法行数上限）。
 *
 * <p>收尾式中断口径：不抛异常不发 error——静音后流自然 onComplete 收尾，回合终态
 * 正常 COMPLETED；响应边界（onIntermediateResponse）整体复位，每个 LLM 响应独立判定。
 * 防护开关（{@code agent.loop-guard.enabled}，默认开）关闭时全部通道恒 PASS。
 */
final class OutputLoopGuard {

    /** 单次 feed 的处置结果。 */
    enum Step {
        /** 正常放行（未触发且未静音）。 */
        PASS,
        /** 已静音（此前触发过，本次内容丢弃）。 */
        BLOCKED,
        /** 本次触发循环判定（自动静音，调用方执行触发侧动作）。 */
        TRIGGERED
    }

    private final OutputRepetitionDetector contentDetector;
    private final OutputRepetitionDetector thinkingDetector;
    private final AtomicBoolean contentMuted = new AtomicBoolean(false);
    private final AtomicBoolean thinkingMuted = new AtomicBoolean(false);
    /** 整条流只广播一次触发说明（thinking / content 先后触发不重复说明）。 */
    final AtomicBoolean noticeSent = new AtomicBoolean(false);

    OutputLoopGuard(boolean enabled) {
        this.contentDetector = enabled ? new OutputRepetitionDetector() : null;
        this.thinkingDetector = enabled ? new OutputRepetitionDetector() : null;
    }

    /** 正文通道：喂入一段增量并给出处置。 */
    Step onContent(String delta) {
        return feed(contentDetector, contentMuted, delta);
    }

    /** 思考通道：喂入一段增量并给出处置。 */
    Step onThinking(String text) {
        return feed(thinkingDetector, thinkingMuted, text);
    }

    /** 响应边界复位：检测器与静音标记整体清零，新响应独立判定。 */
    void resetResponse() {
        if (contentDetector != null) {
            contentDetector.reset();
        }
        if (thinkingDetector != null) {
            thinkingDetector.reset();
        }
        contentMuted.set(false);
        thinkingMuted.set(false);
    }

    private Step feed(OutputRepetitionDetector detector, AtomicBoolean muted, String delta) {
        if (detector == null) {
            return Step.PASS;
        }
        if (muted.get()) {
            return Step.BLOCKED;
        }
        return detector.feed(delta) ? Step.TRIGGERED : Step.PASS;
    }
}
