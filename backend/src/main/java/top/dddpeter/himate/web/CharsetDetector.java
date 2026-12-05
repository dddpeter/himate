package top.dddpeter.himate.web;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 响应体字符集探测（移植自 agents-flex OKHttpUtil.decodeBody）。
 *
 * <p>顺序：Content-Type 声明的 charset → UTF-8 BOM → head 前 8KB 的
 * {@code <meta charset>} / {@code http-equiv} 声明 → 默认 UTF-8。
 * 声明路径解码后仍乱码（替换符 U+FFFD 占比超 1%，多为站点声明错误）时，
 * 对 UTF-8 / GBK / GB2312 / ISO-8859-1 逐一重解码并按
 * 「中文字符数 × 2 − 替换符数 × 10」打分取最优，解决中文页面乱码。
 */
final class CharsetDetector {

    private CharsetDetector() {
    }

    private static final Pattern META_CHARSET = Pattern.compile(
            "charset\\s*=\\s*[\"']?([A-Za-z0-9._\\-]+)", Pattern.CASE_INSENSITIVE);

    private static final Charset[] FALLBACKS = {
            StandardCharsets.UTF_8, Charset.forName("GBK"), Charset.forName("GB2312"),
            StandardCharsets.ISO_8859_1};

    /** 探测评分窗口（前 4000 字符，足够判断语种）。 */
    private static final int SCORE_WINDOW = 4000;

    /** head 里找 meta 声明的最大字节数。 */
    private static final int HEAD_BYTES = 8192;

    static String decode(String contentType, byte[] body) {
        String declared = declaredOf(contentType, body);
        if (declared != null) {
            String text = decodeWith(body, declared);
            if (text != null && !looksBroken(text)) {
                return text;
            }
        }
        // 无声明或声明解码后仍乱码：默认 UTF-8，坏了按中文得分挑最优
        String utf8 = new String(body, StandardCharsets.UTF_8);
        if (!looksBroken(utf8)) {
            return utf8;
        }
        String best = utf8;
        int bestScore = score(best);
        for (Charset charset : FALLBACKS) {
            String candidate = new String(body, charset);
            int s = score(candidate);
            if (s > bestScore) {
                best = candidate;
                bestScore = s;
            }
        }
        return best;
    }

    /** 声明来源：Content-Type 头 → UTF-8 BOM → head meta；返回字符集名或 null。 */
    private static String declaredOf(String contentType, byte[] body) {
        if (contentType != null) {
            Matcher m = META_CHARSET.matcher(contentType);
            if (m.find()) {
                return m.group(1);
            }
        }
        if (body.length >= 3 && (body[0] & 0xff) == 0xEF && (body[1] & 0xff) == 0xBB
                && (body[2] & 0xff) == 0xBF) {
            return "UTF-8";
        }
        // meta 区域用单字节字符集读，保证 ASCII 标签可定位
        String head = new String(body, 0, Math.min(body.length, HEAD_BYTES),
                StandardCharsets.ISO_8859_1);
        Matcher m = META_CHARSET.matcher(head);
        if (m.find()) {
            return m.group(1);
        }
        return null;
    }

    private static String decodeWith(byte[] body, String charsetName) {
        try {
            String normalized = charsetName.toLowerCase(Locale.ROOT).trim();
            // GB 系大小写变体归一，避免无谓的 UnsupportedCharsetException
            return new String(body, Charset.forName(normalized));
        } catch (Exception e) {
            return null;
        }
    }

    /** 是否疑似乱码：U+FFFD 替换符占比 > 1%。 */
    static boolean looksBroken(String text) {
        int bad = replacementChars(text);
        return bad > 0 && bad * 100 > Math.min(text.length(), SCORE_WINDOW);
    }

    private static int replacementChars(String text) {
        int bad = 0;
        int limit = Math.min(text.length(), SCORE_WINDOW);
        for (int i = 0; i < limit; i++) {
            if (text.charAt(i) == '\uFFFD') {
                bad++;
            }
        }
        return bad;
    }

    /** 中文（CJK 统一表意文字）字符计数 × 2 − 替换符 × 10。 */
    static int score(String text) {
        int cjk = 0;
        int bad = 0;
        int limit = Math.min(text.length(), SCORE_WINDOW);
        for (int i = 0; i < limit; i++) {
            char c = text.charAt(i);
            if (c == '\uFFFD') {
                bad++;
            } else if (c >= 0x4E00 && c <= 0x9FFF) {
                cjk++;
            }
        }
        return cjk * 2 - bad * 10;
    }
}
