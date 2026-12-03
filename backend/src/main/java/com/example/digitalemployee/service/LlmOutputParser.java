package com.example.digitalemployee.service;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * LLM 输出解析与校验器（防御式设计，Hello-Agents 第 14 章 14.5.1）。
 *
 * <p>LLM 返回 JSON 的三种常见失败模式及对策：
 * <ol>
 *   <li>夹带闲聊文本（markdown 围栏、前后解说）→ 正则抽取第一个平衡的 JSON 对象</li>
 *   <li>格式残缺（尾逗号、单引号）→ 先原样解析，失败再尝试规范化后解析</li>
 *   <li>字段缺失或非法 → 调用方对每个字段做类型/长度校验，非法即走降级路径</li>
 * </ol>
 */
@Component
public class LlmOutputParser {

    private static final Logger log = LoggerFactory.getLogger(LlmOutputParser.class);

    /** 剥离 markdown 代码围栏（```json ... ``` 或 ``` ... ```）。 */
    private static final Pattern FENCE = Pattern.compile("^\\s*```(?:json)?\\s*(.*?)\\s*```\\s*$", Pattern.DOTALL);

    /** 从任意文本中抽取第一个以 { 开始、括号平衡的 JSON 对象。 */
    private static final Pattern BALANCED_JSON = Pattern.compile("\\{[^{}]*(?:\\{[^{}]*}[^{}]*)*}");

    /**
     * 解析 LLM 输出为 JSON 对象；多级回退，全部失败返回 null（由调用方降级）。
     * <ol>
     *   <li>trim 后直接解析</li>
     *   <li>剥离 markdown 围栏后解析</li>
     *   <li>正则抽取第一个平衡 {} 块解析</li>
     *   <li>尾逗号/中文引号规范化后解析</li>
     * </ol>
     */
    public JSONObject parseLlmJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String text = raw.trim();
        JSONObject j = tryParse(text);
        if (j != null) {
            return j;
        }
        Matcher fence = FENCE.matcher(text);
        if (fence.matches()) {
            j = tryParse(fence.group(1).trim());
            if (j != null) {
                return j;
            }
        }
        Matcher balanced = BALANCED_JSON.matcher(text);
        if (balanced.find()) {
            j = tryParse(balanced.group());
            if (j != null) {
                return j;
            }
        }
        j = tryParse(normalize(text));
        if (j == null) {
            log.warn("LLM JSON 解析全部回退失败, len={}", raw.length());
        }
        return j;
    }

    private JSONObject tryParse(String s) {
        try {
            return JSON.parseObject(s);
        } catch (Exception e) {
            return null;
        }
    }

    /** 常见轻微格式问题修复：尾逗号、中文引号。 */
    private static String normalize(String s) {
        return s.replaceAll(",\\s*([}\\]])", "$1")
                .replace("“", "\"").replace("”", "\"");
    }

    /**
     * 校验字符串字段：非空且长度在上限内，否则返回 null。
     */
    public static String validString(JSONObject j, String key, int maxLen) {
        if (j == null) {
            return null;
        }
        String v = j.getString(key);
        if (v == null || v.isBlank()) {
            return null;
        }
        return v.length() > maxLen ? v.substring(0, maxLen) : v;
    }
}
