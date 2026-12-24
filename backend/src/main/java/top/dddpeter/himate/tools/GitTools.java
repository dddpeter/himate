package top.dddpeter.himate.tools;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.runtime.SubprocessEnv;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 结构化 Git 工具（PLAN-GIT-TOOLS）。
 *
 * <p>把「拼 shell 字符串 + 靠模型自觉守提交纪律」换成「有类型参数 + 代码级安全闸」。git 高级操作
 * （rebase / stash / bisect / 子模块）仍走 {@link ShellTools}，本类只覆盖高频的看变更与提交推送。
 *
 * <p><b>不引入 JGit</b>：JGit 与用户 git 配置（hooks、签名、CRLF、LFS）行为不一致，排障成本高于收益；
 * 本机 git 可用时不缺，缺失时工具自报不可用即止。
 *
 * <p><b>安全口径</b>：
 * <ul>
 *   <li>总闸跟随 {@link ShellSettings#enabled()}，不设 Git 专属开关；</li>
 *   <li>仓库校验走 {@code rev-parse --show-toplevel}，以 toplevel 为 cwd，避免在上级目录扫全盘；</li>
 *   <li>允许目录复用 {@link ShellSettings#resolveCwd(String, String)}；</li>
 *   <li>只有 {@code gitCommit} 弹确认卡（唯一产生提交历史的动作）；stage/push 按定案免确认；</li>
 *   <li>敏感文件（凭证/密钥类）在 stage 与 commit 都硬拒；</li>
 *   <li>{@code --force} / {@code --hard} / {@code --amend} 不进参数面。</li>
 * </ul>
 *
 * <p><b>并发</b>：stage 与 commit 都直接读写真实索引，按 toplevel 加锁互斥，避免 {@code index.lock} 打架。
 * push 不碰索引，不持锁。
 */
@Component
public class GitTools {

    private static final Logger log = LoggerFactory.getLogger(GitTools.class);

    /** 单次命令超时（秒）：status/diff/log/stage 都是本地操作，给足但不无限等。 */
    private static final int LOCAL_TIMEOUT_SECONDS = 60;
    /** 输出上限（字符）：diff 大改动轻松几十万字符，截断后降级为 stat 摘要。 */
    private static final int MAX_OUTPUT_CHARS = 40_000;
    /** gitDiff 默认返回行数上限。 */
    private static final int DEFAULT_DIFF_LINES = 400;
    /** gitLog 默认条数。 */
    private static final int DEFAULT_LOG_LIMIT = 10;
    /** gitLog 条数硬上限。 */
    private static final int MAX_LOG_LIMIT = 100;
    /** 单文件大小上限（字节）：超过不参与 stage/commit。 */
    private static final long MAX_FILE_BYTES = 5L * 1024 * 1024;

    private final ShellSettings settings;
    private final SubprocessEnv subprocessEnv;
    private final ShellConfirmService confirmService;
    /** 确认请求的监听（流式链路据此往聊天窗口/飞书卡片推确认卡），按会话持有（对齐 ShellTools 同款机制）。 */
    private final ConcurrentHashMap<String, ConfirmNotifier> notifiers = new ConcurrentHashMap<>();

    /** 确认请求登记通知：id 已入表，界面可以立即回执。 */
    @FunctionalInterface
    public interface ConfirmNotifier {
        void onRequested(String confirmId, String description, String kind);
    }

    /** 仓库级互斥锁（key=toplevel 绝对路径）：stage 与 commit 都会改真实索引。 */
    private final ConcurrentHashMap<String, ReentrantLock> repolocks = new ConcurrentHashMap<>();

    public GitTools(ShellSettings settings, SubprocessEnv subprocessEnv, ShellConfirmService confirmService) {
        this.settings = settings;
        this.subprocessEnv = subprocessEnv;
        this.confirmService = confirmService;
    }

    // ==================== 写 ====================

    @Tool("把指定文件加入暂存区（git add）。免确认（只动本地索引，gitReset 可撤、不留历史），"
            + "但敏感文件（.env / 密钥 / 凭证类）会被硬拒。"
            + "典型用法：先 gitStage 挑选要提交的文件，再调用不带 paths 的 gitCommit 一起提交。")
    public String gitStage(
            @P(value = "要暂存的文件或目录，多个用空格分隔，如 \"src/main/a.java docs/x.md\"；"
                    + "或用 \".\" 暂存全部改动",
                    name = "paths", required = true) String paths,
            @P(value = "仓库内任意路径，留空则用会话默认目录", name = "path", required = false)
            String path,
            @ToolMemoryId Object memoryId) {
        StopCheck.throwIfStopped(memoryId);
        String gate = gate();
        if (gate != null) {
            return gate;
        }
        try {
            Repo repo = openRepo(memoryId, path);
            String[] pathspecs = splitPathspec(paths);
            if (pathspecs.length == 0) {
                return "参数错误：paths 不能为空。要暂存全部改动传 \".\"。";
            }
            String denied = rejectSensitive(pathspecs);
            if (denied != null) {
                return denied;
            }
            ReentrantLock lock = lockOf(repo);
            lock.lock();
            try {
                List<String> args = new ArrayList<>(List.of("add", "--"));
                args.addAll(List.of(pathspecs));
                CmdResult result = exec(repo, args, LOCAL_TIMEOUT_SECONDS);
                if (result.exitCode() != 0) {
                    return "git add 失败：" + firstNonBlank(result.stderr(), result.stdout());
                }
            } finally {
                lock.unlock();
            }
            return "已暂存：" + String.join(" ", pathspecs)
                    + "\n下一步：调用不带 paths 的 gitCommit 提交暂存区；或继续 gitStage 补充。";
        } catch (IllegalArgumentException | IllegalStateException e) {
            return e.getMessage();
        } catch (Exception e) {
            log.warn("gitStage 失败", e);
            return "git add 执行失败：" + message(e);
        }
    }

    @Tool("提交变更（双通道）。\n"
            + "【通道 A】传 paths：只把这些路径的内容写进这次提交，**不改变用户已有暂存区**"
            + "（内部用隔离索引，用户自己 git add 过的东西不会被带走，也不会被清掉）。"
            + "提交后自动把真实索引里这些路径的暂存状态清掉（未暂存的改动保持未暂存）。\n"
            + "【通道 B】不传 paths：提交当前暂存区（先 gitStage 挑选后的内容），暂存区为空则拒绝。\n"
            + "提交前会弹确认卡给用户看提交信息与文件清单；**本轮全部放行**是危险面的最后一道人工闸。\n"
            + "会自动排除敏感文件（.env / 密钥 / 凭证类）与超过 5MB 的文件。")
    public String gitCommit(
            @P(value = "提交信息（中文 conventional commits，如 \"fix(tools): 修正超时强杀\"）",
                    name = "message", required = true) String message,
            @P(value = "要提交的路径，多个用空格分隔。留空=提交整个暂存区",
                    name = "paths", required = false) String paths,
            @P(value = "仓库内任意路径，留空则用会话默认目录", name = "path", required = false)
            String path,
            @ToolMemoryId Object memoryId) {
        StopCheck.throwIfStopped(memoryId);
        String gate = gate();
        if (gate != null) {
            return gate;
        }
        if (message == null || message.isBlank()) {
            return "参数错误：message 不能为空。";
        }
        String commitMessage = message.strip();
        try {
            Repo repo = openRepo(memoryId, path);
            String[] pathspecs = splitPathspec(paths);
            String denied = rejectSensitive(pathspecs);
            if (denied != null) {
                return denied;
            }

            ReentrantLock lock = lockOf(repo);
            lock.lock();
            try {
                // 先把要提交的内容和文件清单算出来，供确认卡展示；两通道探测口径不同
                String plan = pathspecs.length > 0
                        ? previewByPaths(repo, pathspecs)
                        : previewStaged(repo);
                if (plan.startsWith(REJECT_PREFIX)) {
                    return plan.substring(REJECT_PREFIX.length());
                }
                String confirmDenied = confirmCommit(memoryId, commitMessage, plan);
                if (confirmDenied != null) {
                    return confirmDenied;
                }
                return pathspecs.length > 0
                        ? commitByPaths(repo, commitMessage, pathspecs)
                        : commitStaged(repo, commitMessage);
            } finally {
                lock.unlock();
            }
        } catch (IllegalArgumentException | IllegalStateException e) {
            return e.getMessage();
        } catch (Exception e) {
            log.warn("gitCommit 失败", e);
            return "git commit 执行失败：" + message(e);
        }
    }

    // ==================== 读 ====================

    @Tool("查看工作区变更（结构化摘要）：当前分支、upstream、领先/落后提交数，"
            + "以及已暂存(staged)/未暂存(unstaged)/未跟踪(untracked)三组文件清单。"
            + "提交代码前先用它确认哪些文件该进这次提交——尤其多会话并行时，"
            + "工作区里可能有别人的改动，不要一股脑全提。")
    public String gitStatus(
            @P(value = "仓库内任意路径（绝对路径或 ~ 开头），留空则用会话默认目录", name = "path", required = false)
            String path,
            @P(value = "只看这些路径的变更，如 \"src/main\" 或 \".env.example\"，留空看全部",
                    name = "pathspec", required = false)
            String pathspec,
            @P(value = "是否列出未跟踪文件，默认 true", name = "include_untracked", required = false)
            Boolean includeUntracked,
            @ToolMemoryId Object memoryId) {
        StopCheck.throwIfStopped(memoryId);
        String gate = gate();
        if (gate != null) {
            return gate;
        }
        try {
            Repo repo = openRepo(memoryId, path);
            List<String> args = new ArrayList<>(List.of("status", "--porcelain=v2", "--branch"));
            if (Boolean.FALSE.equals(includeUntracked)) {
                args.add("--untracked-files=no");
            } else {
                // all：不折叠未跟踪目录。默认的 normal 会把整目录压成 "src/"，
                // 模型看得见目录却看不见文件，无法判断该不该提交。
                args.add("--untracked-files=all");
            }
            String[] pathspecs = splitPathspec(pathspec);
            if (pathspecs.length > 0) {
                args.add("--");
                args.addAll(List.of(pathspecs));
            }
            CmdResult result = exec(repo, args, LOCAL_TIMEOUT_SECONDS);
            if (result.exitCode() != 0) {
                return "git status 失败：" + firstNonBlank(result.stderr(), result.stdout());
            }
            return renderStatus(result.stdout());
        } catch (IllegalArgumentException | IllegalStateException e) {
            return e.getMessage();
        } catch (Exception e) {
            log.warn("gitStatus 失败", e);
            return "git status 执行失败：" + message(e);
        }
    }

    @Tool("查看变更内容（unified diff）。scope 选 staged（已暂存，即将提交的内容）、"
            + "unstaged（工作区未暂存）或 all（两者合计）。大改动会自动降级为文件级统计摘要，"
            + "并提示你缩小 pathspec 或用 stat_only 直接看统计。")
    public String gitDiff(
            @P(value = "范围：staged（暂存区）/ unstaged（工作区）/ all（合计），默认 all",
                    name = "scope", required = false)
            String scope,
            @P(value = "只看这些路径的变更，如 \"src/main\"", name = "pathspec", required = false)
            String pathspec,
            @P(value = "只看文件级统计（改动行数），不返回具体 diff 内容，默认 false",
                    name = "stat_only", required = false)
            Boolean statOnly,
            @P(value = "最多返回多少行 diff，默认 400", name = "max_lines", required = false)
            Integer maxLines,
            @P(value = "仓库内任意路径，留空则用会话默认目录", name = "path", required = false)
            String path,
            @ToolMemoryId Object memoryId) {
        StopCheck.throwIfStopped(memoryId);
        String gate = gate();
        if (gate != null) {
            return gate;
        }
        try {
            Repo repo = openRepo(memoryId, path);
            String normalized = scope == null ? "all" : scope.trim().toLowerCase();
            if (!List.of("staged", "unstaged", "all").contains(normalized)) {
                return "参数错误：scope 只能是 staged / unstaged / all，收到 " + scope;
            }
            String[] pathspecs = splitPathspec(pathspec);
            boolean stat = Boolean.TRUE.equals(statOnly);
            int limit = maxLines == null ? DEFAULT_DIFF_LINES : Math.max(1, maxLines);

            if (stat) {
                return renderStat(repo, normalized, pathspecs);
            }

            StringBuilder sb = new StringBuilder();
            if ("all".equals(normalized) || "staged".equals(normalized)) {
                String staged = diffOf(repo, true, pathspecs, limit);
                if (!staged.isBlank()) {
                    sb.append("=== 已暂存（staged）===\n").append(staged);
                }
            }
            if ("all".equals(normalized) || "unstaged".equals(normalized)) {
                String unstaged = diffOf(repo, false, pathspecs, limit);
                if (!unstaged.isBlank()) {
                    if (sb.length() > 0) {
                        sb.append('\n');
                    }
                    sb.append("=== 未暂存（unstaged）===\n").append(unstaged);
                }
            }
            if (sb.length() == 0) {
                return "没有变更（scope=" + normalized
                        + (pathspecs.length > 0 ? "，pathspec=" + String.join(" ", pathspecs) : "") + "）";
            }
            return sb.toString();
        } catch (IllegalArgumentException | IllegalStateException e) {
            return e.getMessage();
        } catch (Exception e) {
            log.warn("gitDiff 失败", e);
            return "git diff 执行失败：" + message(e);
        }
    }

    @Tool("查看提交历史（紧凑单行格式）。limit 默认 10 条、最多 100；"
            + "pathspec 可只看某路径的历史；since 传如 \"2 days ago\" 或 \"2026-12-01\"。")
    public String gitLog(
            @P(value = "返回多少条，默认 10，最多 100", name = "limit", required = false) Integer limit,
            @P(value = "只看这些路径的历史", name = "pathspec", required = false) String pathspec,
            @P(value = "起始时间，如 \"2 days ago\" / \"2026-12-01\"", name = "since", required = false)
            String since,
            @P(value = "仓库内任意路径，留空则用会话默认目录", name = "path", required = false)
            String path,
            @ToolMemoryId Object memoryId) {
        StopCheck.throwIfStopped(memoryId);
        String gate = gate();
        if (gate != null) {
            return gate;
        }
        try {
            Repo repo = openRepo(memoryId, path);
            int count = limit == null ? DEFAULT_LOG_LIMIT : Math.max(1, Math.min(limit, MAX_LOG_LIMIT));
            List<String> args = new ArrayList<>(List.of("log", "--oneline", "--decorate",
                    "-n", String.valueOf(count)));
            if (since != null && !since.isBlank()) {
                args.add("--since=" + since.trim());
            }
            String[] pathspecs = splitPathspec(pathspec);
            if (pathspecs.length > 0) {
                args.add("--");
                args.addAll(List.of(pathspecs));
            }
            CmdResult result = exec(repo, args, LOCAL_TIMEOUT_SECONDS);
            if (result.exitCode() != 0) {
                return "git log 失败：" + firstNonBlank(result.stderr(), result.stdout());
            }
            String out = result.stdout().strip();
            if (out.isEmpty()) {
                // 空输出≠没历史：仓库还没有提交、或 --since 过滤后为空都会走到这里。
                // ToolRepetitionGuard 记录过模型对空输出反复换包装重发的事故，这里直接讲明原因。
                return "没有匹配的提交。可能是：（1）仓库还没有任何提交；（2）since 过滤后为空"
                        + "（当前 since=" + (since == null ? "" : since) + "）；"
                        + "（3）pathspec 过滤后为空。可去掉 since/pathspec 重试。";
            }
            return "【提交历史（最新 " + count + " 条）】\n" + out;
        } catch (IllegalArgumentException | IllegalStateException e) {
            return e.getMessage();
        } catch (Exception e) {
            log.warn("gitLog 失败", e);
            return "git log 执行失败：" + message(e);
        }
    }

    // ==================== 写：推送 ====================

    @Tool("推送当前分支到远端（git push）。免确认：推送只是搬运已提交的内容，"
            + "不改工作区、不产生历史、不删远端提交（normal push 被远端拒绝时不会覆盖任何东西）。"
            + "网络慢时单次可能跑几十秒，超时上限 300 秒。"
            + "没有 upstream 时会自动 push -u 到同名远端分支。")
    public String gitPush(
            @P(value = "远端名，默认 origin", name = "remote", required = false) String remote,
            @P(value = "仓库内任意路径，留空则用会话默认目录", name = "path", required = false)
            String path,
            @ToolMemoryId Object memoryId) {
        StopCheck.throwIfStopped(memoryId);
        String gate = gate();
        if (gate != null) {
            return gate;
        }
        try {
            Repo repo = openRepo(memoryId, path);
            String remoteName = remote == null || remote.isBlank() ? "origin" : remote.strip();
            // 不让模型传 --force / --mirror / --delete：进不了参数面就等于不存在
            String branch = currentBranch(repo);
            if (branch == null) {
                return "推送失败：当前处于分离 HEAD 状态（detached HEAD），没有分支可推。"
                        + "请先切换到具体分支。";
            }
            boolean hasUpstream = hasUpstream(repo, branch);
            List<String> args = new ArrayList<>(List.of("push"));
            if (!hasUpstream) {
                // 首次推送必须 -u，否则 git 会拒绝并提示设置 upstream
                args.add("-u");
            }
            args.add(remoteName);
            args.add(branch);
            CmdResult result = exec(repo, args, PUSH_TIMEOUT_SECONDS);
            if (result.exitCode() != 0) {
                String detail = firstNonBlank(result.stderr(), result.stdout());
                if (detail.contains("超时")) {
                    return "推送超时（>" + PUSH_TIMEOUT_SECONDS + "s）：网络或远端可能有问题。"
                            + "已推送的提交不会因此丢失，重试即可；先确认远端可达。";
                }
                return "git push 失败：" + detail;
            }
            String tracking = hasUpstream ? "" : "\n已设置 upstream（" + remoteName + "/" + branch + "）";
            return "已推送：" + branch + " → " + remoteName + tracking
                    + "\n" + firstNonBlank(result.stderr(), result.stdout()).strip();
        } catch (IllegalArgumentException | IllegalStateException e) {
            return e.getMessage();
        } catch (Exception e) {
            log.warn("gitPush 失败", e);
            return "git push 执行失败：" + message(e);
        }
    }

    /** 当前分支名；detached HEAD 返回 null。 */
    private String currentBranch(Repo repo) throws IOException, InterruptedException {
        CmdResult result = exec(repo, List.of("rev-parse", "--abbrev-ref", "HEAD"), LOCAL_TIMEOUT_SECONDS);
        if (result.exitCode() != 0) {
            return null;
        }
        String branch = result.stdout().strip();
        return branch.isEmpty() || "HEAD".equals(branch) ? null : branch;
    }

    private boolean hasUpstream(Repo repo, String branch) throws IOException, InterruptedException {
        CmdResult result = exec(repo,
                List.of("rev-parse", "--abbrev-ref", branch + "@{upstream}"), LOCAL_TIMEOUT_SECONDS);
        return result.exitCode() == 0 && !result.stdout().isBlank();
    }

    /** 推送独立超时：实测走代理时 120s 不够，300s 覆盖大仓库首推。 */
    private static final int PUSH_TIMEOUT_SECONDS = 300;

    // ==================== 内部：读 ====================

    /** 预览被拒时用这个前缀标记「不是预览内容，而是拒绝原因」。 */
    private static final String REJECT_PREFIX = "\u0000REJECT\u0000";

    /** 确认卡描述里展示的文件清单上限：太多刷屏反而看不清重点。 */
    private static final int CONFIRM_FILE_LIST_LIMIT = 30;

    private ReentrantLock lockOf(Repo repo) {
        return repolocks.computeIfAbsent(repo.toplevel().toString(), k -> new ReentrantLock());
    }

    /**
     * 敏感文件硬拒（stage 与 commit 都跑）：一旦进历史就只能改写历史才能清除，
     * 所以这里是拒绝而不是弹确认。
     */
    private String rejectSensitive(String[] pathspecs) {
        if (pathspecs.length == 0) {
            return null;
        }
        for (String spec : pathspecs) {
            if (FileTools.isSensitiveName(Path.of(spec).getFileName().toString())) {
                return "拒绝操作：" + spec + " 是敏感文件（密钥/凭证类），不允许进入提交历史。"
                        + "若确实需要提交，请用户手动执行 git add/commit。";
            }
        }
        return null;
    }

    /**
     * 通道 A 预览：用隔离索引算出「如果只提交这些 paths 会包含哪些文件、多少改动」。
     * 同时把硬拒条件（无变更/大文件/二进制）提前讲明，避免用户点了确认再失败。
     */
    private String previewByPaths(Repo repo, String[] pathspecs) throws IOException, InterruptedException {
        Path indexFile = isolatedIndex(repo, pathspecs, true);
        try {
            return describeDiff(repo, indexFile, pathspecs);
        } finally {
            Files.deleteIfExists(indexFile);
        }
    }

    /** 通道 B 预览：真实暂存区相对 HEAD 的差异；为空则拒。 */
    private String previewStaged(Repo repo) throws IOException, InterruptedException {
        CmdResult result = exec(repo, List.of("diff", "--cached", "--name-status"), LOCAL_TIMEOUT_SECONDS);
        String out = result.stdout().strip();
        if (result.exitCode() != 0) {
            return REJECT_PREFIX + "git diff 失败：" + firstNonBlank(result.stderr(), result.stdout());
        }
        if (out.isEmpty()) {
            return REJECT_PREFIX + "暂存区为空，没有可提交的内容。两条路："
                    + "（1）用 gitStage 挑选文件后再调用不带 paths 的 gitCommit；"
                    + "（2）直接给 gitCommit 传 paths 走通道 A。";
        }
        CmdResult stat = exec(repo, List.of("diff", "--cached", "--stat"), LOCAL_TIMEOUT_SECONDS);
        return "【通道 B：提交暂存区】\n文件清单：\n" + out
                + (stat.stdout().isBlank() ? "" : "\n改动统计：\n" + stat.stdout().strip());
    }

    /** 从隔离索引读 diff 摘要（含文件清单与改动统计）。 */
    private String describeDiff(Repo repo, Path indexFile, String[] pathspecs)
            throws IOException, InterruptedException {
        Map<String, String> env = Map.of("GIT_INDEX_FILE", indexFile.toString());
        List<String> nameArgs = new ArrayList<>(List.of("diff", "--cached", "--name-status", "HEAD"));
        nameArgs.add("--");
        nameArgs.addAll(List.of(pathspecs));
        CmdResult names = execRaw(repo.toplevel(), nameArgs, LOCAL_TIMEOUT_SECONDS, env);
        if (names.exitCode() != 0 || names.stdout().isBlank()) {
            return REJECT_PREFIX + "没有可提交的变更：指定的 paths 相对 HEAD 没有任何改动。";
        }
        List<String> statArgs = new ArrayList<>(List.of("diff", "--cached", "--stat", "HEAD"));
        statArgs.add("--");
        statArgs.addAll(List.of(pathspecs));
        CmdResult stat = execRaw(repo.toplevel(), statArgs, LOCAL_TIMEOUT_SECONDS, env);
        return "【通道 A：按 pathspec 提交，不动你的暂存区】\n文件清单：\n" + names.stdout().strip()
                + (stat.stdout().isBlank() ? "" : "\n改动统计：\n" + stat.stdout().strip());
    }

    /**
     * 构建隔离索引（{@code GIT_INDEX_FILE} 指向临时文件）：从 HEAD 读树，再 add 指定 paths。
     * 这样真正的 {@code .git/index} 全程不被触碰，用户自己的 stage 状态毫发无损。
     *
     * @param verify 是否做提交前体检（大文件/二进制）
     * @return 临时索引路径（无改动时也可返回，由 diff 判定）
     */
    private Path isolatedIndex(Repo repo, String[] pathspecs, boolean verify)
            throws IOException, InterruptedException {
        Path tmp = Files.createTempFile("himate-git-index-", ".idx");
        Files.deleteIfExists(tmp);
        Map<String, String> env = Map.of("GIT_INDEX_FILE", tmp.toString());
        CmdResult readTree = execRaw(repo.toplevel(), List.of("read-tree", "HEAD"), LOCAL_TIMEOUT_SECONDS, env);
        if (readTree.exitCode() != 0) {
            // HEAD 不存在（仓库还没有首次提交）时 read-tree 会失败：用空索引起步
            CmdResult empty = execRaw(repo.toplevel(), List.of("read-tree", "--empty"),
                    LOCAL_TIMEOUT_SECONDS, env);
            if (empty.exitCode() != 0) {
                Files.deleteIfExists(tmp);
                throw new IllegalStateException("初始化隔离索引失败："
                        + firstNonBlank(empty.stderr(), empty.stdout()));
            }
        }
        List<String> addArgs = new ArrayList<>(List.of("add", "--"));
        addArgs.addAll(List.of(pathspecs));
        CmdResult add = execRaw(repo.toplevel(), addArgs, LOCAL_TIMEOUT_SECONDS, env);
        if (add.exitCode() != 0) {
            Files.deleteIfExists(tmp);
            throw new IllegalStateException("隔离索引 add 失败：" + firstNonBlank(add.stderr(), add.stdout()));
        }
        if (verify) {
            String blocked = checkBigOrBinary(repo, tmp, pathspecs);
            if (blocked != null) {
                Files.deleteIfExists(tmp);
                throw new IllegalArgumentException(blocked);
            }
        }
        return tmp;
    }

    /** 提交前体检：大文件与二进制不进提交（体积会把仓库拖垮，且不该由 agent 自主决定）。 */
    private String checkBigOrBinary(Repo repo, Path indexFile, String[] pathspecs)
            throws IOException, InterruptedException {
        Map<String, String> env = Map.of("GIT_INDEX_FILE", indexFile.toString());
        List<String> args = new ArrayList<>(List.of("diff", "--cached", "--name-only", "HEAD"));
        args.add("--");
        args.addAll(List.of(pathspecs));
        CmdResult names = execRaw(repo.toplevel(), args, LOCAL_TIMEOUT_SECONDS, env);
        if (names.exitCode() != 0) {
            return null;
        }
        for (String name : names.stdout().split("\n")) {
            String file = name.strip();
            if (file.isEmpty()) {
                continue;
            }
            Path target = repo.toplevel().resolve(file);
            if (!Files.isRegularFile(target)) {
                continue;
            }
            long size = Files.size(target);
            if (size > MAX_FILE_BYTES) {
                return "拒绝提交：" + file + " 有 " + (size / 1024 / 1024) + "MB，超过 "
                        + (MAX_FILE_BYTES / 1024 / 1024) + "MB 上限。大文件请用户自行决定是否提交"
                        + "（大文件进历史难以清除）。";
            }
            if (looksBinary(target)) {
                return "拒绝提交：" + file + " 看起来是二进制文件，agent 不自主提交二进制。"
                        + "如确实需要，请用户手动 git add/commit。";
            }
        }
        return null;
    }

    /** 二进制嗅探：前 8KB 里出现 NUL 即判定二进制（与 git 自身口径一致）。 */
    private static boolean looksBinary(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            byte[] head = in.readNBytes(8192);
            for (byte b : head) {
                if (b == 0) {
                    return true;
                }
            }
            return false;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * 通道 A 提交：隔离索引里 commit，然后把真实索引里这些路径的暂存状态还原到提交前的样子。
     *
     * <p>关键：<b>不能对真实索引 {@code reset -- paths}</b>——那会把用户自己 staged 的版本也冲掉。
     * 提交前先快照真实索引里这些路径的 (mode, blob)，提交后 {@code update-index --cacheinfo} 精确写回；
     * 原快照里没有的路径（新增文件）从真实索引移除。
     */
    private String commitByPaths(Repo repo, String message, String[] pathspecs)
            throws IOException, InterruptedException {
        Map<String, IndexEntry> before = snapshotIndex(repo, pathspecs);
        Map<String, IndexEntry> preHead = treeEntries(repo, pathspecs);
        Path indexFile = isolatedIndex(repo, pathspecs, false);
        try {
            Map<String, String> env = Map.of("GIT_INDEX_FILE", indexFile.toString());
            CmdResult commit = execRaw(repo.toplevel(), List.of("commit", "-m", message),
                    LOCAL_TIMEOUT_SECONDS, env);
            if (commit.exitCode() != 0) {
                if (commit.stdout().contains("nothing to commit")
                        || commit.stderr().contains("nothing to commit")) {
                    return "没有可提交的变更（指定 paths 相对 HEAD 无改动）。";
                }
                return "git commit 失败：" + firstNonBlank(commit.stderr(), commit.stdout());
            }
            String sha = headSha(repo);
            restoreIndex(repo, before, preHead, treeEntries(repo, pathspecs));
            String summary = lastCommitSummary(repo);
            return "已提交（通道 A，未改动你的暂存区）：" + sha + "\n" + summary;
        } finally {
            Files.deleteIfExists(indexFile);
        }
    }

    /** 通道 B 提交：直接提交真实暂存区（用户用 gitStage 挑好的内容）。 */
    private String commitStaged(Repo repo, String message) throws IOException, InterruptedException {
        CmdResult commit = exec(repo, List.of("commit", "-m", message), LOCAL_TIMEOUT_SECONDS);
        if (commit.exitCode() != 0) {
            String detail = firstNonBlank(commit.stderr(), commit.stdout());
            if (detail.contains("nothing to commit")) {
                return "暂存区为空，没有可提交的内容。先用 gitStage 挑选文件。";
            }
            return "git commit 失败：" + detail;
        }
        return "已提交（通道 B，提交暂存区）：" + headSha(repo) + "\n" + lastCommitSummary(repo);
    }

    /** 一条索引条目：文件模式 + blob sha。 */
    private record IndexEntry(String mode, String blob) {
    }

    /** 快照真实索引里指定 paths 的条目（key=仓库相对路径）。 */
    private Map<String, IndexEntry> snapshotIndex(Repo repo, String[] pathspecs)
            throws IOException, InterruptedException {
        List<String> args = new ArrayList<>(List.of("ls-files", "-s", "--"));
        args.addAll(List.of(pathspecs));
        CmdResult result = exec(repo, args, LOCAL_TIMEOUT_SECONDS);
        Map<String, IndexEntry> snapshot = new java.util.LinkedHashMap<>();
        for (String line : result.stdout().split("\n")) {
            // 格式：<mode> <sha> <stage>\t<path>
            int tab = line.indexOf('\t');
            if (tab <= 0) {
                continue;
            }
            String[] meta = line.substring(0, tab).split(" ");
            if (meta.length < 2) {
                continue;
            }
            snapshot.put(line.substring(tab + 1), new IndexEntry(meta[0], meta[1]));
        }
        return snapshot;
    }

    /** 读 HEAD 树里指定 paths 的条目（key=仓库相对路径）。 */
    private Map<String, IndexEntry> treeEntries(Repo repo, String[] pathspecs)
            throws IOException, InterruptedException {
        List<String> args = new ArrayList<>(List.of("ls-tree", "HEAD", "--"));
        args.addAll(List.of(pathspecs));
        CmdResult result = exec(repo, args, LOCAL_TIMEOUT_SECONDS);
        Map<String, IndexEntry> entries = new java.util.LinkedHashMap<>();
        for (String line : result.stdout().split("\n")) {
            // 格式：<mode> <type> <sha>\t<path>
            int tab = line.indexOf('\t');
            if (tab <= 0) {
                continue;
            }
            String[] meta = line.substring(0, tab).split(" ");
            if (meta.length < 3) {
                continue;
            }
            entries.put(line.substring(tab + 1), new IndexEntry(meta[0], meta[2]));
        }
        return entries;
    }

    /**
     * 把真实索引里这些 paths 收拾回「与一次普通 git commit 后一致」的状态。
     *
     * <p>判据是提交前快照与提交前 HEAD 的差异：
     * <ul>
     *   <li><b>用户自己 stage 过的</b>（快照 blob ≠ 提交前 HEAD blob）→ 原样写回快照，
     *       别人的暂存内容一点不动；</li>
     *   <li><b>用户没 stage 的</b>（含新文件）→ 同步到提交后的 HEAD blob，否则索引里缺这一条，
     *       {@code diff --cached} 会把刚提交的文件报成「删除」。</li>
     * </ul>
     */
    private void restoreIndex(Repo repo, Map<String, IndexEntry> before,
                              Map<String, IndexEntry> preHead, Map<String, IndexEntry> postHead)
            throws IOException, InterruptedException {
        java.util.Set<String> all = new java.util.LinkedHashSet<>();
        all.addAll(before.keySet());
        all.addAll(preHead.keySet());
        all.addAll(postHead.keySet());
        for (String path : all) {
            IndexEntry snapshot = before.get(path);
            IndexEntry headBefore = preHead.get(path);
            boolean userStaged = snapshot != null && headBefore != null
                    && !snapshot.blob().equals(headBefore.blob());
            IndexEntry target = userStaged ? snapshot : postHead.get(path);
            if (target == null) {
                // 提交后在 HEAD 里不存在（删除了）——索引里也不该留
                exec(repo, List.of("update-index", "--force-remove", "--", path), LOCAL_TIMEOUT_SECONDS);
            } else {
                exec(repo, List.of("update-index", "--add", "--cacheinfo",
                        target.mode() + "," + target.blob() + "," + path), LOCAL_TIMEOUT_SECONDS);
            }
        }
    }

    private String headSha(Repo repo) throws IOException, InterruptedException {
        CmdResult result = exec(repo, List.of("rev-parse", "--short", "HEAD"), LOCAL_TIMEOUT_SECONDS);
        return result.exitCode() == 0 ? result.stdout().strip() : "(未知)";
    }

    private String lastCommitSummary(Repo repo) throws IOException, InterruptedException {
        CmdResult result = exec(repo, List.of("show", "--stat", "--oneline", "-n", "1"),
                LOCAL_TIMEOUT_SECONDS);
        return result.exitCode() == 0 ? result.stdout().strip() : "";
    }

    /**
     * 弹确认卡：提交是唯一产生历史的动作，用户必须看见提交信息与文件清单。
     * 与 FileTools 同款会话级 grantKey——同会话批准过一次同类提交后免重复弹卡。
     */
    private String confirmCommit(Object memoryId, String message, String plan) {
        String sid = memoryId == null ? null : memoryId.toString();
        String description = "git 提交：" + message + "\n" + trimForConfirm(plan);
        String grantKey = "git_commit:" + (memoryId == null ? "" : memoryId) + ":" + message;
        if (confirmService.hasGrant(sid, grantKey)) {
            log.debug("git 提交免重复确认: session={} message={}", sid, message);
            return null;
        }
        if (confirmService.roundAllowAll(sid)) {
            String autoId = confirmService.request(sid, description, description, "git_commit", grantKey);
            confirmService.settle(autoId, true);
            log.info("git 提交自动放行（本轮全部放行）: session={} message={}", sid, message);
            return null;
        }
        String id = confirmService.request(sid, description, description, "git_commit", grantKey);
        notifyConfirm(sid, id, description, "git_commit");
        int timeout = 60;
        boolean approved = confirmService.await(id, timeout);
        if (!approved) {
            return "用户未允许这次提交（" + message + "）。不要换别的方式达成同一件事，"
                    + "本轮内也不要重试；请向用户说明并等待指示。";
        }
        return null;
    }

    /** 挂/摘某会话的确认通知（流式链路进 hub 前挂上，流结束摘除）；传 null 即摘除。 */
    public void setConfirmNotifier(String sessionId, ConfirmNotifier notifier) {
        if (sessionId == null) {
            return;
        }
        if (notifier == null) {
            notifiers.remove(sessionId);
        } else {
            notifiers.put(sessionId, notifier);
        }
    }

    /** 登记后推确认卡（多窗口经 hub 同步看到，飞书渠道经 observer 推卡片按钮）；无会话或无监听时静默。 */
    private void notifyConfirm(String sessionId, String confirmId, String description, String kind) {
        if (sessionId == null) {
            return;
        }
        ConfirmNotifier n = notifiers.get(sessionId);
        if (n != null) {
            try {
                n.onRequested(confirmId, description, kind);
            } catch (Exception e) {
                log.warn("确认卡推送失败: session={} confirmId={} {}", sessionId, confirmId, e.getMessage());
            }
        }
    }

    /** 确认卡描述截断：文件多时只列前 N 行 + 总数。 */
    private static String trimForConfirm(String plan) {
        String[] lines = plan.split("\n");
        if (lines.length <= CONFIRM_FILE_LIST_LIMIT) {
            return plan;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < CONFIRM_FILE_LIST_LIMIT; i++) {
            sb.append(lines[i]).append('\n');
        }
        sb.append("…（共 ").append(lines.length).append(" 行，已截断）");
        return sb.toString();
    }

    // ==================== 内部：仓库与执行 ====================

    /** 解析后的仓库上下文。 */
    private record Repo(Path toplevel) {
    }

    /** 一条 git 命令的执行结果。 */
    private record CmdResult(int exitCode, String stdout, String stderr) {
    }

    /** 总闸：跟随本地工具开关，不设 Git 专属配置。 */
    private String gate() {
        if (!settings.enabled() || "off".equals(settings.mode())) {
            return "本地工具能力未开启（可在 设置 → 本地工具 打开开关）。";
        }
        return null;
    }

    /**
     * 打开仓库：先按会话解析工作目录（含允许目录校验），再 {@code rev-parse --show-toplevel}
     * 定位仓库根。<b>以 toplevel 为 cwd</b> 而非用户给的目录，避免在仓库子目录里 git 命令
     * 作用域漂移，也避免在上级目录误扫全盘。
     */
    private Repo openRepo(Object memoryId, String path) throws IOException, InterruptedException {
        String sessionId = memoryId == null ? null : memoryId.toString();
        Path cwd = settings.resolveCwd(path, sessionId);
        CmdResult probe = execRaw(cwd, List.of("rev-parse", "--show-toplevel"), LOCAL_TIMEOUT_SECONDS, Map.of());
        if (probe.exitCode() != 0) {
            String detail = firstNonBlank(probe.stderr(), probe.stdout());
            // 不能匹配错误文案：git 会跟着 locale 输出（本机 zh_CN 下是「不是 Git 仓库」），
            // 认英文 "not a git repository" 会漏判。rev-parse 失败且输出含仓库相关提示，
            // 就直接当「这里不是仓库」归因——对模型足够精确，且不依赖语言。
            throw new IllegalArgumentException("不是 git 仓库：" + cwd
                    + "（该目录及其上级都没有 .git；git 输出：" + detail + "）");
        }
        String top = probe.stdout().strip();
        if (top.isEmpty()) {
            throw new IllegalStateException("无法定位仓库根目录：" + cwd);
        }
        return new Repo(Path.of(top));
    }

    /** 在仓库根执行 git 命令。 */
    private CmdResult exec(Repo repo, List<String> args, int timeoutSeconds) throws IOException, InterruptedException {
        return execRaw(repo.toplevel(), args, timeoutSeconds, Map.of());
    }

    /**
     * 直接调 git 可执行文件（不经 shell）：免去引号转义，也避免 shell 注入面。
     * 环境用 {@link SubprocessEnv#forShell} 装配——git 需要 HOME/USERPROFILE 找全局配置，
     * 也需要 PATH 找凭证助手。
     */
    private CmdResult execRaw(Path cwd, List<String> args, int timeoutSeconds, Map<String, String> extraEnv)
            throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(args);
        ProcessBuilder pb = new ProcessBuilder(command).directory(cwd.toFile());
        pb.environment().clear();
        pb.environment().putAll(subprocessEnv.forShell(extraEnv));
        // 不弹交互式凭证提示：agent 场景没人应答，卡住只会耗到超时
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        pb.environment().put("GIT_PAGER", "cat");
        Process process = pb.start();
        process.getOutputStream().close();
        final Process proc = process;
        CompletableFuture<String> outFuture = CompletableFuture.supplyAsync(() -> drain(proc.getInputStream()));
        CompletableFuture<String> errFuture = CompletableFuture.supplyAsync(() -> drain(proc.getErrorStream()));
        boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            process.waitFor(2, TimeUnit.SECONDS);
            return new CmdResult(-1, "", "执行超时（>" + timeoutSeconds + "s）已终止");
        }
        return new CmdResult(process.exitValue(), await(outFuture), await(errFuture));
    }

    private static String drain(InputStream in) {
        try (in) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    private static String await(CompletableFuture<String> future) {
        try {
            return future.get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            return "";
        }
    }

    // ==================== 内部：渲染 ====================

    /**
     * 解析 {@code status --porcelain=v2 --branch}：
     * <pre>
     * # branch.oid &lt;sha&gt;
     * # branch.head main
     * # branch.upstream origin/main
     * # branch.ab +2 -1
     * 1 .M N... ... path       (普通变更)
     * 2 R. N... ... R100 new\0old   (改名)
     * u UU N... ... path       (冲突)
     * ? path                   (未跟踪)
     * ! path                   (忽略)
     * </pre>
     */
    private String renderStatus(String raw) {
        String branch = null;
        String upstream = null;
        String ahead = null;
        String behind = null;
        List<String> staged = new ArrayList<>();
        List<String> unstaged = new ArrayList<>();
        List<String> untracked = new ArrayList<>();
        List<String> conflicts = new ArrayList<>();

        for (String line : raw.split("\n")) {
            if (line.isBlank()) {
                continue;
            }
            if (line.startsWith("# branch.head ")) {
                branch = line.substring("# branch.head ".length()).trim();
            } else if (line.startsWith("# branch.upstream ")) {
                upstream = line.substring("# branch.upstream ".length()).trim();
            } else if (line.startsWith("# branch.ab ")) {
                // 格式：+2 -1（领先 2、落后 1）
                String[] parts = line.substring("# branch.ab ".length()).trim().split("\\s+");
                for (String part : parts) {
                    if (part.startsWith("+")) {
                        ahead = part.substring(1);
                    } else if (part.startsWith("-")) {
                        behind = part.substring(1);
                    }
                }
            } else if (line.startsWith("1 ") || line.startsWith("2 ")) {
                // porcelain=v2：1 <XY> <sub> <mH> <mI> <mW> <hH> <hI> <path>
                // 字段以空格分隔，path 是最后一个（可能含空格，故从右回溯不安全，改按字段数定位）
                int headerFields = line.startsWith("1 ") ? 8 : 9;
                String[] fields = line.split(" ", headerFields + 1);
                if (fields.length <= headerFields) {
                    continue;
                }
                String xy = fields[1];
                String file = fields[headerFields];
                String shown = line.startsWith("2 ") ? renamePath(file) : file;
                collectByXY(xy, shown, staged, unstaged);
            } else if (line.startsWith("u ")) {
                // 冲突：u <XY> <sub> <m1> <m2> <m3> <mW> <h1> <h2> <h3> <path>
                String[] fields = line.split(" ", 11);
                if (fields.length > 10) {
                    conflicts.add(fields[10]);
                }
            } else if (line.startsWith("? ")) {
                untracked.add(line.substring(2).trim());
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("【分支】").append(branch == null ? "(未知/游离 HEAD)" : branch);
        if (upstream != null) {
            sb.append("  →  ").append(upstream);
            if (ahead != null || behind != null) {
                sb.append("（领先 ").append(ahead == null ? "0" : ahead)
                        .append("，落后 ").append(behind == null ? "0" : behind).append("）");
            }
        } else {
            sb.append("  （未设置 upstream）");
        }
        sb.append('\n');

        int total = staged.size() + unstaged.size() + untracked.size() + conflicts.size();
        if (total == 0) {
            sb.append("工作区干净，没有未提交的变更。");
            return sb.toString();
        }
        appendSection(sb, "已暂存（将进入下次提交）", staged);
        appendSection(sb, "未暂存（工作区改动）", unstaged);
        appendSection(sb, "未跟踪（新文件）", untracked);
        appendSection(sb, "冲突（需先解决）", conflicts);

        if (staged.isEmpty() && (!unstaged.isEmpty() || !untracked.isEmpty())) {
            sb.append("\n提示：暂存区为空。要提交改动，用 gitCommit 传 paths 指定文件，"
                    + "或先 gitStage 挑选再调用不带 paths 的 gitCommit。");
        } else if (!staged.isEmpty() && (!unstaged.isEmpty() || !untracked.isEmpty())) {
            sb.append("\n提示：暂存区已有内容，工作区还有未暂存改动。"
                    + "gitCommit 不传 paths 只提交暂存区；传 paths 则只提交指定路径。");
        }
        return sb.toString();
    }

    /** 按 XY 状态码分流到暂存/未暂存清单。X=暂存区状态，Y=工作区状态，'.' 表示无变化。 */
    private static void collectByXY(String xy, String path, List<String> staged, List<String> unstaged) {
        if (xy.length() < 2) {
            return;
        }
        char x = xy.charAt(0);
        char y = xy.charAt(1);
        if (x != '.' && x != '?') {
            staged.add(path + describeCode(x));
        }
        if (y != '.' && y != '?') {
            unstaged.add(path + describeCode(y));
        }
    }

    /** 状态码转人话，模型不必记 git 的状态字母表。 */
    private static String describeCode(char code) {
        return switch (code) {
            case 'M' -> "（修改）";
            case 'A' -> "（新增）";
            case 'D' -> "（删除）";
            case 'R' -> "（改名）";
            case 'C' -> "（复制）";
            case 'T' -> "（类型变更）";
            default -> "";
        };
    }

    /** 改名条目格式：{@code new\0old} 已被 split 保留在同一字段里时拆开展示。 */
    private static String renamePath(String field) {
        int nul = field.indexOf('\0');
        if (nul < 0) {
            return field;
        }
        return field.substring(0, nul) + " ← " + field.substring(nul + 1);
    }

    private static void appendSection(StringBuilder sb, String title, List<String> items) {
        if (items.isEmpty()) {
            return;
        }
        sb.append('\n').append(title).append("（").append(items.size()).append("）\n");
        for (String item : items) {
            sb.append("  ").append(item).append('\n');
        }
    }

    /** 取某范围的 diff 文本，超限则降级为 stat 摘要。 */
    private String diffOf(Repo repo, boolean cached, String[] pathspecs, int maxLines)
            throws IOException, InterruptedException {
        List<String> args = new ArrayList<>(List.of("diff", "--no-color"));
        if (cached) {
            args.add("--cached");
        }
        if (pathspecs.length > 0) {
            args.add("--");
            args.addAll(List.of(pathspecs));
        }
        CmdResult result = exec(repo, args, LOCAL_TIMEOUT_SECONDS);
        if (result.exitCode() != 0) {
            return "";
        }
        String out = result.stdout();
        if (out.isBlank()) {
            return "";
        }
        String[] lines = out.split("\n", -1);
        if (lines.length > maxLines || out.length() > MAX_OUTPUT_CHARS) {
            // 降级：diff 全量灌给模型会撑上下文，触发压缩后又把刚读的吃掉形成死循环。
            // 直接给 stat 摘要 + 明确的下一步指引。
            String stat = statOf(repo, cached, pathspecs);
            return "【diff 过大（" + lines.length + " 行），已降级为文件级统计】\n"
                    + stat
                    + "\n要查看具体内容，请缩小 pathspec（如只看某个目录/文件），"
                    + "或提高 max_lines（当前 " + maxLines + "）。\n";
        }
        return out;
    }

    /** 渲染 stat 摘要（staged / unstaged / all 三种范围）。 */
    private String renderStat(Repo repo, String scope, String[] pathspecs) throws IOException, InterruptedException {
        StringBuilder sb = new StringBuilder();
        if ("all".equals(scope) || "staged".equals(scope)) {
            String stat = statOf(repo, true, pathspecs);
            if (!stat.isBlank()) {
                sb.append("=== 已暂存统计 ===\n").append(stat);
            }
        }
        if ("all".equals(scope) || "unstaged".equals(scope)) {
            String stat = statOf(repo, false, pathspecs);
            if (!stat.isBlank()) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append("=== 未暂存统计 ===\n").append(stat);
            }
        }
        if (sb.length() == 0) {
            return "没有变更（scope=" + scope + "）";
        }
        return sb.toString();
    }

    private String statOf(Repo repo, boolean cached, String[] pathspecs) throws IOException, InterruptedException {
        List<String> args = new ArrayList<>(List.of("diff", "--stat"));
        if (cached) {
            args.add("--cached");
        }
        if (pathspecs.length > 0) {
            args.add("--");
            args.addAll(List.of(pathspecs));
        }
        CmdResult result = exec(repo, args, LOCAL_TIMEOUT_SECONDS);
        return result.exitCode() == 0 ? result.stdout().strip() : "";
    }

    private static String[] splitPathspec(String raw) {
        if (raw == null || raw.isBlank()) {
            return new String[0];
        }
        return raw.trim().split("\\s+");
    }

    private static String firstNonBlank(String a, String b) {
        String first = a == null ? "" : a.strip();
        if (!first.isEmpty()) {
            return first;
        }
        return b == null ? "" : b.strip();
    }

    private static String message(Exception e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
