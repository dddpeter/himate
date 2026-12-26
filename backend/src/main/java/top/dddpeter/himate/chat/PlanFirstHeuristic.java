package top.dddpeter.himate.chat;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 「复杂任务先规划」的零成本规则判定（PLAN-AUTO-PLAN-EXECUTE T1）。
 *
 * <p>刻意不调模型：himate 在 LLM 分类上栽过两次（意图路由截胡；分类器撞配额致主模型正常也
 * 起不了回合）。规则只看消息自身的形态——明说要计划、步骤多、涉及文件多、带工程语义的长描述。
 * 误判代价可控（多交一份 1–2 条的简短计划），漏判由模型自判兜底（auto 阶段的轻引导）。
 *
 * <p>阈值是初版，靠 {@link PlanFirstHeuristicTest} 的正反样例钉住；要用真实历史消息回放校准。
 */
public final class PlanFirstHeuristic {

    /** 明确要求先出计划/方案。 */
    private static final String[] EXPLICIT = {
        "先规划", "做个计划", "做个方案", "制定计划", "制定方案", "写个计划", "写一份计划",
        "出个计划", "出一份计划", "出个方案", "出一份方案", "先出计划", "先出方案",
        "规划一下", "先设计", "先调研", "分步实施", "分阶段实施", "拆解任务",
    };

    /** 明说不要规划：无论当前阶段如何都退回自由执行。 */
    private static final String[] SKIP = {
        "直接做", "直接执行", "直接开始", "直接改", "不用规划", "不用计划", "不用出计划",
        "跳过计划", "跳过规划", "别规划", "别出计划", "不要计划", "不要规划",
    };

    /** 带工程体量的动作词：命中且消息达到 {@link #MIN_SCALE_LENGTH} 才触发（「修一下 typo」不算）。 */
    private static final String[] SCALE_WORDS = {
        "重构", "迁移", "评审", "审查", "排查", "批量", "逐个", "逐项", "改造", "重写", "升级",
        "实现", "落地", "对接", "集成", "端到端", "新功能", "加功能",
        "refactor", "migrate", "migration", "implement", "redesign", "overhaul",
    };

    /** 工程信号词：长消息必须同时命中其一才触发（纯写作/长文问答不算工程任务）。 */
    private static final String[] ENGINEERING_WORDS = {
        "代码", "功能", "模块", "接口", "页面", "组件", "修复", "优化", "测试", "文件", "目录",
        "脚本", "数据库", "前端", "后端", "服务", "依赖", "配置", "项目", "实现", "修改",
        "重构", "迁移", "bug", "api", "sdk",
    };

    /** 步骤连接词：出现次数累计。 */
    private static final String[] SEQUENCE_WORDS = {"然后", "接着", "随后", "其次", "最后"};

    /** 列表项：编号 / 圆点 / 「第 N 步」开头的行。 */
    private static final Pattern LIST_ITEM = Pattern.compile(
            "(?m)^\\s*(?:\\d{1,2}[.、)）]|[-*+]\\s|[(（]\\d{1,2}[)）]|第[一二三四五六七八九十\\d]+[步项条])\\s*\\S");

    /** 文件路径：带常见扩展名的路径片段（扩展名白名单，避免把版本号 1.2 当路径）。 */
    private static final Pattern FILE_PATH = Pattern.compile(
            "[\\w\\-/\\\\]+\\.(?:java|kt|kts|ts|tsx|js|jsx|mjs|py|go|rs|c|h|cpp|hpp|cc|cs|rb|php"
                    + "|swift|scala|sh|bat|ps1|cmd|md|markdown|json|ya?ml|xml|html|css|scss|less"
                    + "|sql|toml|ini|cfg|conf|properties|gradle|txt|csv|proto|vue|svelte|dart|lua)\\b",
            Pattern.CASE_INSENSITIVE);

    static final int MIN_SCALE_LENGTH = 80;
    static final int MIN_LONG_MESSAGE = 300;
    static final int MIN_LIST_ITEMS = 3;
    static final int MIN_PATHS = 3;
    static final int MIN_SEQUENCE_WORDS = 3;

    private PlanFirstHeuristic() {
    }

    /** 是否应先规划后执行（任一规则命中即真）。 */
    public static boolean shouldPlanFirst(String message) {
        return reason(message) != null;
    }

    /** 命中的规则名（日志与单测用）；不命中返回 null。 */
    public static String reason(String message) {
        if (message == null || message.isBlank()) {
            return null;
        }
        String text = message.strip();
        String lower = text.toLowerCase(Locale.ROOT);
        if (containsAny(text, EXPLICIT)) {
            return "explicit";
        }
        if (count(LIST_ITEM, text) >= MIN_LIST_ITEMS) {
            return "list";
        }
        if (count(FILE_PATH, text) >= MIN_PATHS) {
            return "paths";
        }
        if (countSequenceWords(text) >= MIN_SEQUENCE_WORDS) {
            return "sequence";
        }
        int length = text.length();
        if (length >= MIN_SCALE_LENGTH && containsAny(lower, SCALE_WORDS)) {
            return "scale";
        }
        if (length >= MIN_LONG_MESSAGE && containsAny(lower, ENGINEERING_WORDS)) {
            return "long";
        }
        return null;
    }

    /** 用户是否明说不要规划（「直接做」「跳过计划」等）。 */
    public static boolean skipPlanRequested(String message) {
        return message != null && containsAny(message.strip(), SKIP);
    }

    private static boolean containsAny(String text, String[] words) {
        for (String word : words) {
            if (text.contains(word)) {
                return true;
            }
        }
        return false;
    }

    private static int count(Pattern pattern, String text) {
        Matcher m = pattern.matcher(text);
        int n = 0;
        while (m.find()) {
            n++;
        }
        return n;
    }

    private static int countSequenceWords(String text) {
        int n = 0;
        for (String word : SEQUENCE_WORDS) {
            int from = 0;
            int idx;
            while ((idx = text.indexOf(word, from)) >= 0) {
                n++;
                from = idx + word.length();
            }
        }
        return n;
    }
}
