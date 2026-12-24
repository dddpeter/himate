package top.dddpeter.himate.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import top.dddpeter.himate.config.AiConfig;
import top.dddpeter.himate.config.ModelFactory;
import top.dddpeter.himate.model.ModelProfile;

import java.util.List;
import java.util.Map;

/**
 * Git 面板「自动生成提交信息」：把暂存区文件清单 + staged diff 交给默认模型，
 * 写一条中文 conventional commit。
 *
 * <p>失败口径：未配置默认档案 / 暂存区为空 / 模型报错，一律回 {@code ok=false} + 可读原因，
 * 让界面直接提示并保留用户已写的内容——生成信息是锦上添花，不该让提交路径本身变脆。
 */
@Service
public class GitCommitMessageService {

    private static final Logger log = LoggerFactory.getLogger(GitCommitMessageService.class);

    /** diff 送进提示词的上限：够看改了什么，又不至于把窗口灌满。 */
    private static final int MAX_DIFF_CHARS = 6000;
    /** 文件清单最多列出的条数（大改动只列前 N 个 + 一条总数说明）。 */
    private static final int MAX_FILES = 60;
    /** 返回给界面的提交信息上限（标题 + 正文远小于此，纯防御）。 */
    private static final int MAX_MESSAGE_CHARS = 1200;

    private final GitPanelService gitPanel;
    private final AiConfig aiConfig;
    private final ModelFactory modelFactory;

    public GitCommitMessageService(GitPanelService gitPanel, AiConfig aiConfig, ModelFactory modelFactory) {
        this.gitPanel = gitPanel;
        this.aiConfig = aiConfig;
        this.modelFactory = modelFactory;
    }

    /**
     * 生成一条提交信息。
     *
     * @param path      仓库内任意路径（空则用会话默认目录）
     * @param sessionId 会话 id：解析会话所属项目目录（与面板同口径）
     * @return ok=true + message；失败 ok=false + error
     */
    public Map<String, Object> generate(String path, String sessionId) {
        ModelProfile profile = aiConfig.defaultProfile();
        if (profile == null) {
            return Map.of("ok", false, "error", "未配置默认模型档案，无法生成提交信息");
        }
        GitPanelService.StagedContext ctx = gitPanel.stagedContext(path, sessionId);
        if (ctx.error() != null) {
            return Map.of("ok", false, "error", ctx.error());
        }
        if (ctx.files().isEmpty()) {
            return Map.of("ok", false, "error", "暂存区为空：先勾选文件加入暂存区再生成");
        }
        String raw;
        try {
            raw = modelFactory.chatModelOf(profile, "none").chat(prompt(ctx.branch(), ctx.files(), ctx.diff()));
        } catch (Exception e) {
            log.warn("生成提交信息失败: {}", e.getMessage());
            return Map.of("ok", false, "error", "模型调用失败，请稍后重试");
        }
        String message = clean(raw);
        if (message.isEmpty()) {
            return Map.of("ok", false, "error", "模型没有返回可用内容，请重试");
        }
        return Map.of("ok", true, "message", message);
    }

    /** 提示词：只给清单 + diff，约束格式与篇幅（不喂最近提交——风格由本仓库约定书 + 这里的规则兜底）。 */
    static String prompt(String branch, List<String> files, String diff) {
        StringBuilder sb = new StringBuilder();
        sb.append("你是 git 提交规范助手。根据下面的暂存区改动，写一条中文提交信息。\n\n");
        sb.append("要求：\n");
        sb.append("1. 第一行格式为 `<type>(<scope>): <一句话标题>`，type 取 feat/fix/docs/chore/refactor/style/test/perf 之一，")
                .append("scope 用涉及的模块/目录名，标题不超过 40 字；\n");
        sb.append("2. 需要说明为什么这么改时，空一行后写正文，最多 4 行；不复述改了哪几行、加了几个字段（diff 能看出的一概不写）；\n");
        sb.append("3. 只输出提交信息本身，不要解释、不要代码块标记。\n\n");
        if (branch != null && !branch.isBlank()) {
            sb.append("当前分支：").append(branch).append('\n');
        }
        sb.append("暂存区文件（").append(files.size()).append(" 个）：\n");
        for (int i = 0; i < Math.min(files.size(), MAX_FILES); i++) {
            sb.append("- ").append(files.get(i)).append('\n');
        }
        if (files.size() > MAX_FILES) {
            sb.append("- …还有 ").append(files.size() - MAX_FILES).append(" 个\n");
        }
        sb.append("\ndiff（已截断）：\n").append(trimDiff(diff));
        return sb.toString();
    }

    /** diff 超过上限时截断并加标记（不切在半个代理对上无所谓——模型只需要看懂大意）。 */
    static String trimDiff(String diff) {
        if (diff == null) {
            return "";
        }
        if (diff.length() <= MAX_DIFF_CHARS) {
            return diff;
        }
        return diff.substring(0, MAX_DIFF_CHARS) + "\n…（diff 已截断）";
    }

    /** 清洗模型输出：去代码块围栏、去「提交信息：」前缀、去首尾引号、限长。 */
    static String clean(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        // 只在「首行是围栏开头 且 末行是围栏结尾」配对时剥离整体包裹；正文内嵌的 ```
        // 代码块不是包裹层，不能动——旧逻辑 lastIndexOf 会把首行标题之后的内容整体切掉
        if (s.startsWith("```") && s.endsWith("```")) {
            int nl = s.indexOf('\n');
            if (nl >= 0) {
                s = s.substring(nl + 1, s.length() - 3);
            }
        }
        s = s.trim();
        for (String prefix : List.of("提交信息：", "提交信息:", "commit message:", "Commit message:", "Commit Message:")) {
            if (s.startsWith(prefix)) {
                s = s.substring(prefix.length()).trim();
                break;
            }
        }
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            s = s.substring(1, s.length() - 1).trim();
        }
        if (s.length() > MAX_MESSAGE_CHARS) {
            s = s.substring(0, MAX_MESSAGE_CHARS);
        }
        return s.trim();
    }
}
