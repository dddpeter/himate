package top.dddpeter.himate.service;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import top.dddpeter.himate.config.AiConfig;
import top.dddpeter.himate.config.ModelFactory;
import top.dddpeter.himate.db.LessonObservationStore;
import top.dddpeter.himate.db.LessonPendingStore;
import top.dddpeter.himate.model.ModelProfile;

import java.util.ArrayList;
import java.util.List;

/**
 * 会话收尾教训蒸馏（PLAN-LESSON-PIPELINE 阶段 2，短 LLM 按需调用）。
 *
 * <p>触发判定（四条全过才蒸，强信号分级——无强信号整会话零调用）：
 * <ol>
 *   <li>回合终态 COMPLETED（失败/中断的回合不蒸——那不是「修好了」而是「没跑完」）；</li>
 *   <li>本会话观察 ≥3（单次工具报错可能只是网络抖动，不足以沉淀教训）；</li>
 *   <li>强信号存在：USER_CORRECTION 或 TEST_SIGNAL 至少一条（纯 TOOL_ERROR 无配对不蒸）；</li>
 *   <li>本会话无未处置候选（PENDING=0）——确认卡没处理完不叠新批，防蒸馏风暴。</li>
 * </ol>
 *
 * <p>短调用形态照 {@link PromptSuggestionService}：默认档案 + {@code reasoning="none"} 单次
 * 调用（教训候选是 40 字标题短产物，不需要思考链）；失败静默返回空（推荐词哲学：
 * 主对话零感知）。防御式解析同款：剥 {@code <think>} 块、按 JSON 数组解析、字段缺失/
 * 越界钳制、数量上限 {@value #MAX_CANDIDATES}——产出不可解析时宁缺勿滥。
 *
 * <p>候选只是提案：落 {@code lessons_pending} 等用户确认（铁律 2：模型无直接写权，
 * 写 docs/lessons / MEMORY.md 是阶段 3 服务端的事）。
 */
@Service
public class LessonDistillService {

    private static final Logger log = LoggerFactory.getLogger(LessonDistillService.class);

    /** 触发蒸馏的最少观察条数。 */
    static final int MIN_OBSERVATIONS = 3;
    /** 单次蒸馏最多产出候选条数（数量钳制，宁缺勿滥）。 */
    static final int MAX_CANDIDATES = 3;
    /** 送进提示词的观察明细钳制条数（旧行截断保最近）。 */
    static final int MAX_PROMPT_OBSERVATIONS = 20;
    /** 单条观察明细进提示词的钳制长度。 */
    static final int MAX_OBSERVATION_CHARS = 160;
    /** title 解析钳制长度。 */
    static final int MAX_TITLE = 40;
    /** body 解析钳制长度。 */
    static final int MAX_BODY = 300;

    /** 候选记录（落库参数；sourceIds 为消费的观察 id 清单）。 */
    public record Candidate(String scope, String title, String body, Double confidence, List<Long> sourceIds) {
    }

    private final AiConfig aiConfig;
    private final ModelFactory modelFactory;
    private final LessonObservationStore observationStore;
    private final LessonPendingStore pendingStore;

    public LessonDistillService(AiConfig aiConfig, ModelFactory modelFactory,
                                LessonObservationStore observationStore, LessonPendingStore pendingStore) {
        this.aiConfig = aiConfig;
        this.modelFactory = modelFactory;
        this.observationStore = observationStore;
        this.pendingStore = pendingStore;
    }

    /**
     * 收尾蒸馏入口（永不抛异常）：判定不过 → 零 LLM 调用直接返回；
     * 判定通过 → 单次短调用产出 0-3 条候选落 pending 表。
     * 返回本次产出的候选数（调用方仅记日志，不影响任何主链路）。
     */
    public int distillFor(String sessionId, String turnId) {
        try {
            if (!shouldDistill(sessionId)) {
                return 0;
            }
            List<java.util.Map<String, Object>> observations = observationStore.listBySession(sessionId);
            ModelProfile profile = aiConfig.defaultProfile();
            if (profile == null) {
                return 0;
            }
            List<Candidate> candidates = distill(observations, profile);
            for (Candidate c : candidates) {
                pendingStore.insert(sessionId, turnId, c.scope(), c.title(), c.body(), c.confidence(),
                        sourceJson(c));
            }
            if (!candidates.isEmpty()) {
                log.info("教训蒸馏产出 {} 条候选: session={} turn={}", candidates.size(), sessionId, turnId);
            }
            return candidates.size();
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("教训蒸馏失败，静默跳过: session={} error={}", sessionId, msg);
            return 0;
        }
    }

