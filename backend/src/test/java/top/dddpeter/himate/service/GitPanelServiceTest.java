package top.dddpeter.himate.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.dddpeter.himate.db.ProjectStore;
import top.dddpeter.himate.db.SessionMetaStore;
import top.dddpeter.himate.runtime.SubprocessEnv;
import top.dddpeter.himate.tools.ShellProperties;
import top.dddpeter.himate.tools.ShellSettings;
import top.dddpeter.himate.tools.StoragePathService;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GitPanelService 单测（PLAN-GIT-PANEL）。
 *
 * <p>每个用例在 {@link TempDir} 里建真实 git 仓库：porcelain 输出格式、索引语义、rename 的 NUL
 * 分隔都是外部契约，用桩只会把测试写成对自己想象的校验。
 *
 * <p>覆盖三层：只读解析（status 四组分类 / 提交历史 / 单文件 diff 范围与截断）、
 * 写操作（stage/unstage/commit/push 的正常路径与硬拒）、安全边界（总闸 / 非仓库 / 路径穿越 /
 * 敏感文件 / 空暂存区 / 大文件 / 二进制）。
 */
class GitPanelServiceTest {

    @TempDir
    Path tempDir;

    private GitPanelService service;
    private ShellProperties props;
    private Path repo;

    @BeforeEach
    void setUp() throws Exception {
        props = props(true, "auto");
        service = new GitPanelService(settings(props), new SubprocessEnv());
        repo = tempDir.resolve("repo");
        Files.createDirectories(repo);
        git(repo, "init", "-q", "-b", "main");
        git(repo, "config", "user.email", "t@example.com");
        git(repo, "config", "user.name", "T");
        git(repo, "config", "commit.gpgsign", "false");
    }

    // ==================== 总闸 ====================

    @Test
    void gateBlocksPanelWhenToolsDisabled() {
        ShellProperties off = props(false, "auto");
        GitPanelService disabled = new GitPanelService(settings(off), new SubprocessEnv());
        Map<String, Object> out = disabled.panel(repo.toString(), null, null);
        assertEquals(false, out.get("ok"));
        assertTrue(String.valueOf(out.get("error")).contains("本地工具能力未开启"), out.toString());
    }

    @Test
    void gateBlocksWritesWhenModeIsOff() {
        ShellProperties off = props(true, "off");
        GitPanelService disabled = new GitPanelService(settings(off), new SubprocessEnv());
        // 三个写通道都要被总闸挡在外面：不能因为只测了 panel 就漏掉写面的门
        assertEquals(false, disabled.stage(repo.toString(), null, List.of("a.txt"), true).get("ok"));
        assertEquals(false, disabled.commit(repo.toString(), null, "msg").get("ok"));
        assertEquals(false, disabled.push(repo.toString(), null, null).get("ok"));
    }

    // ==================== 仓库探测（顶栏入口） ====================

    @Test
    void repoProbeReportsRealRepoOnly() throws Exception {
        Map<String, Object> hit = service.repo(repo.toString(), null);
        assertEquals(true, hit.get("isRepo"), hit.toString());
        assertEquals(repo.toString(), hit.get("repoPath"));

        // 工作目录不存在：不是仓库，入口不该出现。
        // （不构造「存在但不是仓库」的目录：测试的 tmpdir 可能落在本仓库内，那样上级 .git 会命中）
        assertEquals(false, service.repo(tempDir.resolve("nope").toString(), null).get("isRepo"));

        // 本地工具总闸关闭时面板不可用，入口也不该出现
        ShellProperties off = props(true, "off");
        GitPanelService disabled = new GitPanelService(settings(off), new SubprocessEnv());
        assertEquals(false, disabled.repo(repo.toString(), null).get("isRepo"));
    }

    // ==================== 暂存区上下文（自动生成提交信息） ====================

