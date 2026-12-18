package top.dddpeter.himate.hooks;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Hook matcher 编译（PLAN-HOOKS，CC 语义）：
 * <ul>
 *   <li>{@code ""} / {@code "*"} → 全匹配（无 matcher 字段的配置条目即全匹配）；</li>
 *   <li>纯字面量交替 {@code [A-Za-z0-9_|]+}（如 {@code "Bash|Read"}）→ 精确集合匹配（CC 口径）；</li>
 *   <li>其余 → 按正则整体匹配；</li>
 *   <li>坏正则 = 永不匹配（降级硬规则：配置错误不拖垮 agent，只影响该条 hook）。</li>
 * </ul>
 *
 * <p>编译结果按 matcher 字符串缓存（同配置反复调用零重复编译）。
 */
public final class HookMatcher {

    private static final Pattern LITERAL_ALTERNATION = Pattern.compile("[A-Za-z0-9_|]+");
    private static final Pattern LITERAL_SPLIT = Pattern.compile("\\|");
    private static final ConcurrentHashMap<String, Predicate<String>> CACHE = new ConcurrentHashMap<>();

    private HookMatcher() {
    }

    /** 编译 matcher（带缓存）。 */
    public static Predicate<String> compile(String matcher) {
        String key = matcher == null ? "" : matcher;
        return CACHE.computeIfAbsent(key, HookMatcher::compileFresh);
    }

    private static Predicate<String> compileFresh(String matcher) {
        String m = matcher == null ? "" : matcher.trim();
        if (m.isEmpty() || "*".equals(m)) {
            return subject -> true;
        }
        if (LITERAL_ALTERNATION.matcher(m).matches()) {
            List<String> literals = LITERAL_SPLIT.splitAsStream(m)
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .collect(Collectors.toList());
            if (literals.isEmpty()) {
                return subject -> false;
            }
            return subject -> subject != null && literals.contains(subject);
        }
        try {
            Pattern p = Pattern.compile(m);
            return subject -> subject != null && p.matcher(subject).matches();
        } catch (Exception e) {
            // 坏正则降级：永不匹配 + warn 只在编译时打一次
            return new Predicate<String>() {
                @Override
                public boolean test(String subject) {
                    return false;
                }

                @Override
                public String toString() {
                    return "invalid-regex(" + e.getMessage() + ")";
                }
            };
        }
    }
}