    /** 触发判定（包内可见供单测）：COMPLETED 前置由调用方保证。 */
    boolean shouldDistill(String sessionId) {
        if (observationStore.countBySession(sessionId) < MIN_OBSERVATIONS) {
            return false;
        }
        List<java.util.Map<String, Object>> rows = observationStore.listBySession(sessionId);
        boolean strong = rows.stream().anyMatch(r -> isStrong(r.get("kind")));
        if (!strong) {
            return false;
        }
        return pendingStore.countPending(sessionId) == 0;
    }

    /** 强信号：用户纠正与测试红绿（纯 TOOL_ERROR 无配对不蒸——可能只是网络抖动）。 */
    static boolean isStrong(Object kind) {
        String k = kind == null ? "" : String.valueOf(kind);
        return LessonObservationStore.KIND_USER_CORRECTION.equals(k)
                || LessonObservationStore.KIND_TEST_SIGNAL.equals(k);
    }

    /**
     * 单次短调用蒸馏（包内可见供单测注入 mock ChatModel 路径）：prompt 给观察摘要，
     * 产出 0-3 条候选。失败/不可解析返回空。
     */
    List<Candidate> distill(List<java.util.Map<String, Object>> observations, ModelProfile profile) {
        try {
            String out = modelFactory.chatModelOf(profile, "none").chat(prompt(observations));
            return parse(out, observations);
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("教训蒸馏调用失败，静默跳过: {}", msg);
            return List.of();
        }
    }

    /** 组装提示词：观察明细（旧→新，截最旧保最近）+ 输出契约。 */
    static String prompt(List<java.util.Map<String, Object>> observations) {
        StringBuilder sb = new StringBuilder();
        sb.append("以下是同一会话中捕获的原始观察（教训原材料，按时间序，每行一条）。"
                + "请从中蒸馏出最多 ").append(MAX_CANDIDATES).append(" 条「教训」候选。\n")
                .append("教训 = 以后遇到同类场景可以少走弯路的可执行规则，不是对话摘要。\n")
                .append("要求：\n")
                .append("- scope ∈ {project, global}：影响单个项目/仓库的选 project，跨项目通用的选 global\n")
                .append("- title ≤ ").append(MAX_TITLE).append(" 字；body ≤ ").append(MAX_BODY)
                .append(" 字，须包含触发场景与正确做法\n")
                .append("- confidence ∈ [0,1]，只对高把握（≥0.5）的教训出候选\n")
                .append("- 输出纯 JSON 数组（无包装对象、无代码块围栏），每项：")
                .append("{\"scope\":\"...\",\"title\":\"...\",\"body\":\"...\",")
                .append("\"confidence\":0.8,\"sourceIds\":[1,3]}\n")
                .append("- sourceIds 填该教训依据的观察行号（下方每行开头的 #id）\n")
                .append("- 无可蒸馏内容时输出 []\n\n观察明细：\n");
        int from = Math.max(0, observations.size() - MAX_PROMPT_OBSERVATIONS);
        for (int i = from; i < observations.size(); i++) {
            sb.append('#').append(observations.get(i).get("id")).append(' ')
                    .append(lineOf(observations.get(i))).append('\n');
        }
        return sb.toString();
    }

    /** 单条观察明细行：kind/工具/配对/摘要，钳制长度。 */
    private static String lineOf(java.util.Map<String, Object> row) {
        String kind = String.valueOf(row.get("kind"));
        String tool = row.get("tool_name") == null ? "" : String.valueOf(row.get("tool_name"));
        boolean resolved = asInt(row.get("resolved")) == 1;
        String head = payloadHead(row.get("payload_json"));
        String s = "[" + kind + (tool.isEmpty() ? "" : " " + tool) + (resolved ? " 已配对" : "") + "] " + head;
        return s.length() > MAX_OBSERVATION_CHARS ? s.substring(0, MAX_OBSERVATION_CHARS) : s;
    }