    @Test
    void stagedContextCarriesFileListAndStagedDiff() throws Exception {
        write(repo.resolve("a.txt"), "one\n");
        git(repo, "add", "a.txt");
        // 空暂存区（未 commit 但已 add）：files 有，diff 有新增内容
        GitPanelService.StagedContext ctx = service.stagedContext(repo.toString(), null);
        assertEquals(null, ctx.error(), String.valueOf(ctx.error()));
        assertEquals(1, ctx.files().size(), ctx.files().toString());
        assertTrue(ctx.files().get(0).contains("a.txt"), ctx.files().toString());
        assertTrue(ctx.diff().contains("+one"), ctx.diff());
        assertEquals("main", ctx.branch());

        // 未暂存的改动不进入该上下文（只讲 staged）
        git(repo, "commit", "-q", "-m", "first");
        write(repo.resolve("a.txt"), "one\ntwo\n");
        GitPanelService.StagedContext empty = service.stagedContext(repo.toString(), null);
        assertEquals(null, empty.error());
        assertTrue(empty.files().isEmpty(), empty.files().toString());
        assertEquals("", empty.diff().trim());

        // 不是仓库：error 带上原因，不抛异常
        GitPanelService.StagedContext bad = service.stagedContext(tempDir.resolve("nope").toString(), null);
        assertNotNull(bad.error());
    }

    // ==================== 只读：status ====================

