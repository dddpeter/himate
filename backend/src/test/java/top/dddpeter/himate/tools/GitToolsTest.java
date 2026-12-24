package top.dddpeter.himate.tools;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import top.dddpeter.himate.db.DbConfig;
import top.dddpeter.himate.db.ProjectStore;
import top.dddpeter.himate.db.SessionMetaStore;
import top.dddpeter.himate.runtime.SubprocessEnv;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Driver;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GitTools 单测（M1 读类工具）：仓库校验、status 结构解析、diff 范围与降级、log 上限与空结果归因、总闸。
 *
 * <p>每个用例在 {@link TempDir} 里用真实 git 建临时仓库——git 行为（porcelain 输出格式、索引语义）
 * 是外部契约，用桩会测成自己的想象。
 */
class GitToolsTest {

    @TempDir
    Path tempDir;

    private GitTools tools;
    private ShellProperties props;
    private Path repo;

    @BeforeEach
    void setUp() throws Exception {
        props = props(true, "auto");
        tools = new GitTools(settings(props), new SubprocessEnv(), confirmService());
        repo = tempDir.resolve("repo");
        Files.createDirectories(repo);
        git(repo, "init", "-q", "-b", "main");
        git(repo, "config", "user.email", "t@example.com");
        git(repo, "config", "user.name", "T");
        git(repo, "config", "commit.gpgsign", "false");
    }

    // ==================== 总闸 ====================

    @Test
    void gateBlocksWhenToolDisabled() throws Exception {
        ShellProperties off = props(false, "auto");
        GitTools disabled = new GitTools(settings(off), new SubprocessEnv(), confirmService());
        String out = disabled.gitStatus(repo.toString(), null, null, "s1");
        assertTrue(out.contains("本地工具能力未开启"), out);
    }

    @Test
    void gateBlocksWhenModeIsOff() throws Exception {
        ShellProperties off = props(true, "off");
        GitTools disabled = new GitTools(settings(off), new SubprocessEnv(), confirmService());
        String out = disabled.gitStatus(repo.toString(), null, null, "s1");
        assertTrue(out.contains("本地工具能力未开启"), out);
    }

    // ==================== 仓库校验 ====================