    private static String payloadHead(Object payloadJson) {
        if (payloadJson == null) {
            return "";
        }
        try {
            JSONObject obj = com.alibaba.fastjson2.JSON.parseObject(String.valueOf(payloadJson));
            if (obj == null) {
                return "";
            }
            for (String key : new String[]{"messageHead", "errorHead", "head"}) {
                String v = obj.getString(key);
                if (v != null && !v.isBlank()) {
                    return v;
                }
            }
        } catch (Exception ignored) {
            // 兜底原文头
        }
        return String.valueOf(payloadJson);
    }

    /**
     * 防御式解析（同 PromptSuggestionService 哲学：宁缺勿滥）：剥 think 块/围栏 →
     * JSON 数组逐项校验（scope 白名单、title/body 非空钳制、confidence 钳 0-1、
     * sourceIds 回查存在的观察 id）→ 数量截断。
     */
    static List<Candidate> parse(String raw, List<java.util.Map<String, Object>> observations) {
        List<Candidate> out = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        String s = stripThink(raw);
        JSONArray arr = parseArray(s);
        if (arr == null) {
            return out;
        }
        java.util.Set<Long> knownIds = new java.util.HashSet<>();
        for (java.util.Map<String, Object> row : observations) {
            knownIds.add(asLong(row.get("id")));
        }
        for (int i = 0; i < arr.size() && out.size() < MAX_CANDIDATES; i++) {
            if (!(arr.get(i) instanceof JSONObject obj)) {
                continue;
            }
            String scope = obj.getString("scope");
            if (!"project".equals(scope) && !"global".equals(scope)) {
                continue;
            }
            String title = clip(obj.getString("title"), MAX_TITLE);
            String body = clip(obj.getString("body"), MAX_BODY);
            if (title.isBlank() || body.isBlank()) {
                continue;
            }
            Double confidence = clampConfidence(obj.get("confidence"));
            List<Long> sourceIds = new ArrayList<>();
            JSONArray ids = obj.getJSONArray("sourceIds");
            if (ids != null) {
                for (int j = 0; j < ids.size(); j++) {
                    Long id = asLong(ids.get(j));
                    if (id != null && knownIds.contains(id)) {
                        sourceIds.add(id);
                    }
                }
            }
            out.add(new Candidate(scope, title, body, confidence, sourceIds));
        }
        return out;
    }

    /** 剥 think 块与代码围栏，取第一个 JSON 数组片段。 */
    private static String stripThink(String raw) {
        String s = raw.replaceAll("(?s)<think\\s*>.*?</think\\s*>", "").trim();
        int open = s.indexOf("<think");
        if (open >= 0) {
            s = s.substring(0, open).trim();
        }
        // 剥 ```json 围栏（容错：模型爱裹围栏）
        s = s.replace("```json", "").replace("```", "").trim();
        return s;
    }

    /** 防御式取 JSON 数组：整体就是数组直取，否则找首个 [ 到末个 ] 的片段。 */
    private static JSONArray parseArray(String s) {
        try {
            Object parsed = com.alibaba.fastjson2.JSON.parse(s);
            if (parsed instanceof JSONArray a) {
                return a;
            }
        } catch (Exception ignored) {
            // 兜底片段截取
        }
        int open = s.indexOf('[');
        int close = s.lastIndexOf(']');
        if (open < 0 || close <= open) {
            return null;
        }
        try {
            Object parsed = com.alibaba.fastjson2.JSON.parse(s.substring(open, close + 1));
            return parsed instanceof JSONArray a ? a : null;
        } catch (Exception e) {
            log.warn("教训蒸馏输出不可解析（返回空候选）: {}", head(s));
            return null;
        }
    }

    private static Double clampConfidence(Object v) {
        if (v == null) {
            return null;
        }
        try {
            double d = Double.parseDouble(String.valueOf(v));
            return Math.max(0.0, Math.min(1.0, d));
        } catch (Exception e) {
            return null;
        }
    }

    private static String sourceJson(Candidate c) {
        JSONArray ids = new JSONArray();
        c.sourceIds().forEach(ids::add);
        return ids.toJSONString();
    }

    private static String clip(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        return t.length() > max ? t.substring(0, max) : t;
    }

    private static int asInt(Object v) {
        return v instanceof Number n ? n.intValue() : 0;
    }

    private static Long asLong(Object v) {
        return v instanceof Number n ? n.longValue() : null;
    }

    private static String head(String s) {
        return s == null ? "" : s.length() > 120 ? s.substring(0, 120) : s;
    }
}