    @Test
    @SuppressWarnings("unchecked")
    void panelParsesBranchAndThreeGroups() throws Exception {
        write(repo.resolve("a.txt"), "one\n");
        git(repo, "add", "a.txt");
        git(repo, "commit", "-q", "-m", "first");
        // 三条不同状态：已暂存改动、未暂存改动、未跟踪新文件
        write(repo.resolve("a.txt"), "one\ntwo\n");
        git(repo, "add", "a.txt");
        write(repo.resolve("a.txt"), "one\ntwo\nthree\n");
        write(repo.resolve("b.txt"), "new\n");
        git(repo, "add", "b.txt");
        write(repo.resolve("c.txt"), "untracked\n");

        Map<String, Object> out = service.panel(repo.toString(), null, null);
        assertEquals(true, out.get("ok"), out.toString());
        assertEquals("main", out.get("branch"));
        assertEquals(repo.toString(), out.get("repoPath"));

        List<Map<String, Object>> staged = (List<Map<String, Object>>) out.get("staged");
        List<Map<String, Object>> unstaged = (List<Map<String, Object>>) out.get("unstaged");
        List<String> untracked = (List<String>) out.get("untracked");
        assertTrue(staged.stream().anyMatch(f -> "a.txt".equals(f.get("path"))), staged.toString());
        assertTrue(staged.stream().anyMatch(f -> "b.txt".equals(f.get("path"))), staged.toString());
        // a.txt 暂存后又改：同一文件同时出现在 staged 与 unstaged，这是 git 的真实语义
        assertTrue(unstaged.stream().anyMatch(f -> "a.txt".equals(f.get("path"))), unstaged.toString());
        assertTrue(untracked.contains("c.txt"), untracked.toString());
        assertEquals("A", staged.stream().filter(f -> "b.txt".equals(f.get("path")))
                .findFirst().orElseThrow().get("status"));
        assertEquals("M", staged.stream().filter(f -> "a.txt".equals(f.get("path")))
                .findFirst().orElseThrow().get("status"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void renameKeepsOrigPath() throws Exception {
        write(repo.resolve("old.txt"), "content\n");
        git(repo, "add", "old.txt");
        git(repo, "commit", "-q", "-m", "first");
        git(repo, "mv", "old.txt", "new.txt");

        Map<String, Object> out = service.panel(repo.toString(), null, null);
        List<Map<String, Object>> staged = (List<Map<String, Object>>) out.get("staged");
        Map<String, Object> entry = staged.stream()
                .filter(f -> "new.txt".equals(f.get("path")))
                .findFirst().orElseThrow(() -> new AssertionError("未解析到改名条目: " + staged));
        assertEquals("old.txt", entry.get("origPath"));
        assertEquals("R", entry.get("status"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void untrackedDirectoryIsNotCollapsed() throws Exception {
        write(repo.resolve("deep/nested/x.txt"), "x\n");
        Map<String, Object> out = service.panel(repo.toString(), null, null);
        List<String> untracked = (List<String>) out.get("untracked");
        // --untracked-files=all：界面要看到具体文件，不是压成 "deep/"
        assertTrue(untracked.contains("deep/nested/x.txt"), untracked.toString());
    }

    // ==================== 只读：提交历史 ====================

    @Test
    @SuppressWarnings("unchecked")
    void commitsAreParsedWithMetadata() throws Exception {
        write(repo.resolve("a.txt"), "1\n");
        git(repo, "add", "a.txt");
        git(repo, "commit", "-q", "-m", "feat(x): 首个提交");
        write(repo.resolve("a.txt"), "2\n");
        git(repo, "add", "a.txt");
        git(repo, "commit", "-q", "-m", "fix(y): 第二个提交");

        Map<String, Object> out = service.panel(repo.toString(), null, 10);
        List<Map<String, Object>> commits = (List<Map<String, Object>>) out.get("commits");
        assertEquals(2, commits.size(), commits.toString());
        // 最新在前
        assertEquals("fix(y): 第二个提交", commits.get(0).get("subject"));
        assertEquals("feat(x): 首个提交", commits.get(1).get("subject"));
        assertNotNull(commits.get(0).get("sha"));
        assertEquals("T", commits.get(0).get("author"));
        assertTrue(String.valueOf(commits.get(0).get("when")).length() > 0);
    }

    @Test
    @SuppressWarnings("unchecked")
    void logLimitIsClamped() throws Exception {
        for (int i = 0; i < 5; i++) {
            write(repo.resolve("a.txt"), i + "\n");
            git(repo, "add", "a.txt");
            git(repo, "commit", "-q", "-m", "c" + i);
        }
        // limit=1 → 只回一条；负数/0 也要被钳到 1 而不是报错
        Map<String, Object> one = service.panel(repo.toString(), null, 1);
        assertEquals(1, ((List<?>) one.get("commits")).size());
        Map<String, Object> zero = service.panel(repo.toString(), null, 0);
        assertEquals(1, ((List<?>) zero.get("commits")).size());
        Map<String, Object> huge = service.panel(repo.toString(), null, 9999);
        assertEquals(5, ((List<?>) huge.get("commits")).size());
    }

    @Test
    @SuppressWarnings("unchecked")
    void emptyRepoHasNoCommitsButIsNotAnError() throws Exception {
        // 刚 init 的仓库：分支是 main，但还没有提交
        Map<String, Object> out = service.panel(repo.toString(), null, null);
        assertEquals(true, out.get("ok"), out.toString());
        assertTrue(((List<?>) out.get("commits")).isEmpty());
    }

    // ==================== 只读：diff ====================

    @Test
    void diffUnstagedShowsWorkingTreeChange() throws Exception {
        write(repo.resolve("a.txt"), "one\n");
        git(repo, "add", "a.txt");
        git(repo, "commit", "-q", "-m", "first");
        write(repo.resolve("a.txt"), "one\ntwo\n");

        Map<String, Object> out = service.diff(repo.toString(), null, "unstaged", "a.txt");
        assertEquals(true, out.get("ok"), out.toString());
        String diff = String.valueOf(out.get("diff"));
        assertTrue(diff.contains("+two"), diff);
        assertEquals(false, out.get("truncated"));
    }

    @Test
    void diffStagedShowsIndexChange() throws Exception {
        write(repo.resolve("a.txt"), "one\n");
        git(repo, "add", "a.txt");
        git(repo, "commit", "-q", "-m", "first");
        write(repo.resolve("a.txt"), "one\nstaged\n");
        git(repo, "add", "a.txt");
        // 暂存后又改工作区：staged 范围只能看到已进索引的那次改动
        write(repo.resolve("a.txt"), "one\nstaged\nunstaged\n");

        Map<String, Object> staged = service.diff(repo.toString(), null, "staged", "a.txt");
        String stagedDiff = String.valueOf(staged.get("diff"));
        assertTrue(stagedDiff.contains("+staged"), stagedDiff);
        assertFalse(stagedDiff.contains("+unstaged"), stagedDiff);

        Map<String, Object> unstaged = service.diff(repo.toString(), null, "unstaged", "a.txt");
        assertTrue(String.valueOf(unstaged.get("diff")).contains("+unstaged"));
    }

    @Test
    void diffRequiresFileAndValidScope() {
        Map<String, Object> noFile = service.diff(repo.toString(), null, "unstaged", null);
        assertEquals(false, noFile.get("ok"));
        assertTrue(String.valueOf(noFile.get("error")).contains("缺少 file"), noFile.toString());

        Map<String, Object> badScope = service.diff(repo.toString(), null, "bogus", "a.txt");
        assertEquals(false, badScope.get("ok"));
        assertTrue(String.valueOf(badScope.get("error")).contains("scope"), badScope.toString());
    }

    @Test
    void diffRejectsPathTraversalBeforeSpawningGit() {
        Map<String, Object> out = service.diff(repo.toString(), null, "unstaged", "../../etc/passwd");
        assertEquals(false, out.get("ok"));
        assertTrue(String.valueOf(out.get("error")).contains("穿越"), out.toString());

        Map<String, Object> abs = service.diff(repo.toString(), null, "unstaged", "/etc/passwd");
        assertEquals(false, abs.get("ok"));
        assertTrue(String.valueOf(abs.get("error")).contains("绝对路径"), abs.toString());
    }

    /** 看 diff 不该被敏感名单拦住：.env 改动得能在面板里点开看。拦截只针对写进历史。 */
    @Test
    void diffStillShowsSensitiveFileContent() throws Exception {
        write(repo.resolve(".env"), "SECRET=old\n");
        git(repo, "add", ".env");
        git(repo, "commit", "-m", "add env");
        write(repo.resolve(".env"), "SECRET=new\n");
        Map<String, Object> out = service.diff(repo.toString(), null, "unstaged", ".env");
        assertEquals(true, out.get("ok"), out.toString());
        assertTrue(String.valueOf(out.get("diff")).contains("SECRET=new"), out.toString());
    }

    /** remote 从 HTTP 请求体来，"--force" 会被 git 当选项而不是远端名——必须挡在参数面之外。 */
    @Test
    void pushRejectsRemoteNameThatLooksLikeAnOption() {
        Map<String, Object> out = service.push(repo.toString(), null, "--force");
        assertEquals(false, out.get("ok"));
        assertTrue(String.valueOf(out.get("error")).contains("远端名不合法"), out.toString());

        Map<String, Object> mirror = service.push(repo.toString(), null, "--mirror");
        assertEquals(false, mirror.get("ok"));
        assertTrue(String.valueOf(mirror.get("error")).contains("远端名不合法"), mirror.toString());
    }

    // ==================== 写：stage / unstage ====================

    @Test
    void stageMovesFileIntoIndex() throws Exception {
        write(repo.resolve("a.txt"), "x\n");
        Map<String, Object> out = service.stage(repo.toString(), null, List.of("a.txt"), true);
        assertEquals(true, out.get("ok"), out.toString());
        // 用 git 自己的视角确认真的进了索引，而不是只看返回值
        assertTrue(gitOut(repo, "diff", "--cached", "--name-only").contains("a.txt"));
    }

    @Test
    void unstageRemovesFromIndexButKeepsWorkingTree() throws Exception {
        write(repo.resolve("a.txt"), "x\n");
        git(repo, "add", "a.txt");
        Map<String, Object> out = service.stage(repo.toString(), null, List.of("a.txt"), false);
        assertEquals(true, out.get("ok"), out.toString());
        assertFalse(gitOut(repo, "diff", "--cached", "--name-only").contains("a.txt"));
        // 关键：取消暂存不能丢工作区内容（restore --staged 而非 reset --hard）
        assertTrue(Files.exists(repo.resolve("a.txt")));
        assertEquals("x\n", Files.readString(repo.resolve("a.txt")));
    }

    @Test
    void stageRejectsEmptySelection() {
        assertEquals(false, service.stage(repo.toString(), null, List.of(), true).get("ok"));
        assertEquals(false, service.stage(repo.toString(), null, null, true).get("ok"));
    }

    @Test
    void stageRejectsSensitiveFile() throws Exception {
        write(repo.resolve(".env"), "SECRET=1\n");
        Map<String, Object> out = service.stage(repo.toString(), null, List.of(".env"), true);
        assertEquals(false, out.get("ok"));
        assertTrue(String.valueOf(out.get("error")).contains("敏感文件"), out.toString());
        // 硬拒必须真的没进索引
        assertFalse(gitOut(repo, "diff", "--cached", "--name-only").contains(".env"));
    }

    @Test
    void stageRejectsPathTraversalAndAbsolutePath() {
        Map<String, Object> traversal = service.stage(repo.toString(), null, List.of("../../etc/passwd"), true);
        assertEquals(false, traversal.get("ok"));
        assertTrue(String.valueOf(traversal.get("error")).contains("穿越"), traversal.toString());

        Map<String, Object> absolute = service.stage(repo.toString(), null, List.of("/etc/passwd"), true);
        assertEquals(false, absolute.get("ok"));
        assertTrue(String.valueOf(absolute.get("error")).contains("绝对路径"), absolute.toString());
    }

    @Test
    void 带根但isAbsolute为假的路径同样被拒() {
        // Windows 上这几种写法 isAbsolute() 都是 false，此前被当成仓库内相对路径放行到 git。
        // 两个平台上都应在校验层拒绝：合法的仓库相对路径不带任何根。
        for (String rooted : List.of("/etc/passwd", "\\etc\\passwd", "C:/etc/passwd", "C:\\etc\\passwd",
                "D:foo", "//server/share/x", "\\\\server\\share\\x")) {
            Map<String, Object> staged = service.stage(repo.toString(), null, List.of(rooted), true);
            assertEquals(false, staged.get("ok"), rooted);
            assertTrue(String.valueOf(staged.get("error")).contains("绝对路径"), rooted + " -> " + staged);

            Map<String, Object> diff = service.diff(repo.toString(), null, "unstaged", rooted);
            assertEquals(false, diff.get("ok"), rooted);
            assertTrue(String.valueOf(diff.get("error")).contains("绝对路径"), rooted + " -> " + diff);
        }
    }

    @Test
    void 仓库内相对路径不受根路径校验影响() throws Exception {
        // 反向断言：不误拦。子目录、点开头的文件名、带 ./ 前缀都是合法的仓库内路径
        write(repo.resolve("a.txt"), "x\n");
        Files.createDirectories(repo.resolve("sub"));
        write(repo.resolve("sub/.dotfile"), "y\n");
        write(repo.resolve(".hidden"), "z\n");
        for (String ok : List.of("a.txt", "sub/.dotfile", ".hidden", "./a.txt")) {
            Map<String, Object> out = service.stage(repo.toString(), null, List.of(ok), true);
            assertEquals(true, out.get("ok"), ok + " -> " + out);
            assertEquals(false, String.valueOf(out.get("error")).contains("绝对路径"), ok);
        }
        // 含 .. 的路径即使最终落在仓库内（sub/../a.txt）也照旧拒绝：这是既有口径——
        // 面板传来的路径本不该带 ..，逐段拒绝比规范化后判断更不易出错，本次不放宽
        Map<String, Object> folded = service.stage(repo.toString(), null, List.of("sub/../a.txt"), true);
        assertEquals(false, folded.get("ok"));
        assertTrue(String.valueOf(folded.get("error")).contains("穿越"), folded.toString());
    }

    // ==================== 非 ASCII 路径（core.quotePath） ====================

    /**
     * 回归：中文/全角文件名必须能从面板清单一路进到暂存区。
     *
     * <p>曾经失败的原因不是路径校验，而是 git 默认 {@code core.quotePath=true}——{@code status}
     * 把非 ASCII 路径输出成 {@code "docs/\357\274\232.md"} 这类八进制转义，面板把这份转义串原样
     * 回传给 {@code git add}，git 找不到文件，前端表现就是「这个文件点不进暂存区」。
     * 修法是在 git 调用层统一 {@code -c core.quotePath=false}。
     */
    @Test
    void 中文路径可从面板清单进入暂存区() throws Exception {
        // 全角冒号 + 中文：正是触发转义的最典型组合
        String name = "docs/PLAN-20261229-测试：门禁.md";
        write(repo.resolve(name), "# 计划\n");

        Map<String, Object> panel = service.panel(repo.toString(), null, null);
        @SuppressWarnings("unchecked")
        List<String> untracked = (List<String>) panel.get("untracked");
        assertTrue(untracked.contains(name), "面板清单应给出原始中文路径，实际：" + untracked);

        // 拿清单里的路径原样回传：这就是前端勾选后走的同一条路
        Map<String, Object> staged = service.stage(repo.toString(), null, List.of(name), true);
        assertEquals(true, staged.get("ok"), staged.toString());
        // 校验时也要关掉转义，否则 git 自己输出的又是八进制形式（这正是本 bug 的根源）
        assertTrue(gitOut(repo, "-c", "core.quotePath=false", "diff", "--cached", "--name-only")
                .contains(name));
    }

    /** 已跟踪的中文文件改名/修改后同样要能正常解析（status 的 1/2 行解析不能因转义错位）。 */
    @Test
    void 已跟踪中文文件名在面板状态里正确显示() throws Exception {
        String name = "文档/说明.md";
        write(repo.resolve(name), "v1\n");
        git(repo, "add", "-A");
        git(repo, "commit", "-q", "-m", "init");
        write(repo.resolve(name), "v2\n");

        Map<String, Object> panel = service.panel(repo.toString(), null, null);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> unstaged = (List<Map<String, Object>>) panel.get("unstaged");
        assertTrue(unstaged.stream().anyMatch(e -> name.equals(e.get("path"))),
                "未暂存清单应含原始中文路径，实际：" + unstaged);
    }

    // ==================== 写：commit ====================

    @Test
    void commitCreatesCommitWithMessage() throws Exception {
        write(repo.resolve("a.txt"), "x\n");
        git(repo, "add", "a.txt");
        Map<String, Object> out = service.commit(repo.toString(), null, "feat: 面板提交");
        assertEquals(true, out.get("ok"), out.toString());
        assertNotNull(out.get("sha"));
        assertEquals("feat: 面板提交", gitOut(repo, "log", "-1", "--pretty=%s").strip());
    }

    @Test
    void commitRejectsEmptyStagingArea() throws Exception {
        write(repo.resolve("a.txt"), "x\n");
        // 有工作区改动但没暂存：必须拒，且提示要先加入暂存区
        Map<String, Object> out = service.commit(repo.toString(), null, "msg");
        assertEquals(false, out.get("ok"));
        assertTrue(String.valueOf(out.get("error")).contains("暂存区为空"), out.toString());
    }

    @Test
    void commitRejectsBlankMessage() {
        Map<String, Object> out = service.commit(repo.toString(), null, "   ");
        assertEquals(false, out.get("ok"));
        assertTrue(String.valueOf(out.get("error")).contains("提交信息"), out.toString());
    }

    @Test
    void commitRejectsSensitiveFileInIndex() throws Exception {
        // 绕过面板的 stage 直接 git add：模拟「别的工具把它放进暂存区」
        write(repo.resolve(".env"), "SECRET=1\n");
        git(repo, "add", "-f", ".env");
        Map<String, Object> out = service.commit(repo.toString(), null, "msg");
        assertEquals(false, out.get("ok"), out.toString());
        assertTrue(String.valueOf(out.get("error")).contains("敏感文件"), out.toString());
        // 必须真的没产生提交。用 rev-parse 的退出码判断，不能用 git log 的输出是否为空：
        // 空仓库里 git log 会把 fatal 打进 stderr，redirectErrorStream 一合并就「看起来有内容」。
        // 带 --quiet 时 HEAD 不存在返回 1（不带是 128），这里只关心「解析不出来」。
        assertTrue(gitExit(repo, "rev-parse", "--verify", "--quiet", "HEAD") != 0);
    }

    @Test
    void commitRejectsBinaryFile() throws Exception {
        byte[] binary = new byte[64];
        binary[10] = 0; // NUL → 二进制嗅探命中
        Files.write(repo.resolve("blob.bin"), binary);
        git(repo, "add", "-f", "blob.bin");
        Map<String, Object> out = service.commit(repo.toString(), null, "msg");
        assertEquals(false, out.get("ok"), out.toString());
        assertTrue(String.valueOf(out.get("error")).contains("二进制"), out.toString());
    }

    /** PNG 是数据资产，面板提交应放行（PLAN-GIT-BINARY-POLICY，与 Agent 工具同口径）。 */
    @Test
    void commitAllowsPngFile() throws Exception {
        // 真实 PNG 头部含 NUL：旧口径必被拒，新口径按扩展名归入数据资产放行
        byte[] png = new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0};
        Files.write(repo.resolve("icon.png"), png);
        git(repo, "add", "-f", "icon.png");
        Map<String, Object> out = service.commit(repo.toString(), null, "feat: icon");
        assertEquals(true, out.get("ok"), out.toString());
    }

    @Test
    void commitRejectsOversizedFile() throws Exception {
        // 6MB > 5MB 上限
        byte[] big = new byte[6 * 1024 * 1024];
        for (int i = 0; i < big.length; i++) {
            big[i] = 'a';
        }
        Files.write(repo.resolve("big.txt"), big);
        git(repo, "add", "-f", "big.txt");
        Map<String, Object> out = service.commit(repo.toString(), null, "msg");
        assertEquals(false, out.get("ok"), out.toString());
        assertTrue(String.valueOf(out.get("error")).contains("超过"), out.toString());
    }

    // ==================== 写：push ====================

    @Test
    void pushToLocalBareRemoteSetsUpstream() throws Exception {
        write(repo.resolve("a.txt"), "x\n");
        git(repo, "add", "a.txt");
        git(repo, "commit", "-q", "-m", "first");
        Path bare = tempDir.resolve("remote.git");
        git(tempDir, "init", "-q", "--bare", "-b", "main", bare.toString());
        git(repo, "remote", "add", "origin", bare.toString());

        Map<String, Object> out = service.push(repo.toString(), null, null);
        assertEquals(true, out.get("ok"), out.toString());
        assertEquals("main", out.get("branch"));
        assertEquals("origin", out.get("remote"));
        // 首次推送没有 upstream：必须 -u，且远端真收到
        assertEquals(true, out.get("newUpstream"));
        assertFalse(gitOut(bare, "log", "--oneline").strip().isEmpty());
    }

    @Test
    void pushRejectsDetachedHead() throws Exception {
        write(repo.resolve("a.txt"), "x\n");
        git(repo, "add", "a.txt");
        git(repo, "commit", "-q", "-m", "first");
        String sha = gitOut(repo, "rev-parse", "HEAD").strip();
        git(repo, "checkout", "-q", sha);

        Map<String, Object> out = service.push(repo.toString(), null, null);
        assertEquals(false, out.get("ok"));
        assertTrue(String.valueOf(out.get("error")).contains("分离 HEAD"), out.toString());
    }

    @Test
    void pushFailureIsReportedNotThrown() throws Exception {
        write(repo.resolve("a.txt"), "x\n");
        git(repo, "add", "a.txt");
        git(repo, "commit", "-q", "-m", "first");
        // 没配 remote：push 会失败，必须返回 ok=false + 原因，不能抛异常把接口打成 500
        Map<String, Object> out = service.push(repo.toString(), null, null);
        assertEquals(false, out.get("ok"));
        assertNotNull(out.get("error"));
    }

    // ==================== 安全边界 ====================

    @Test
    void nonRepoIsReportedAsErrorNotException() throws Exception {
        Path plain = Files.createTempDirectory(Path.of("/tmp"), "himate-gitpanel-plain");
        try {
            props.setCwd(plain.toString());
            ShellSettings wide = new ShellSettings(memoryStore(), emptyProjects(), props, storagePaths());
            wide.setDirs(List.of(tempDir.toString(), plain.toString()));
            GitPanelService svc = new GitPanelService(wide, new SubprocessEnv());
            Map<String, Object> out = svc.panel(plain.toString(), null, null);
            assertEquals(false, out.get("ok"));
            assertTrue(String.valueOf(out.get("error")).startsWith("不是 git 仓库"), out.toString());
        } finally {
            Files.deleteIfExists(plain);
        }
    }

    @Test
    void outsideAllowedDirIsRejected() throws Exception {
        Path other = Files.createTempDirectory(Path.of("/tmp"), "himate-gitpanel-outside");
        try {
            // 允许目录只有 tempDir，other 在 /tmp 下 → resolveCwd 必须挡
            Map<String, Object> out = service.panel(other.toString(), null, null);
            assertEquals(false, out.get("ok"));
            assertTrue(String.valueOf(out.get("error")).contains("不在允许范围"), out.toString());
        } finally {
            Files.deleteIfExists(other);
        }
    }

    // ==================== 辅助 ====================

    private ShellProperties props(boolean allowed, String mode) {
        ShellProperties p = new ShellProperties();
        p.setAllowed(allowed);
        p.setMode(mode);
        p.setCwd(tempDir.toString());
        p.setMaxTimeoutSeconds(30);
        return p;
    }

    private SessionMetaStore memoryStore() {
        return new SessionMetaStore(null) {
            private final Map<String, String> kv = new HashMap<>();

            @Override
            public String getConfig(String key) {
                return kv.get(key);
            }

            @Override
            public void putConfig(String key, String value) {
                kv.put(key, value);
            }
        };
    }

    private ProjectStore emptyProjects() {
        return new ProjectStore(null, new com.fasterxml.jackson.databind.ObjectMapper(), memoryStore()) {
            @Override
            public List<Path> existingDirs() {
                return List.of();
            }

            @Override
            public ProjectStore.Project projectOfSession(String sessionId) {
                return null;
            }
        };
    }

    private StoragePathService storagePaths() {
        return new StoragePathService(
                org.mockito.Mockito.mock(SessionMetaStore.class),
                tempDir.resolve("storage").toString());
    }

    private ShellSettings settings(ShellProperties p) {
        ShellSettings s = new ShellSettings(memoryStore(), emptyProjects(), p, storagePaths());
        s.setDirs(List.of(tempDir.toString()));
        return s;
    }

    private static void write(Path file, String content) throws Exception {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private static String gitOut(Path cwd, String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(command).directory(cwd.toFile()).redirectErrorStream(true);
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        p.waitFor();
        return out;
    }

    /** 只要退出码的 git 调用：判断「有没有产生提交」必须看退出码，不能看输出是否为空。 */
    private static int gitExit(Path cwd, String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(command).directory(cwd.toFile()).redirectErrorStream(true);
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        Process p = pb.start();
        p.getInputStream().readAllBytes();
        return p.waitFor();
    }

    private static void git(Path cwd, String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(command).directory(cwd.toFile()).redirectErrorStream(true);
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        // setup 阶段失败要立刻炸：否则后面的断言会以「奇怪的结果」暴露，掩盖真实原因
        if (p.waitFor() != 0) {
            throw new IllegalStateException("git " + String.join(" ", args) + " 失败：" + out);
        }
    }
}
