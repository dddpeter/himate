package top.dddpeter.himate.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import top.dddpeter.himate.runtime.SubprocessEnv;
import top.dddpeter.himate.tools.FileTools;
import top.dddpeter.himate.tools.ShellSettings;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Git 面板的数据源与快捷操作（PLAN-GIT-PANEL）。
 *
 * <p><b>读</b>：工作区状态、提交历史、单文件 diff，都是结构化 JSON。
 *
 * <p><b>写</b>：{@link #stage} / {@link #commit} / {@link #push} 三条通道，由用户在界面模态窗口里
 * 亲手触发。<b>为什么不弹确认卡</b>：面板那条路的「按钮」就是确认闸；Agent 侧的
 * {@code gitCommit} 也已同口径免确认（2026-12-25 定案）。但硬拒条件一条不少——
 * 敏感文件、超 5MB、二进制、空暂存区、路径穿越都在这里拦。
 *
 * <p>为什么不直接复用 {@code GitTools}：那是个 1093 行的 LangChain4j 工具类，方法签名带
 * {@code @ToolMemoryId}、返回渲染好的中文文本。面板要的是结构化 JSON，且不该被工具类的
 * 提示词文案绑住。这里只复用<b>安全口径</b>（{@link ShellSettings#resolveCwd} 的允许目录校验 +
 * {@code rev-parse --show-toplevel} 定位仓库根）与子进程环境装配，实现独立。
 *
 * <p>安全边界与工具侧一致：总闸跟随本地工具开关；工作目录走允许目录校验；以仓库 toplevel 为 cwd，
 * 不在上级目录误扫全盘；git 参数一律走 ProcessBuilder 列表（不经 shell，无注入面）。
 */
@Service
public class GitPanelService {

    private static final Logger log = LoggerFactory.getLogger(GitPanelService.class);

    /** 单次命令超时（秒）：本地只读操作，给足但不无限等。 */
    private static final int LOCAL_TIMEOUT_SECONDS = 60;
    /** 提交历史默认返回条数。 */
    private static final int DEFAULT_LOG_LIMIT = 20;
    /** 提交历史硬上限。 */
    private static final int MAX_LOG_LIMIT = 100;
    /** diff 输出字符上限：面板一次性拉全会撞前端渲染与传输。 */
    private static final int MAX_DIFF_CHARS = 200_000;
    /** status 单组文件清单上限（极端脏仓库防爆响应）。 */
    private static final int MAX_STATUS_ITEMS = 500;
    /** 单文件大小上限（字节）：超过不参与提交（与 Agent 侧同口径）。 */
    private static final long MAX_FILE_BYTES = 5L * 1024 * 1024;
    /** 推送独立超时：走代理时首推大仓库 300s 才够（与 Agent 侧同口径）。 */
    private static final int PUSH_TIMEOUT_SECONDS = 300;

    private final ShellSettings settings;
    private final SubprocessEnv subprocessEnv;

    public GitPanelService(ShellSettings settings, SubprocessEnv subprocessEnv) {
        this.settings = settings;
        this.subprocessEnv = subprocessEnv;
    }

    /**
     * 轻量仓库探测：只回答「会话当前工作目录是不是 git 仓库」，供聊天顶栏决定是否露出 Git 入口。
     *
     * <p>不跑 status/log，切会话调一次成本近零。不是仓库 / 工具未开启 / 不在允许目录都算
     * {@code isRepo=false}——入口语义就是「有仓库才出现」，这些原因由面板页自己讲。
     */
    public Map<String, Object> repo(String path, String sessionId) {
        if (gate() != null) {
            return Map.of("ok", true, "isRepo", false);
        }
        try {
            Path repo = openRepo(path, sessionId);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ok", true);
            m.put("isRepo", true);
            m.put("repoPath", repo.toString());
            return m;
        } catch (IllegalArgumentException | IllegalStateException e) {
            return Map.of("ok", true, "isRepo", false);
        } catch (Exception e) {
            log.warn("探测 git 仓库失败", e);
            return Map.of("ok", false, "isRepo", false);
        }
    }

    /**
     * 暂存区上下文：给「自动生成提交信息」用——分支名 + 已暂存文件清单 + staged diff。
     *
     * <p>与面板同一个 openRepo / statusOf 口径；diff 不截断（截断由调用方按需做，
     * 生成提示词只取前面一段）。error 非空表示读不到（总闸/不是仓库/命令失败）。
     */
    public StagedContext stagedContext(String path, String sessionId) {
        String gate = gate();
        if (gate != null) {
            return new StagedContext(gate, null, List.of(), "");
        }
        try {
            Path repo = openRepo(path, sessionId);
            Map<String, Object> status = statusOf(repo);
            List<String> files = new ArrayList<>();
            if (status.get("staged") instanceof List<?> list) {
                for (Object e : list) {
                    if (e instanceof Map<?, ?> fm) {
                        files.add(fm.get("status") + " " + fm.get("path"));
                    }
                }
            }
            String branch = status.get("branch") == null ? null : String.valueOf(status.get("branch"));
            CmdResult d = exec(repo, List.of("diff", "--cached", "--no-color"));
            String diff = d.exitCode() == 0 ? d.stdout() : "";
            return new StagedContext(null, branch, files, diff);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return new StagedContext(e.getMessage(), null, List.of(), "");
        } catch (Exception e) {
            log.warn("读取暂存区上下文失败", e);
            return new StagedContext("读取暂存区失败：" + message(e), null, List.of(), "");
        }
    }

    /** 暂存区上下文：error 非空表示读不到；files 每项形如 "M src/a.java"；diff 是 staged 全量 diff。 */
    public record StagedContext(String error, String branch, List<String> files, String diff) {
    }

    /**
     * 面板主数据：分支信息 + 三组文件 + 最近提交。
     *
     * @param path      仓库内任意路径（空则用会话默认目录）
     * @param sessionId 会话 id，用于解析会话所属项目目录（与工具侧同一口径）
     * @param logLimit  提交条数（null → 默认 20，钳制到 1..100）
     */
    public Map<String, Object> panel(String path, String sessionId, Integer logLimit) {
        String gate = gate();
        if (gate != null) {
            return Map.of("ok", false, "error", gate);
        }
        try {
            Path repo = openRepo(path, sessionId);
            Map<String, Object> status = statusOf(repo);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", true);
            result.put("repoPath", repo.toString());
            result.putAll(status);
            result.put("commits", commitsOf(repo, logLimit));
            return result;
        } catch (IllegalArgumentException | IllegalStateException e) {
            // 不是仓库 / 不在允许目录：这是面板的常态（没绑项目的会话就是这种情况），
            // 返回原因让界面显示可操作的提示，不当成 500。
            return Map.of("ok", false, "error", e.getMessage());
        } catch (Exception e) {
            log.warn("读取 git 面板失败", e);
            return Map.of("ok", false, "error", "读取仓库失败：" + message(e));
        }
    }

    /**
     * 单个文件的 unified diff（面板里点开文件才拉，避免整库 diff 一次灌进前端）。
     *
     * @param scope staged / unstaged（默认 unstaged）
     * @param file  仓库内相对路径（必填——面板一次只展开一个文件）
     */
    public Map<String, Object> diff(String path, String sessionId, String scope, String file) {
        String gate = gate();
        if (gate != null) {
            return Map.of("ok", false, "error", gate);
        }
        if (file == null || file.isBlank()) {
            return Map.of("ok", false, "error", "缺少 file 参数：面板一次只展开一个文件的 diff");
        }
        // 只查形状（相对路径、无 ../），不查敏感名单：面板要能点开 .env 看自己改了哪几行
        String fileDenied = checkRepoRelPath(file);
        if (fileDenied != null) {
            return Map.of("ok", false, "error", fileDenied);
        }
        String normalized = scope == null ? "unstaged" : scope.trim().toLowerCase();
        if (!List.of("staged", "unstaged").contains(normalized)) {
            return Map.of("ok", false, "error", "参数错误：scope 只能是 staged / unstaged，收到 " + scope);
        }
        try {
            Path repo = openRepo(path, sessionId);
            List<String> args = new ArrayList<>(List.of("diff", "--no-color"));
            if ("staged".equals(normalized)) {
                args.add("--cached");
            }
            // 文件路径走 "--" 之后：即使文件名长得像参数也不会被 git 当选项解析
            args.add("--");
            args.add(file.trim());
            CmdResult r = exec(repo, args);
            if (r.exitCode() != 0) {
                return Map.of("ok", false, "error", "git diff 失败：" + firstNonBlank(r.stderr(), r.stdout()));
            }
            String text = r.stdout();
            boolean truncated = text.length() > MAX_DIFF_CHARS;
            if (truncated) {
                // 超大文件（压缩产物、锁文件）不截断会把浏览器卡死；截断并让界面明确告知
                text = text.substring(0, MAX_DIFF_CHARS);
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", true);
            result.put("file", file.trim());
            result.put("scope", normalized);
            result.put("diff", text);
            result.put("truncated", truncated);
            return result;
        } catch (IllegalArgumentException | IllegalStateException e) {
            return Map.of("ok", false, "error", e.getMessage());
        } catch (Exception e) {
            log.warn("读取 git diff 失败", e);
            return Map.of("ok", false, "error", "git diff 执行失败：" + message(e));
        }
    }

    // ==================== 写（面板模态窗口 = 人工确认闸） ====================

    /**
     * 暂存 / 取消暂存指定文件（面板里勾选的文件）。
     *
     * <p>与 Agent 工具侧的区别：工具的 {@code gitStage} 免确认是因为它只动索引、可撤；面板这里同样可撤，
     * 所以也不弹确认卡——但<b>敏感文件仍硬拒</b>：一旦进了历史就要改写历史才能清。
     *
     * @param stage true=暂存（git add），false=取消暂存（restore --staged）
     */
    public Map<String, Object> stage(String path, String sessionId, List<String> files, boolean stage) {
        String gate = gate();
        if (gate != null) {
            return Map.of("ok", false, "error", gate);
        }
        if (files == null || files.isEmpty()) {
            return Map.of("ok", false, "error", "没有选择文件");
        }
        // 路径必须限定在仓库内：面板传来的 file 是仓库相对路径，但手工构造请求可能带 ../
        for (String file : files) {
            String denied = checkFileArg(file);
            if (denied != null) {
                return Map.of("ok", false, "error", denied);
            }
        }
        try {
            Path repo = openRepo(path, sessionId);
            List<String> args;
            if (stage) {
                args = new ArrayList<>(List.of("add", "--"));
            } else if (hasHead(repo)) {
                // restore --staged 只在暂存区取消，不动工作区内容（等价 reset -- paths 但不丢改动）
                args = new ArrayList<>(List.of("restore", "--staged", "--"));
            } else {
                // 空仓库无 HEAD，restore --staged 会 fatal（「无法解析 HEAD」）；
                // 此时索引里都是新增文件，rm --cached 是同一个语义：移出索引、工作区不动。
                args = new ArrayList<>(List.of("rm", "--cached", "--"));
            }
            for (String file : files) {
                args.add(file.trim());
            }
            CmdResult r = exec(repo, args);
            if (r.exitCode() != 0) {
                return Map.of("ok", false, "error", "git " + (stage ? "add" : "restore")
                        + " 失败：" + firstNonBlank(r.stderr(), r.stdout()));
            }
            return Map.of("ok", true, "count", files.size(), "staged", stage);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return Map.of("ok", false, "error", e.getMessage());
        } catch (Exception e) {
            log.warn("面板暂存操作失败", e);
            return Map.of("ok", false, "error", "执行失败：" + message(e));
        }
    }

    /**
     * 提交暂存区。
     *
     * <p><b>确认口径（2026-12-25 定案）</b>：面板与 Agent 工具的 {@code gitCommit} 均免确认——
     * 面板的提交按钮就是确认闸（用户看到文件清单与提交信息后亲手点），工具侧靠提示词纪律与
     * 可回退性（本地提交可 revert）约束。这里保留全部硬拒条件：敏感文件、大文件、二进制、
     * 空暂存区。
     */
    public Map<String, Object> commit(String path, String sessionId, String message) {
        String gate = gate();
        if (gate != null) {
            return Map.of("ok", false, "error", gate);
        }
        if (message == null || message.isBlank()) {
            return Map.of("ok", false, "error", "提交信息不能为空");
        }
        try {
            Path repo = openRepo(path, sessionId);
            // 提交前用暂存区文件清单做体检：面板不传 paths，提交的就是暂存区全部内容。
            // 不带 HEAD 引用：空仓库（尚未首次提交）里 `diff --cached HEAD` 直接 fatal，而首提交正是
            // 面板要支持的场景；不带 HEAD 时 git 把索引与空树对比，有提交时等价于与 HEAD 对比。
            CmdResult names = exec(repo, List.of("diff", "--cached", "--name-only"));
            List<String> stagedFiles = new ArrayList<>();
            for (String line : names.stdout().split("\n")) {
                if (!line.isBlank()) {
                    stagedFiles.add(line.strip());
                }
            }
            if (stagedFiles.isEmpty()) {
                return Map.of("ok", false, "error", "暂存区为空，没有可提交的内容。先勾选文件加入暂存区。");
            }
            String blocked = vetStaged(repo, stagedFiles);
            if (blocked != null) {
                return Map.of("ok", false, "error", blocked);
            }
            CmdResult r = exec(repo, List.of("commit", "-m", message.strip()));
            if (r.exitCode() != 0) {
                String detail = firstNonBlank(r.stderr(), r.stdout());
                if (detail.contains("nothing to commit")) {
                    return Map.of("ok", false, "error", "暂存区相对 HEAD 没有改动");
                }
                return Map.of("ok", false, "error", "git commit 失败：" + detail);
            }
            Map<String, Object> ok = new LinkedHashMap<>();
            ok.put("ok", true);
            ok.put("sha", shortSha(repo));
            ok.put("output", firstNonBlank(r.stdout(), ""));
            return ok;
        } catch (IllegalArgumentException | IllegalStateException e) {
            return Map.of("ok", false, "error", e.getMessage());
        } catch (Exception e) {
            log.warn("面板提交失败", e);
            return Map.of("ok", false, "error", "git commit 执行失败：" + message(e));
        }
    }

    /**
     * 推送当前分支。
     *
     * <p>免确认与 Agent 工具侧同口径：推送只是搬运已提交内容，不改工作区、不产生历史、
     * 不加 --force 就覆盖不了远端。没有 upstream 时自动 -u。
     */
    public Map<String, Object> push(String path, String sessionId, String remote) {
        String gate = gate();
        if (gate != null) {
            return Map.of("ok", false, "error", gate);
        }
        try {
            Path repo = openRepo(path, sessionId);
            String remoteName = (remote == null || remote.isBlank()) ? "origin" : remote.strip();
            // remote 来自 HTTP 请求体，直接进参数列表就有选项注入面：传 "--force" 会被 git 当选项
            // 而不是远端名（实测 `git push --force main` = 把 main 当仓库名）。这里只接受
            // 远端名字符集，且必须以字母数字开头——"--" 打头的一律进不来。
            if (!remoteName.matches("[A-Za-z0-9_][A-Za-z0-9._/-]*")) {
                return Map.of("ok", false, "error",
                        "远端名不合法：" + remoteName + "。只能包含字母、数字、点、下划线、斜杠和连字符，且不能以连字符开头。");
            }
            String branch = currentBranch(repo);
            if (branch == null) {
                return Map.of("ok", false, "error",
                        "当前处于分离 HEAD（detached HEAD），没有分支可推。请先切换到具体分支。");
            }
            boolean hasUpstream = hasUpstream(repo, branch);
            List<String> args = new ArrayList<>(List.of("push"));
            if (!hasUpstream) {
                args.add("-u");
            }
            // 不给 --force / --mirror / --delete 任何入口：进不了参数面就等于不存在
            args.add(remoteName);
            args.add(branch);
            CmdResult r = exec(repo, args, PUSH_TIMEOUT_SECONDS);
            if (r.exitCode() != 0) {
                String detail = firstNonBlank(r.stderr(), r.stdout());
                if (detail.contains("超时")) {
                    return Map.of("ok", false, "error",
                            "推送超时（>" + PUSH_TIMEOUT_SECONDS + "s）：网络或远端可能有问题。"
                                    + "已推送的提交不会因此丢失，重试即可。");
                }
                return Map.of("ok", false, "error", "git push 失败：" + detail);
            }
            Map<String, Object> ok = new LinkedHashMap<>();
            ok.put("ok", true);
            ok.put("branch", branch);
            ok.put("remote", remoteName);
            ok.put("newUpstream", !hasUpstream);
            ok.put("output", firstNonBlank(r.stderr(), r.stdout()));
            return ok;
        } catch (IllegalArgumentException | IllegalStateException e) {
            return Map.of("ok", false, "error", e.getMessage());
        } catch (Exception e) {
            log.warn("面板推送失败", e);
            return Map.of("ok", false, "error", "git push 执行失败：" + message(e));
        }
    }

    // ==================== 内部 ====================

    /** 总闸：跟随本地工具开关，与 GitTools 同口径（面板是本地工具的可视化，不该另设开关）。 */
    private String gate() {
        if (!settings.enabled() || "off".equals(settings.mode())) {
            return "本地工具能力未开启（可在 设置 → 本地工具 打开开关）。";
        }
        return null;
    }

    /**
     * 校验面板传来的仓库相对路径：拒绝绝对路径、含 .. 的穿越、空路径。
     *
     * <p>面板的 file 来自我们自己的 status 输出，本该可信；但 HTTP 参数是外部输入，
     * 手工构造请求可以传 "../../etc/passwd"。这里只做形状校验，真正的边界是 openRepo 的允许目录。
     */
    private String checkFileArg(String file) {
        String denied = checkRepoRelPath(file);
        if (denied != null) {
            return denied;
        }
        String f = file.trim();
        Path p = Path.of(f);
        if (FileTools.isSensitiveName(p.getFileName() == null ? "" : p.getFileName().toString())) {
            // 与 Agent 侧同一份名单：进历史就难清，硬拒
            return "拒绝操作：" + f + " 是敏感文件（密钥/凭证类），不允许进入提交历史。"
                    + "若确实需要提交，请手动执行 git add/commit。";
        }
        return null;
    }

    /**
     * 只校验「仓库内相对路径」这个形状，不查敏感名单。
     *
     * <p>看 diff 与写暂存区不是一回事：git 自己会拒掉仓库外路径（实测
     * {@code fatal: ... 在位于 ... 的仓库之外}），这里补一层是为了不依赖 git 文案，
     * 且让拒绝发生在启动子进程之前。敏感文件<b>不</b>在这一层拦——面板要能点开 .env 看
     * 自己改了哪几行，跟 FileTools 允许读取敏感文件同一口径；拦截只针对「写进历史」。
     */
    private String checkRepoRelPath(String file) {
        if (file == null || file.isBlank()) {
            return "文件路径不能为空";
        }
        String f = file.trim();
        Path p = Path.of(f);
        // 判据是「带根」而不是 isAbsolute()：Windows 上 /etc/passwd、\etc\passwd（当前盘符根）、
        // D:foo（指定盘符）的 isAbsolute() 都是 false，会被当成仓库内相对路径放行到 git，
        // 本该在启动子进程之前就拒绝。合法的仓库相对路径不带任何根。
        if (p.isAbsolute() || p.getRoot() != null) {
            return "拒绝操作：" + f + " 是绝对路径，面板只接受仓库内相对路径";
        }
        for (Path seg : p) {
            if ("..".equals(seg.toString())) {
                return "拒绝操作：" + f + " 含上级目录穿越";
            }
        }
        return null;
    }

    /** 提交前体检：敏感文件、大文件、二进制不进提交（口径与 Agent 侧一致）。 */
    private String vetStaged(Path repo, List<String> files) throws IOException {
        for (String file : files) {
            // 敏感名必须在这里也查一遍：stage 通道查了，但暂存区可能是别的工具/手工 git add 填进来的，
            // 面板提交的是整个暂存区，只查 stage 参数等于把后门留着。进历史就要改写历史才能清。
            Path namePath = Path.of(file);
            String fileName = namePath.getFileName() == null ? "" : namePath.getFileName().toString();
            if (FileTools.isSensitiveName(fileName)) {
                return "拒绝提交：" + file + " 是敏感文件（密钥/凭证类），不允许进入提交历史。"
                        + "请先 git restore --staged 移出暂存区；确实需要提交请手动执行 git commit。";
            }
            Path target = repo.resolve(file);
            if (!Files.isRegularFile(target)) {
                continue;
            }
            long size = Files.size(target);
            if (size > MAX_FILE_BYTES) {
                return "拒绝提交：" + file + " 有 " + (size / 1024 / 1024) + "MB，超过 "
                        + (MAX_FILE_BYTES / 1024 / 1024) + "MB 上限。大文件请自行决定是否提交。";
            }
            if (looksBinary(target)) {
                return "拒绝提交：" + file + " 看起来是二进制文件，面板不代提交二进制。"
                        + "如确实需要，请手动 git add/commit。";
            }
        }
        return null;
    }

    /** 二进制嗅探：前 8KB 出现 NUL 即判定二进制（与 git 自身口径一致）。 */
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

    /** 当前分支名；detached HEAD 返回 null。 */
    private String currentBranch(Path repo) throws IOException, InterruptedException {
        CmdResult r = exec(repo, List.of("rev-parse", "--abbrev-ref", "HEAD"));
        if (r.exitCode() != 0) {
            return null;
        }
        String branch = r.stdout().strip();
        return branch.isEmpty() || "HEAD".equals(branch) ? null : branch;
    }

    private boolean hasUpstream(Path repo, String branch) throws IOException, InterruptedException {
        CmdResult r = exec(repo, List.of("rev-parse", "--abbrev-ref", branch + "@{upstream}"));
        return r.exitCode() == 0 && !r.stdout().isBlank();
    }

    /** HEAD 短 sha（提交成功后回显用）。 */
    private String shortSha(Path repo) throws IOException, InterruptedException {
        CmdResult r = exec(repo, List.of("rev-parse", "--short", "HEAD"));
        return r.exitCode() == 0 ? r.stdout().strip() : "";
    }

    /**
     * 仓库是否已有提交（HEAD 可解析）。
     *
     * <p>空仓库（刚 init、还没首次提交）里所有带 HEAD 引用的 git 命令都会 fatal：
     * {@code diff --cached HEAD} 退出码 128、{@code restore --staged} 报「无法解析 HEAD」。
     * 面板必须能在首次提交前正常工作，所以这些命令要么去掉 HEAD 引用，要么换成等价替代。
     */
    private boolean hasHead(Path repo) throws IOException, InterruptedException {
        CmdResult r = exec(repo, List.of("rev-parse", "--verify", "--quiet", "HEAD"));
        return r.exitCode() == 0;
    }

    /** 解析工作目录（含允许目录校验）再定位仓库根；以 toplevel 为后续命令的 cwd。 */
    private Path openRepo(String path, String sessionId) throws IOException, InterruptedException {
        Path cwd = settings.resolveCwd(path, sessionId);
        CmdResult probe = exec(cwd, List.of("rev-parse", "--show-toplevel"));
        if (probe.exitCode() != 0) {
            // 不认 git 的本地化文案（zh_CN 下是「不是 Git 仓库」），只按退出码归因
            throw new IllegalArgumentException("不是 git 仓库：" + cwd
                    + "（该目录及其上级都没有 .git）");
        }
        String top = probe.stdout().strip();
        if (top.isEmpty()) {
            throw new IllegalStateException("无法定位仓库根目录：" + cwd);
        }
        return Path.of(top);
    }

    /** 工作区状态：分支/upstream/领先落后 + staged/unstaged/untracked/conflicts 四组清单。 */
    private Map<String, Object> statusOf(Path repo) throws IOException, InterruptedException {
        CmdResult r = exec(repo, List.of("status", "--porcelain=v2", "--branch",
                // all：不折叠未跟踪目录，否则界面只显示 "src/" 看不见具体文件
                "--untracked-files=all"));
        Map<String, Object> m = new LinkedHashMap<>();
        if (r.exitCode() != 0) {
            m.put("branch", null);
            m.put("staged", List.of());
            m.put("unstaged", List.of());
            m.put("untracked", List.of());
            m.put("conflicts", List.of());
            return m;
        }

        String branch = null;
        String upstream = null;
        int ahead = 0;
        int behind = 0;
        List<Map<String, Object>> staged = new ArrayList<>();
        List<Map<String, Object>> unstaged = new ArrayList<>();
        List<String> untracked = new ArrayList<>();
        List<Map<String, Object>> conflicts = new ArrayList<>();

        for (String line : r.stdout().split("\n")) {
            if (line.isBlank()) {
                continue;
            }
            if (line.startsWith("# branch.head ")) {
                branch = line.substring("# branch.head ".length()).trim();
            } else if (line.startsWith("# branch.upstream ")) {
                upstream = line.substring("# branch.upstream ".length()).trim();
            } else if (line.startsWith("# branch.ab ")) {
                // 格式：+2 -1（领先 2、落后 1）
                for (String part : line.substring("# branch.ab ".length()).trim().split("\\s+")) {
                    if (part.startsWith("+")) {
                        ahead = parseCount(part.substring(1));
                    } else if (part.startsWith("-")) {
                        behind = parseCount(part.substring(1));
                    }
                }
            } else if (line.startsWith("1 ") || line.startsWith("2 ")) {
                // porcelain=v2：1 <XY> <sub> <mH> <mI> <mW> <hH> <hI> <path>
                // 2（改名/复制）多一列 origPath，故字段数不同；path 可能含空格，按字段数定位而非从右切
                int headerFields = line.startsWith("1 ") ? 8 : 9;
                String[] fields = line.split(" ", headerFields + 1);
                if (fields.length <= headerFields) {
                    continue;
                }
                String xy = fields[1];
                String raw = fields[headerFields];
                String origPath = null;
                String file = raw;
                if (line.startsWith("2 ")) {
                    // 改名条目：new<sep>old 打包在同一字段里。非 -z 模式下 sep 是 TAB（不是 NUL）——
                    // 按 NUL 找会找不到，整个 "new\told" 被当成路径，界面就显示成一串带制表符的怪名字。
                    // 两种都认，将来若给 status 加 -z 也不用改这里。
                    int sep = -1;
                    for (int i = 0; i < raw.length(); i++) {
                        char c = raw.charAt(i);
                        if (c == '\t' || c == '\0') {
                            sep = i;
                            break;
                        }
                    }
                    if (sep >= 0) {
                        file = raw.substring(0, sep);
                        origPath = raw.substring(sep + 1);
                    }
                }
                if (xy.length() < 2) {
                    continue;
                }
                char x = xy.charAt(0);
                char y = xy.charAt(1);
                if (x != '.' && x != '?' && staged.size() < MAX_STATUS_ITEMS) {
                    staged.add(entry(file, origPath, codeText(x)));
                }
                if (y != '.' && y != '?' && unstaged.size() < MAX_STATUS_ITEMS) {
                    unstaged.add(entry(file, origPath, codeText(y)));
                }
            } else if (line.startsWith("u ")) {
                // 冲突：u <XY> <sub> <m1> <m2> <m3> <mW> <h1> <h2> <h3> <path>
                String[] fields = line.split(" ", 11);
                if (fields.length > 10 && conflicts.size() < MAX_STATUS_ITEMS) {
                    conflicts.add(entry(fields[10], null, "冲突"));
                }
            } else if (line.startsWith("? ")) {
                if (untracked.size() < MAX_STATUS_ITEMS) {
                    untracked.add(line.substring(2).trim());
                }
            }
        }

        m.put("branch", branch);
        m.put("upstream", upstream);
        m.put("ahead", ahead);
        m.put("behind", behind);
        m.put("staged", staged);
        m.put("unstaged", unstaged);
        m.put("untracked", untracked);
        m.put("conflicts", conflicts);
        return m;
    }

    /** 提交历史（面板显示用，带短 hash / 标题 / 相对时间之外的原始 author date）。 */
    private List<Map<String, Object>> commitsOf(Path repo, Integer logLimit)
            throws IOException, InterruptedException {
        int count = logLimit == null ? DEFAULT_LOG_LIMIT : Math.max(1, Math.min(logLimit, MAX_LOG_LIMIT));
        // 用体面的分隔符而不是 --oneline：面板要拆 hash / 标题两列，标题里可能有空格和冒号
        CmdResult r = exec(repo, List.of("log", "-n", String.valueOf(count),
                "--pretty=format:%h%x1f%an%x1f%ar%x1f%s"));
        List<Map<String, Object>> list = new ArrayList<>();
        if (r.exitCode() != 0) {
            return list;
        }
        for (String line : r.stdout().split("\n")) {
            if (line.isBlank()) {
                continue;
            }
            String[] f = line.split("\u001f", 4);
            if (f.length < 4) {
                continue;
            }
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("sha", f[0]);
            c.put("author", f[1]);
            c.put("when", f[2]);
            c.put("subject", f[3]);
            list.add(c);
        }
        return list;
    }

    private Map<String, Object> entry(String file, String origPath, String status) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("path", file);
        if (origPath != null) {
            m.put("origPath", origPath);
        }
        m.put("status", status);
        return m;
    }

    /** 状态字母转短标签（界面用它着色，不再自己维护一份字母表）。 */
    private static String codeText(char code) {
        return switch (code) {
            case 'M' -> "M";
            case 'A' -> "A";
            case 'D' -> "D";
            case 'R' -> "R";
            case 'C' -> "C";
            case 'T' -> "T";
            case 'U' -> "U";
            default -> "?";
        };
    }

    private static int parseCount(String raw) {
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private CmdResult exec(Path cwd, List<String> args) throws IOException, InterruptedException {
        return exec(cwd, args, LOCAL_TIMEOUT_SECONDS);
    }

    private CmdResult exec(Path cwd, List<String> args, int timeoutSeconds) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(args);
        ProcessBuilder pb = new ProcessBuilder(command).directory(cwd.toFile());
        pb.environment().clear();
        pb.environment().putAll(subprocessEnv.forShell(Map.of()));
        // 不弹交互式凭证提示：无人应答会白耗到超时
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        pb.environment().put("GIT_PAGER", "cat");
        Process process = pb.start();
        process.getOutputStream().close();
        // 两个管道必须并发排干：顺序读 stdout 再读 stderr 时，stderr 写满缓冲区进程会阻塞，
        // 而我们在等 stdout 的 EOF —— 双向死锁。大 diff 输出足够触发。
        final Process proc = process;
        CompletableFuture<String> outFuture = CompletableFuture.supplyAsync(() -> drain(proc.getInputStream()));
        CompletableFuture<String> errFuture = CompletableFuture.supplyAsync(() -> drain(proc.getErrorStream()));
        try {
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
                return new CmdResult(-1, "", "执行超时（>" + timeoutSeconds + "s）已终止");
            }
            return new CmdResult(process.exitValue(), await(outFuture), await(errFuture));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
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

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a.strip();
        }
        return b == null ? "" : b.strip();
    }

    private static String message(Exception e) {
        String m = e.getMessage();
        return m == null || m.isBlank() ? e.getClass().getSimpleName() : m;
    }

    /** 一条 git 命令的执行结果。 */
    private record CmdResult(int exitCode, String stdout, String stderr) {
    }
}