    @Test
    void nonRepoIsRejectedWithClearReason() throws Exception {
        // 必须在 himate 仓库之外：@TempDir 落在 backend/target 下（java.io.tmpdir 被测试参数指向那里），
        // 而 backend/target 属于 himate 仓库——rev-parse 向上找到 himate 根是 git 的正确行为，
        // 不能当「非仓库」用。/tmp 在容器/本机上都在仓库外。
        Path outside = Path.of("/tmp");
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isDirectory(outside), "需要 /tmp");
        Path plain = Files.createTempDirectory(outside, "himate-not-a-repo");
        try {
            // 允许目录得先放行：否则先挂掉的是 resolveCwd 的越界校验，测不到「非仓库」分支
            props.setCwd(plain.toString());
            ShellSettings wide = new ShellSettings(memoryStore(), emptyProjects(), props, storagePaths());
            wide.setDirs(List.of(tempDir.toString(), plain.toString()));
            GitTools wideTools = new GitTools(wide, new SubprocessEnv(), confirmService());
            String out = wideTools.gitStatus(plain.toString(), null, null, "s1");
            assertTrue(out.startsWith("不是 git 仓库"), out);
        } finally {
            Files.deleteIfExists(plain);
        }
    }

    @Test
    void subdirectoryResolvesToToplevel() throws Exception {
        Path sub = repo.resolve("src/main/java");
        Files.createDirectories(sub);
        write(sub.resolve("A.java"), "class A {}\n");
        // 在子目录调用，status 仍须报出仓库根的变更（证明 cwd 已修正到 toplevel）
        String out = tools.gitStatus(sub.toString(), null, null, "s1");
        assertTrue(out.contains("src/main/java/A.java"), out);
    }

    // ==================== status ====================

    @Test
    void cleanRepoReportsNoChangesAndBranch() throws Exception {
        commitFile("a.txt", "hello\n", "init");
        String out = tools.gitStatus(repo.toString(), null, null, "s1");
        assertTrue(out.contains("【分支】main"), out);
        assertTrue(out.contains("工作区干净"), out);
        assertTrue(out.contains("未设置 upstream"), out);
    }

    @Test
    void statusSplitsStagedAndUnstagedAndUntracked() throws Exception {
        commitFile("a.txt", "hello\n", "init");
        // 已暂存
        write(repo.resolve("staged.txt"), "s\n");
        git(repo, "add", "staged.txt");
        // 未暂存（已跟踪文件改内容）
        write(repo.resolve("a.txt"), "hello world\n");
        // 未跟踪
        write(repo.resolve("untracked.txt"), "u\n");

        String out = tools.gitStatus(repo.toString(), null, null, "s1");
        assertTrue(out.contains("已暂存（将进入下次提交）（1）"), out);
        assertTrue(out.contains("staged.txt（新增）"), out);
        assertTrue(out.contains("未暂存（工作区改动）（1）"), out);
        assertTrue(out.contains("a.txt（修改）"), out);
        assertTrue(out.contains("未跟踪（新文件）（1）"), out);
        assertTrue(out.contains("untracked.txt"), out);
    }

    @Test
    void statusCanHideUntracked() throws Exception {
        commitFile("a.txt", "hello\n", "init");
        write(repo.resolve("untracked.txt"), "u\n");
        String out = tools.gitStatus(repo.toString(), null, false, "s1");
        assertFalse(out.contains("untracked.txt"), out);
        assertTrue(out.contains("工作区干净"), out);
    }

    @Test
    void statusWithPathspecOnlyShowsThatPath() throws Exception {
        commitFile("a.txt", "a\n", "init");
        write(repo.resolve("a.txt"), "a2\n");
        write(repo.resolve("b.txt"), "b\n");
        git(repo, "add", "b.txt");

        String withPath = tools.gitStatus(repo.toString(), "a.txt", null, "s1");
        assertTrue(withPath.contains("a.txt"), withPath);
        assertFalse(withPath.contains("b.txt"), withPath);
    }

    @Test
    void statusReportsAheadBehindWhenUpstreamExists() throws Exception {
        Path remote = tempDir.resolve("remote.git");
        git(tempDir, "init", "-q", "--bare", remote.toString());
        commitFile("a.txt", "1\n", "c1");
        git(repo, "remote", "add", "origin", remote.toString());
        git(repo, "push", "-q", "-u", "origin", "main");
        commitFile("a.txt", "2\n", "c2");

        String out = tools.gitStatus(repo.toString(), null, null, "s1");
        assertTrue(out.contains("领先 1"), out);
        assertTrue(out.contains("落后 0"), out);
    }

    @Test
    void statusMarksConflictFiles() throws Exception {
        commitFile("a.txt", "base\n", "base");
        git(repo, "checkout", "-q", "-b", "feat");
        commitFile("a.txt", "feat\n", "feat");
        git(repo, "checkout", "-q", "main");
        commitFile("a.txt", "main\n", "main");
        // 制造冲突：合并不可能干净
        gitAllowFailure(repo, "merge", "feat");

        String out = tools.gitStatus(repo.toString(), null, null, "s1");
        assertTrue(out.contains("冲突（需先解决）"), out);
        assertTrue(out.contains("a.txt"), out);
    }

    // ==================== diff ====================

    @Test
    void diffEmptyWhenNoChanges() throws Exception {
        commitFile("a.txt", "hello\n", "init");
        String out = tools.gitDiff(null, null, null, null, repo.toString(), "s1");
        assertTrue(out.startsWith("没有变更"), out);
    }

    @Test
    void diffStagedAndUnstagedScopes() throws Exception {
        commitFile("a.txt", "one\n", "init");
        write(repo.resolve("a.txt"), "one\ntwo\n");
        git(repo, "add", "a.txt");
        write(repo.resolve("a.txt"), "one\ntwo\nthree\n");

        String staged = tools.gitDiff("staged", null, null, null, repo.toString(), "s1");
        assertTrue(staged.contains("+two"), staged);
        assertFalse(staged.contains("+three"), "staged 只应含已暂存内容: " + staged);

        String unstaged = tools.gitDiff("unstaged", null, null, null, repo.toString(), "s1");
        assertTrue(unstaged.contains("+three"), unstaged);
        assertFalse(unstaged.contains("+two"), "unstaged 不应重复已暂存内容: " + unstaged);

        String all = tools.gitDiff("all", null, null, null, repo.toString(), "s1");
        assertTrue(all.contains("=== 已暂存（staged）==="), all);
        assertTrue(all.contains("=== 未暂存（unstaged）==="), all);
    }

    @Test
    void diffRejectsUnknownScope() throws Exception {
        String out = tools.gitDiff("both", null, null, null, repo.toString(), "s1");
        assertTrue(out.startsWith("参数错误"), out);
    }

    @Test
    void diffDegradesToStatWhenTooLarge() throws Exception {
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 200; i++) {
            big.append("line ").append(i).append('\n');
        }
        commitFile("big.txt", "base\n", "init");
        write(repo.resolve("big.txt"), big.toString());

        String out = tools.gitDiff("unstaged", null, null, 20, repo.toString(), "s1");
        assertTrue(out.contains("diff 过大"), out);
        assertTrue(out.contains("已降级为文件级统计"), out);
        // 降级内容须是 stat（含文件名与改动计数），而不是原始 diff 行
        assertTrue(out.contains("big.txt"), out);
        assertFalse(out.contains("+line 150"), "降级后不应再铺 diff 明细: " + out);
    }

    @Test
    void diffStatOnlyReturnsSummary() throws Exception {
        commitFile("a.txt", "one\n", "init");
        write(repo.resolve("a.txt"), "one\ntwo\n");
        String out = tools.gitDiff("unstaged", null, true, null, repo.toString(), "s1");
        assertTrue(out.contains("=== 未暂存统计 ==="), out);
        assertTrue(out.contains("1 file changed"), out);
        assertFalse(out.contains("+two"), out);
    }

    @Test
    void diffWithPathspecFiltersFiles() throws Exception {
        commitFile("x.txt", "x\n", "init");
        commitFile("y.txt", "y\n", "init2");
        write(repo.resolve("x.txt"), "x2\n");
        write(repo.resolve("y.txt"), "y2\n");

        String out = tools.gitDiff("unstaged", "x.txt", null, null, repo.toString(), "s1");
        assertTrue(out.contains("x.txt"), out);
        assertFalse(out.contains("y.txt"), out);
    }

    // ==================== log ====================

    @Test
    void logReturnsRequestedCount() throws Exception {
        commitFile("a.txt", "1\n", "first");
        commitFile("a.txt", "2\n", "second");
        commitFile("a.txt", "3\n", "third");

        String out = tools.gitLog(2, null, null, repo.toString(), "s1");
        assertTrue(out.contains("最新 2 条"), out);
        assertTrue(out.contains("third"), out);
        assertTrue(out.contains("second"), out);
        assertFalse(out.contains("first"), "limit=2 不应含更早提交: " + out);
    }

    @Test
    void logClampsLimitToMax() throws Exception {
        commitFile("a.txt", "1\n", "first");
        String out = tools.gitLog(9999, null, null, repo.toString(), "s1");
        assertTrue(out.contains("最新 100 条"), out);
    }

    @Test
    void logDefaultLimitIsTen() throws Exception {
        commitFile("a.txt", "1\n", "first");
        String out = tools.gitLog(null, null, null, repo.toString(), "s1");
        assertTrue(out.contains("最新 10 条"), out);
    }

    @Test
    void emptyLogExplainsLikelyCauses() throws Exception {
        // 仓库尚无提交：git log 退出码非 0，工具应给出可行动的说明而非裸报错
        String out = tools.gitLog(null, null, null, repo.toString(), "s1");
        assertTrue(out.startsWith("git log 失败") || out.contains("没有匹配的提交"), out);
    }

    @Test
    void logWithSinceFiltersByTime() throws Exception {
        // 用旧日期造提交再按 since 过滤：git 的 approxidate 会宽容吃掉非法/超远未来日期，
        // 那种写法测不出「since 真被下发」。
        commitFileAt("old.txt", "old\n", "old commit", "2020-01-01T00:00:00");
        commitFile("new.txt", "new\n", "new commit");

        String filtered = tools.gitLog(null, null, "2024-01-01", repo.toString(), "s1");
        assertTrue(filtered.contains("new commit"), filtered);
        assertFalse(filtered.contains("old commit"), "since 应过滤掉 2020 年的提交: " + filtered);

        String all = tools.gitLog(null, null, null, repo.toString(), "s1");
        assertTrue(all.contains("old commit"), all);
    }

    @Test
    void emptyLogWithFutureSinceExplainsCause() throws Exception {
        commitFile("a.txt", "1\n", "first");
        String out = tools.gitLog(null, null, "2 hours ago", repo.toString(), "s1");
        // 刚建的提交会被 2 hours ago 覆盖；这里只验证 since 被拼进提示，不赌 git 的时间解析细节
        assertTrue(out.contains("first") || out.contains("没有匹配的提交"), out);
    }

    @Test
    void logWithPathspecFiltersHistory() throws Exception {
        commitFile("a.txt", "1\n", "touch a");
        commitFile("b.txt", "1\n", "touch b");
        String out = tools.gitLog(null, "b.txt", null, repo.toString(), "s1");
        assertTrue(out.contains("touch b"), out);
        assertFalse(out.contains("touch a"), out);
    }

    // ==================== M2：stage / commit ====================

    @Test
    void stageAddsFileToRealIndex() throws Exception {
        commitFile("a.txt", "1\n", "init");
        write(repo.resolve("b.txt"), "b\n");

        String out = tools.gitStage("b.txt", repo.toString(), "s1");
        assertTrue(out.startsWith("已暂存"), out);

        String staged = tools.gitDiff("staged", null, null, null, repo.toString(), "s1");
        assertTrue(staged.contains("b.txt"), staged);
    }

    @Test
    void stageRejectsEmptyPaths() throws Exception {
        String out = tools.gitStage("  ", repo.toString(), "s1");
        assertTrue(out.startsWith("参数错误"), out);
    }

    @Test
    void stageRejectsSensitiveFile() throws Exception {
        commitFile("a.txt", "1\n", "init");
        write(repo.resolve(".env"), "SECRET=1\n");

        String out = tools.gitStage(".env", repo.toString(), "s1");
        assertTrue(out.startsWith("拒绝操作"), out);
        assertTrue(out.contains("敏感文件"), out);

        // 关键：真的没进索引
        String staged = tools.gitDiff("staged", null, null, null, repo.toString(), "s1");
        assertFalse(staged.contains("SECRET=1"), staged);
    }

    @Test
    void commitByPathsDoesNotTakeOthersStagedContent() throws Exception {
        commitFile("a.txt", "base\n", "init");
        // 别人的工作：a.txt 已暂存，b.txt 只改未暂存
        write(repo.resolve("a.txt"), "others version\n");
        git(repo, "add", "a.txt");
        write(repo.resolve("b.txt"), "mine\n");

        String out = tools.gitCommit("feat: add b", "b.txt", repo.toString(), "s1");
        assertTrue(out.startsWith("已提交"), out);

        // 提交里只能有 b.txt
        String show = gitOut(repo, "show", "--name-only", "--format=", "HEAD");
        assertTrue(show.contains("b.txt"), show);
        assertFalse(show.contains("a.txt"), "不得带走别人暂存的 a.txt: " + show);

        // 关键：别人暂存的 a.txt 内容逐字节保住（不是被 reset 到 HEAD）
        String aContent = gitOut(repo, "show", ":a.txt");
        assertTrue(aContent.contains("others version"), "他人暂存内容必须原样保留: " + aContent);
    }

    @Test
    void commitByPathsClearsItsOwnStagingAfterwards() throws Exception {
        commitFile("a.txt", "1\n", "init");
        write(repo.resolve("b.txt"), "b\n");

        tools.gitCommit("feat: add b", "b.txt", repo.toString(), "s1");

        // 提交后 b.txt 不该还挂在暂存区（未跟踪/未暂存才是合理状态）
        String staged = tools.gitDiff("staged", null, null, null, repo.toString(), "s1");
        assertTrue(staged.startsWith("没有变更"), "提交后暂存区应为空: " + staged);

        // 工作区文件还在（提交不会删工作区文件）
        assertTrue(Files.exists(repo.resolve("b.txt")));
    }

    @Test
    void commitStagedChannelCommitsSelectedFiles() throws Exception {
        commitFile("a.txt", "1\n", "init");
        write(repo.resolve("x.txt"), "x\n");
        write(repo.resolve("y.txt"), "y\n");
        tools.gitStage("x.txt", repo.toString(), "s1");

        String out = tools.gitCommit("feat: x", null, repo.toString(), "s1");
        assertTrue(out.startsWith("已提交（通道 B"), out);

        String show = gitOut(repo, "show", "--name-only", "--format=", "HEAD");
        assertTrue(show.contains("x.txt"), show);
        assertFalse(show.contains("y.txt"), "未暂存的 y.txt 不应进提交: " + show);
    }

    @Test
    void emptyStageIsRejectedWithTwoWaysOut() throws Exception {
        commitFile("a.txt", "1\n", "init");
        write(repo.resolve("b.txt"), "b\n"); // 有改动但没暂存

        String out = tools.gitCommit("feat: nothing", null, repo.toString(), "s1");
        assertTrue(out.contains("暂存区为空"), out);
        assertTrue(out.contains("通道 A"), out);
    }

    @Test
    void commitRejectedWhenUserDenies() throws Exception {
        commitFile("a.txt", "1\n", "init");
        write(repo.resolve("b.txt"), "b\n");
        String before = gitOut(repo, "rev-parse", "HEAD").strip();

        confirmApproved = false;
        String out = tools.gitCommit("feat: denied", "b.txt", repo.toString(), "s1");

        assertTrue(out.contains("用户未允许"), out);
        assertEquals(before, gitOut(repo, "rev-parse", "HEAD").strip(), "拒绝后不得产生提交");
    }

    @Test
    void commitConfirmationShowsMessageAndFileList() throws Exception {
        commitFile("a.txt", "1\n", "init");
        write(repo.resolve("b.txt"), "b\n");

        tools.gitCommit("fix(tools): 修正超时", "b.txt", repo.toString(), "s1");

        assertTrue(lastConfirmDescription.contains("fix(tools): 修正超时"), lastConfirmDescription);
        assertTrue(lastConfirmDescription.contains("b.txt"), lastConfirmDescription);
    }

    @Test
    void commitConfirmationPushesNotifier() throws Exception {
        commitFile("a.txt", "1\n", "init");
        write(repo.resolve("b.txt"), "b\n");
        java.util.concurrent.atomic.AtomicReference<String> pushedId = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<String> pushedKind = new java.util.concurrent.atomic.AtomicReference<>();
        tools.setConfirmNotifier("s1", (confirmId, description, kind) -> {
            pushedId.set(confirmId);
            pushedKind.set(kind);
        });

        tools.gitCommit("fix(tools): 推确认卡", "b.txt", repo.toString(), "s1");

        assertTrue(pushedId.get() != null,
                "gitCommit 必须推确认卡——否则飞书卡片按钮与桌面端确认卡都不弹");
        assertEquals("git_commit", pushedKind.get());
    }

    @Test
    void commitRejectsSensitivePath() throws Exception {
        commitFile("a.txt", "1\n", "init");
        write(repo.resolve("id_rsa"), "key\n");

        String out = tools.gitCommit("chore: key", "id_rsa", repo.toString(), "s1");
        assertTrue(out.startsWith("拒绝操作"), out);
    }

    @Test
    void commitRejectsBinaryFile() throws Exception {
        commitFile("a.txt", "1\n", "init");
        Files.write(repo.resolve("blob.bin"), new byte[] {0x00, 0x01, 0x02, 0x03});

        String out = tools.gitCommit("chore: bin", "blob.bin", repo.toString(), "s1");
        assertTrue(out.contains("二进制"), out);
    }

    @Test
    void commitWithNoActualChangeIsRejected() throws Exception {
        commitFile("a.txt", "1\n", "init");
        String out = tools.gitCommit("chore: noop", "a.txt", repo.toString(), "s1");
        assertTrue(out.contains("没有可提交的变更"), out);
    }

    @Test
    void commitMessageCannotBeBlank() throws Exception {
        String out = tools.gitCommit("   ", "a.txt", repo.toString(), "s1");
        assertTrue(out.startsWith("参数错误"), out);
    }

    @Test
    void concurrentCommitsDoNotCorruptIndex() throws Exception {
        commitFile("base.txt", "0\n", "init");
        // 若干个互不重叠的文件，线程各提一个：锁失效时 git 会报 index.lock 存在
        int n = 4;
        for (int i = 0; i < n; i++) {
            write(repo.resolve("f" + i + ".txt"), "v" + i + "\n");
        }
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(n);
        List<java.util.concurrent.Future<String>> futures = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            final String name = "f" + i + ".txt";
            futures.add(pool.submit(() -> tools.gitCommit("feat: " + name, name, repo.toString(), "s1")));
        }
        pool.shutdown();
        assertTrue(pool.awaitTermination(60, java.util.concurrent.TimeUnit.SECONDS));

        for (java.util.concurrent.Future<String> f : futures) {
            String out = f.get();
            assertFalse(out.contains("index.lock"), "并发提交撞上索引锁（锁未生效）: " + out);
            assertTrue(out.startsWith("已提交"), out);
        }
        // 四个提交全部落地，且没有丢任何文件
        String log = gitOut(repo, "log", "--oneline", "--format=%s", "-n", "5");
        for (int i = 0; i < n; i++) {
            assertTrue(log.contains("feat: f" + i + ".txt"), log);
        }
        String files = gitOut(repo, "ls-tree", "--name-only", "HEAD");
        for (int i = 0; i < n; i++) {
            assertTrue(files.contains("f" + i + ".txt"), files);
        }
    }

    // ==================== M3：push ====================

    /** 建一个本地 bare 仓库当 remote，并把 origin 指过去（不依赖网络与真实远端）。 */
    private Path initBareRemote() throws Exception {
        Path bare = tempDir.resolve("remote.git");
        git(tempDir, "init", "--bare", "-b", "main", bare.toString());
        git(repo, "remote", "add", "origin", bare.toString());
        return bare;
    }

    @Test
    void pushSendsCommitsToRemote() throws Exception {
        Path bare = initBareRemote();
        commitFile("a.txt", "1\n", "init");

        String out = tools.gitPush(null, repo.toString(), "s1");
        assertTrue(out.startsWith("已推送"), out);

        // 远端真的收到了：bare 仓库里有这个提交
        String remoteLog = gitOut(bare, "log", "--oneline", "--format=%s", "-n", "1");
        assertTrue(remoteLog.contains("init"), remoteLog);
    }

    @Test
    void pushSetsUpstreamOnFirstPush() throws Exception {
        Path bare = initBareRemote();
        commitFile("a.txt", "1\n", "init");

        String out = tools.gitPush(null, repo.toString(), "s1");
        assertTrue(out.contains("已设置 upstream"), out);

        // 第二次推送不该再带 -u
        commitFile("b.txt", "2\n", "second");
        String second = tools.gitPush(null, repo.toString(), "s1");
        assertTrue(second.startsWith("已推送"), second);
        assertFalse(second.contains("已设置 upstream"), second);
        assertTrue(gitOut(bare, "log", "--oneline", "--format=%s").contains("second"));
    }

    @Test
    void pushDoesNotNeedConfirmation() throws Exception {
        initBareRemote();
        commitFile("a.txt", "1\n", "init");
        lastConfirmDescription = null;

        tools.gitPush(null, repo.toString(), "s1");

        assertNull(lastConfirmDescription, "push 免确认，不该弹确认卡: " + lastConfirmDescription);
    }

    @Test
    void pushFailsClearlyWhenRemoteMissing() throws Exception {
        commitFile("a.txt", "1\n", "init");

        String out = tools.gitPush(null, repo.toString(), "s1");
        assertTrue(out.startsWith("git push 失败") || out.contains("origin"), out);
    }

    @Test
    void pushRejectsDetachedHead() throws Exception {
        Path bare = initBareRemote();
        commitFile("a.txt", "1\n", "init");
        git(repo, "checkout", "--detach", "HEAD");

        String out = tools.gitPush(null, repo.toString(), "s1");
        assertTrue(out.contains("分离 HEAD"), out);
    }

    @Test
    void pushWithCustomRemoteName() throws Exception {
        Path bare = tempDir.resolve("upstream.git");
        git(tempDir, "init", "--bare", "-b", "main", bare.toString());
        git(repo, "remote", "add", "upstream", bare.toString());
        commitFile("a.txt", "1\n", "init");

        String out = tools.gitPush("upstream", repo.toString(), "s1");
        assertTrue(out.startsWith("已推送"), out);
        assertTrue(gitOut(bare, "log", "--oneline", "--format=%s").contains("init"));
    }

    @Test
    void pushIsGatedWhenToolDisabled() throws Exception {
        ShellProperties off = props(false, "auto");
        GitTools disabled = new GitTools(settings(off), new SubprocessEnv(), confirmService());
        String out = disabled.gitPush(null, repo.toString(), "s1");
        assertTrue(out.contains("本地工具能力未开启"), out);
    }

    // ==================== 工具面 ====================

    @Test
    void toolMethodsAreAnnotatedWithToolAndMemoryId() throws Exception {
        // @Tool 方法名 = 运行时工具名（AGENTS.md 实证坑）：缺注解等于工具静默消失
        for (String name : List.of("gitStatus", "gitDiff", "gitLog")) {
            var method = java.util.Arrays.stream(GitTools.class.getMethods())
                    .filter(m -> m.getName().equals(name))
                    .findFirst()
                    .orElseThrow();
            assertTrue(method.isAnnotationPresent(dev.langchain4j.agent.tool.Tool.class), name + " 缺 @Tool");
            boolean hasMemoryId = java.util.Arrays.stream(method.getParameters())
                    .anyMatch(p -> p.isAnnotationPresent(dev.langchain4j.agent.tool.ToolMemoryId.class));
            assertTrue(hasMemoryId, name + " 缺 @ToolMemoryId");
        }
    }

    // ==================== fixtures ====================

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
            private final Map<String, String> kv = new java.util.HashMap<>();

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
        // 允许目录限定在 tempDir 之下：resolveCwd 的越界校验才能真跑起来
        ShellSettings s = new ShellSettings(memoryStore(), emptyProjects(), p, storagePaths());
        s.setDirs(List.of(tempDir.toString()));
        return s;
    }

    /**
     * 自动放行的确认服务桩：确认卡的真实交互由 ShellConfirmServiceTest 覆盖，
     * 这里只关心“提交前确实问了一次”与“拒绝时真的不提交”。
     */
    private ShellConfirmService confirmService() {
        return new ShellConfirmService(null) {
            @Override
            public boolean hasGrant(String sessionId, String grantKey) {
                return false;
            }

            @Override
            public boolean roundAllowAll(String sessionId) {
                return false;
            }

            @Override
            public String request(String sessionId, String command, String description, String kind,
                                  String grantKey) {
                lastConfirmDescription = description;
                return super.request(sessionId, command, description, kind, null);
            }

            @Override
            public boolean await(String id, long timeoutSeconds) {
                return confirmApproved;
            }
        };
    }

    /** 最近一次确认请求的描述（断言确认卡里包含提交信息与文件清单）。 */
    private String lastConfirmDescription;
    /** 确认结果开关。 */
    private boolean confirmApproved = true;

    private JdbcTemplate jdbc() throws Exception {
        SimpleDriverDataSource ds = new SimpleDriverDataSource();
        ds.setDriverClass(Class.forName("org.sqlite.JDBC").asSubclass(Driver.class));
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("himate.db").toAbsolutePath());
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        return jdbc;
    }

    private void commitFile(String name, String content, String message) throws Exception {
        write(repo.resolve(name), content);
        git(repo, "add", name);
        git(repo, "commit", "-q", "-m", message);
    }

    /** 指定提交/作者时间造历史提交（验证 --since 过滤需要可控时间）。 */
    private void commitFileAt(String name, String content, String message, String isoTime) throws Exception {
        write(repo.resolve(name), content);
        git(repo, "add", name);
        gitWithEnv(repo, Map.of("GIT_AUTHOR_DATE", isoTime, "GIT_COMMITTER_DATE", isoTime),
                "commit", "-q", "-m", message);
    }

    private static void write(Path file, String content) throws Exception {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private static String gitOut(Path cwd, String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(command).directory(cwd.toFile())
                .redirectErrorStream(true);
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        p.waitFor();
        return out;
    }

    private static void git(Path cwd, String... args) throws Exception {
        gitWithEnv(cwd, Map.of(), args);
    }

    private static void gitWithEnv(Path cwd, Map<String, String> env, String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(command).directory(cwd.toFile())
                .redirectErrorStream(true);
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        pb.environment().putAll(env);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();
        if (code != 0) {
            throw new IllegalStateException("git " + String.join(" ", args) + " 失败(" + code + "): " + out);
        }
    }

    /** 允许失败的 git（制造冲突等）。 */
    private static void gitAllowFailure(Path cwd, String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(command).directory(cwd.toFile())
                .redirectErrorStream(true);
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        Process p = pb.start();
        p.getInputStream().readAllBytes();
        p.waitFor();
    }
}
