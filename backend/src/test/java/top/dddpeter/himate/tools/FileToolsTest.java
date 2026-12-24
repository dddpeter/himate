package top.dddpeter.himate.tools;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import top.dddpeter.himate.db.ProjectStore;
import top.dddpeter.himate.db.SessionMetaStore;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * FileTools 单测：路径越界、防盲写、唯一替换、行尾宽容、二进制、敏感文件确认、开关三档。
 *
 * <p>允许目录先收紧到 @TempDir——默认允许目录含用户主目录，而 @TempDir 就在其下，
 * 不收紧的话所有越界用例都会被放行，测不出任何东西。确认流程用真实线程：工具线程阻塞等待，
 * 测试线程回执。
 */
class FileToolsTest {

    @TempDir
    Path root;

    /** 允许目录：root/inside。越界目标：root/outside（同在 @TempDir 下，但不在允许范围内）。 */
    private Path inside;
    private Path outside;
    private final Map<String, String> kv = new HashMap<>();
    private ShellProperties props;
    private ShellSettings settings;
    private ShellConfirmService confirm;
    private FileTools tools;

    @BeforeEach
    void setUp() throws Exception {
        inside = Files.createDirectories(root.resolve("inside"));
        outside = Files.createDirectories(root.resolve("outside"));
        props = new ShellProperties();
        props.setAllowed(true);
        props.setMode("auto");
        props.setCwd(inside.toString());
        props.setConfirmTimeoutSeconds(5);
        SessionMetaStore store = new SessionMetaStore(null) {
            @Override public String getConfig(String key) { return kv.get(key); }
            @Override public void putConfig(String key, String value) { kv.put(key, value); }
        };
        ProjectStore emptyProjects = new ProjectStore(null, new com.fasterxml.jackson.databind.ObjectMapper(), store) {
            @Override public java.util.List<Path> existingDirs() { return java.util.List.of(); }
            @Override public ProjectStore.Project projectOfSession(String sessionId) { return null; }
        };
        settings = new ShellSettings(store, emptyProjects, props, new top.dddpeter.himate.tools.StoragePathService(org.mockito.Mockito.mock(top.dddpeter.himate.db.SessionMetaStore.class), inside.toString()));
        settings.setDirs(List.of(inside.toString()));
        confirm = new ShellConfirmService(null);
        tools = new FileTools(settings, confirm, props, null, new top.dddpeter.himate.service.StopSignalRegistry());
    }

    private Path file(String name, String content) throws Exception {
        Path p = inside.resolve(name);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardCharsets.UTF_8);
        return p;
    }

    private static String read(Path p) throws Exception {
        return Files.readString(p, StandardCharsets.UTF_8);
    }

    // ==================== 开关 ====================

    @Test
    void 总闸关闭时五个工具都不可用() throws Exception {
        Path f = file("a.txt", "hello");
        settings.setEnabled(false);
        assertTrue(tools.readFile(f.toString(), null, null, "s").contains("未开启"));
        assertTrue(tools.listDir(null, null, "s").contains("未开启"));
        assertTrue(tools.grep("hello", null, null, "s").contains("未开启"));
        assertTrue(tools.writeFile(inside.resolve("b.txt").toString(), "x", "s").contains("未开启"));
        assertTrue(tools.editFile(f.toString(), "hello", "bye", "s").contains("未开启"));
        assertEquals("hello", read(f), "关闭时不能有任何写入");
    }

    @Test
    void 模式为off时同样不可用() throws Exception {
        settings.setMode("off");
        assertTrue(tools.listDir(null, null, "s").contains("未开启"));
    }

    // ==================== 路径越界 ====================

    @Test
    void 允许目录外的文件读写都被拒绝() throws Exception {
        Path secret = outside.resolve("secret.txt");
        Files.writeString(secret, "top secret");

        String r = tools.readFile(secret.toString(), null, null, "s");
        assertTrue(r.contains("不在允许范围"), r);
        assertEquals("top secret", read(secret), "越界文件内容不能泄露");

        String w = tools.writeFile(secret.toString(), "clobbered", "s");
        assertTrue(w.contains("不在允许范围"), w);
        assertEquals("top secret", read(secret), "越界文件不能被改写");
    }

    @Test
    void 用点点点穿越出去也被拒绝() {
        String rel = inside.resolve("../outside/x.txt").toString();
        assertTrue(tools.readFile(rel, null, null, "s").contains("不在允许范围"));
        assertTrue(tools.writeFile(rel, "x", "s").contains("不在允许范围"));
        assertFalse(Files.exists(outside.resolve("x.txt")));
    }

    @Test
    void 新建文件时父目录的真实路径也要在范围内() throws Exception {
        // inside/link → outside：新建 outside 里的文件，路径却写成 inside/link/...
        Path link = inside.resolve("link");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (Exception e) {
            // Windows 无符号链接权限时跳过（需要开发者模式或提权）
            assumeTrue(false, "无法创建符号链接，跳过: " + e.getMessage());
        }
        String w = tools.writeFile(link.resolve("via-link.txt").toString(), "x", "s");
        assertTrue(w.contains("不在允许范围"), w);
        assertFalse(Files.exists(outside.resolve("via-link.txt")), "不能借符号链接写到允许目录外");
    }

    @Test
    void 已存在文件的符号链接按真实目标校验() throws Exception {
        Path target = outside.resolve("target.txt");
        Files.writeString(target, "orig");
        Path link = inside.resolve("alias.txt");
        try {
            Files.createSymbolicLink(link, target);
        } catch (Exception e) {
            assumeTrue(false, "无法创建符号链接，跳过: " + e.getMessage());
        }
        assertTrue(tools.readFile(link.toString(), null, null, "s").contains("不在允许范围"));
        assertTrue(tools.writeFile(link.toString(), "x", "s").contains("不在允许范围"));
        assertEquals("orig", read(target));
    }

    @Test
    void 不存在的路径给出明确提示而不是抛异常() {
        assertTrue(tools.readFile(inside.resolve("nope.txt").toString(), null, null, "s").contains("不存在"));
        assertTrue(tools.editFile(inside.resolve("nope.txt").toString(), "a", "b", "s").contains("不存在"));
        assertTrue(tools.grep("x", inside.resolve("nope").toString(), null, "s").contains("不存在"));
    }

    @Test
    void grep不会走出允许目录() throws Exception {
        Files.createDirectories(inside.resolve("sub"));
        Files.writeString(inside.resolve("sub/ok.txt"), "needle here");
        Files.writeString(outside.resolve("o.txt"), "needle outside");
        // 搜索根目录设为上一级：walk 会走进 outside，但越界文件必须被跳过
        String out = tools.grep("needle", root.toString(), null, "s");
        assertFalse(out.contains("o.txt"), "越界文件不能出现在结果里: " + out);
    }

    @Test
    void grep跳过符号链接文件() throws Exception {
        // 链接目标本身也在允许目录内——即便如此，链接文件也跳过：
        // isAllowedAny 只看路径字符串，目标在不在允许范围它说了不算
        Path target = file("real.txt", "needle-in-link");
        Path link = inside.resolve("alias.txt");
        try {
            Files.createSymbolicLink(link, target);
        } catch (Exception e) {
            assumeTrue(false, "无法创建符号链接，跳过: " + e.getMessage());
        }
        String out = tools.grep("needle-in-link", inside.toString(), null, "s");
        assertFalse(out.contains("alias.txt"), "符号链接文件应被跳过: " + out);
        // 真身仍可被 grep 到
        assertTrue(out.contains("real.txt"), out);
    }

    // ==================== 读 ====================

    @Test
    void 读取带行号并可分段() throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 50; i++) {
            sb.append("line").append(i).append('\n');
        }
        Path f = file("lines.txt", sb.toString());

        String all = tools.readFile(f.toString(), null, null, "s");
        assertTrue(all.contains("共 50 行"), all);
        assertTrue(all.contains(" 1│ line1"), all);

        String part = tools.readFile(f.toString(), 10, 3, "s-seg");
        assertTrue(part.contains("显示第 10–12 行"), part);
        assertTrue(part.contains("10│ line10"), part);
        assertTrue(part.contains("12│ line12"), part);
        assertFalse(part.contains("line13"), part);
        assertTrue(part.contains("start_line=13"), "应提示如何继续读: " + part);
    }

    @Test
    void 重复读取同文件直接返回内容() throws Exception {
        // 2026-12-11 口径（参考 agentscope）：read 无去重拦截——压缩收走原文后重读必须能
        // 拿到真实内容，否则模型拿 grep 片段拼 old_text 匹配失败，死循环无法改代码
        Path f = file("repeat.txt", "a\nb\nc\n");
        String first = tools.readFile(f.toString(), null, null, "s-reread");
        assertFalse(first.contains("重复读取提醒"), "不应再有软提醒: " + first);

        String second = tools.readFile(f.toString(), null, null, "s-reread");
        assertTrue(second.contains("b"), "重读应再次返回内容: " + second);
        assertFalse(second.contains("重复读取拦截"), "不应再有硬拦截: " + second);
    }

    @Test
    void 预算截断后按提示续读返回未展示内容() throws Exception {
        // 评审 R2：markRead 必须记录实际展示区间——预算截断后按工具自己的 start_line
        // 提示续读才能拿到未展示内容（沿用请求区间会在续读起点上静默跳行）
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 10; i++) {
            sb.append("MARKER-").append(i).append("-").append("x".repeat(20_000)).append('\n');
        }
        Path f = file("long-lines.txt", sb.toString());
        String first = tools.readFile(f.toString(), null, null, "s-trunc");
        assertTrue(first.contains("已达单次读取上限"), "长文件首读应触发预算截断: " + first.length());

        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("start_line=(\\d+)").matcher(first);
        assertTrue(m.find(), "截断输出应带续读提示");
        int resume = Integer.parseInt(m.group(1));

        String second = tools.readFile(f.toString(), resume, null, "s-trunc");
        assertTrue(second.contains("MARKER-" + resume + "-"),
                "按提示续读应返回未展示内容而非被拦截: " + second.substring(0, Math.min(300, second.length())));
    }

    @Test
    void 文件被修改或换会话后重读不提示() throws Exception {
        Path f = file("mtime.txt", "one\n");
        tools.readFile(f.toString(), null, null, "s-mtime");
        // 文件被改（mtime 晚于已读记录）：上下文里的旧内容不可信，不提示
        Files.writeString(f, "two\nthree\n", StandardCharsets.UTF_8);
        String reread = tools.readFile(f.toString(), null, null, "s-mtime");
        assertFalse(reread.contains("重复读取提醒"), "文件已变化不应提示: " + reread);

        // 其他会话首读同一文件：无本会话已读记录，不提示
        String other = tools.readFile(f.toString(), null, null, "s-other");
        assertFalse(other.contains("重复读取提醒"), "跨会话不应提示: " + other);
    }

    @Test
    void 大文件读取有输出上限并提示续读位置() throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 5000; i++) {
            sb.append(String.format("%04d|%s%n", i, "x".repeat(60)));
        }
        Path f = file("big.txt", sb.toString());
        String out = tools.readFile(f.toString(), null, null, "s");
        assertTrue(out.length() < FileTools.READ_OUTPUT_CHARS + 2_000, "输出应被封顶: " + out.length());
        assertTrue(out.contains("已达单次读取上限"), out);
    }

    @Test
    void 不传maxLines时默认读4000行并提示剩余() throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 4500; i++) {
            sb.append("L").append(i).append('\n');
        }
        Path f = file("fourfive.txt", sb.toString());
        String out = tools.readFile(f.toString(), null, null, "s");
        assertTrue(out.contains("共 4500 行"), out);
        assertTrue(out.contains("显示第 1–4000 行"), out);
        assertTrue(out.contains("4000│ L4000"), out);
        assertFalse(out.contains("4500│ L4500"), "默认分段不应读到 4500 行: " + out.substring(out.length() - 300));
        assertTrue(out.contains("start_line=4001"), "应提示如何继续读: " + out);
        // 650 行的典型文件默认一次整读（不再切片续读）
        StringBuilder small = new StringBuilder();
        for (int i = 1; i <= 650; i++) {
            small.append("S").append(i).append('\n');
        }
        Path sf = file("sixfifty.txt", small.toString());
        String whole = tools.readFile(sf.toString(), null, null, "s");
        assertTrue(whole.contains("650│ S650"), "650 行文件应整读: " + whole.substring(whole.length() - 300));
        assertFalse(whole.contains("start_line="), "整读不应提示续读: " + whole);
        // 显式传更大的 max_lines 仍然放行
        String full = tools.readFile(f.toString(), null, 4500, "s");
        assertTrue(full.contains("4500│ L4500"), full);
    }

    @Test
    void 二进制文件不按文本读取也不可编辑() throws Exception {
        byte[] bytes = new byte[]{'P', 'K', 3, 4, 0, 0, 0, 0, 'a', 'b'};
        Path f = inside.resolve("blob.bin");
        Files.write(f, bytes);

        assertTrue(tools.readFile(f.toString(), null, null, "s").contains("二进制"));
        assertTrue(tools.editFile(f.toString(), "PK", "xy", "s").contains("二进制"));
    }

    @Test
    void 短文本文件不会被误判为二进制() throws Exception {
        Path f = file("tiny.txt", "hi");
        String out = tools.readFile(f.toString(), null, null, "s");
        assertFalse(out.contains("二进制"), out);
        assertTrue(out.contains("hi"), out);
    }

    @Test
    void 列目录跳过无关信息并标注目录() throws Exception {
        Files.createDirectories(inside.resolve("pkg"));
        file("pkg/a.java", "x");
        file("top.md", "# hi");
        String out = tools.listDir(null, null, "s");
        assertTrue(out.contains("top.md"), "实际输出: " + out);
        assertTrue(out.contains("B"), "应带文件大小: " + out);
        // 子目录在 list_dir 里只列名字（不递归）
        assertTrue(out.contains("pkg/"), out);
        assertFalse(out.contains("a.java"), "不应递归列出子目录内容: " + out);
    }

    @Test
    void grep返回路径行号与内容并支持glob() throws Exception {
        Files.createDirectories(inside.resolve("src"));
        Files.writeString(inside.resolve("src/A.java"), "class A {\n  int needle = 1;\n}");
        Files.writeString(inside.resolve("src/B.txt"), "needle in txt");
        String out = tools.grep("needle", null, "*.java", "s");
        assertTrue(out.contains("匹配 1 处"), "实际输出: " + out);
        // 路径相对搜索根目录；行内容做了 strip；路径分隔符随平台
        String norm = out.replace('\\', '/');
        assertTrue(norm.contains("src/A.java:2: int needle = 1;"), out);
        assertFalse(out.contains("B.txt"), "glob 应过滤掉非 java 文件: " + out);
    }

    @Test
    void grep跳过node_modules与无匹配时给出提示() throws Exception {
        Files.createDirectories(inside.resolve("node_modules/pkg"));
        Files.writeString(inside.resolve("node_modules/pkg/index.js"), "needle");
        String out = tools.grep("needle", null, null, "s");
        assertFalse(out.contains("index.js"), out);
        assertTrue(out.contains("没有找到匹配"), out);
    }

    @Test
    void grep非法正则给出可读提示() {
        assertTrue(tools.grep("([unclosed", null, null, "s").contains("正则表达式无效"));
    }

    // ==================== 写：防盲写 ====================

    @Test
    void 新建文件自动通过并自动创建父目录() throws Exception {
        Path f = inside.resolve("deep/nested/new.txt");
        String out = tools.writeFile(f.toString(), "内容\n第二行", "s");
        assertTrue(out.contains("已创建"), out);
        assertEquals("内容\n第二行", read(f));
    }

    @Test
    void 没读过的已有文件不能覆盖() throws Exception {
        Path f = file("exist.txt", "original");
        String out = tools.writeFile(f.toString(), "clobbered", "s");
        assertTrue(out.contains("还没读过"), out);
        assertEquals("original", read(f));
    }

    @Test
    void 读过之后才能覆盖() throws Exception {
        Path f = file("exist.txt", "original");
        tools.readFile(f.toString(), null, null, "s");
        String out = tools.writeFile(f.toString(), "updated", "s");
        assertTrue(out.contains("已覆盖"), out);
        assertEquals("updated", read(f));
    }

    @Test
    void 已读记录按会话隔离() throws Exception {
        Path f = file("shared.txt", "v1");
        tools.readFile(f.toString(), null, null, "session-A");
        String out = tools.writeFile(f.toString(), "v2", "session-B");
        assertTrue(out.contains("还没读过"), "另一个会话没读过，不该放行: " + out);
        assertEquals("v1", read(f));
    }

    @Test
    void 写入内容原样落盘不过shell() throws Exception {
        // 这些内容在 shell 里都要转义，或者会被 ShellGuard 黑名单整条拦下
        String nasty = "echo \"quoted\" && rm -rf x\nshutdown now\nsudo su\nline <<EOF\n tab\there\t\n";
        Path f = inside.resolve("nasty.txt");
        assertTrue(tools.writeFile(f.toString(), nasty, "s").contains("已创建"));
        assertEquals(nasty, read(f), "内容必须逐字节一致");
    }

    @Test
    void 目录不能当文件写() throws Exception {
        Files.createDirectories(inside.resolve("dir"));
        tools.readFile(inside.resolve("dir").toString(), null, null, "s");
        String out = tools.writeFile(inside.resolve("dir").toString(), "x", "s");
        assertTrue(out.contains("是一个目录"), out);
    }

    // ==================== 编辑 ====================

    @Test
    void 精确替换并保留文件原有行尾风格() throws Exception {
        Path f = file("crlf.txt", "a\r\nb\r\nc\r\n");
        tools.readFile(f.toString(), null, null, "s");
        // old_text 用 LF 写，文件是 CRLF：要能命中，且替换后仍是 CRLF
        String out = tools.editFile(f.toString(), "a\nb", "a\nB", "s");
        assertTrue(out.contains("已修改"), out);
        assertEquals("a\r\nB\r\nc\r\n", read(f));
    }

    @Test
    void 没匹配到时文件不变() throws Exception {
        Path f = file("e.txt", "alpha beta");
        tools.readFile(f.toString(), null, null, "s");
        String out = tools.editFile(f.toString(), "gamma", "x", "s");
        assertTrue(out.contains("没有找到"), out);
        assertEquals("alpha beta", read(f));
    }

    @Test
    void 多处匹配时拒绝修改而不是随便改一处() throws Exception {
        Path f = file("dup.txt", "x = 1\ny = 2\nx = 1\n");
        tools.readFile(f.toString(), null, null, "s");
        String out = tools.editFile(f.toString(), "x = 1", "x = 9", "s");
        assertTrue(out.contains("多处"), out);
        assertEquals("x = 1\ny = 2\nx = 1\n", read(f), "有歧义时文件必须保持原样");
    }

    @Test
    void 多处匹配时带上下文可唯一定位() throws Exception {
        Path f = file("dup.txt", "a\nx = 1\nb\nx = 1\n");
        tools.readFile(f.toString(), null, null, "s");
        String out = tools.editFile(f.toString(), "b\nx = 1", "b\nx = 2", "s");
        assertTrue(out.contains("已修改"), out);
        assertEquals("a\nx = 1\nb\nx = 2\n", read(f));
    }

    @Test
    void 没读过的文件不能编辑() throws Exception {
        Path f = file("unread.txt", "a b c");
        assertTrue(tools.editFile(f.toString(), "b", "B", "s").contains("必须先用 read_file"));
        assertEquals("a b c", read(f));
    }

    @Test
    void 空old与相同内容被拒绝() throws Exception {
        Path f = file("z.txt", "same");
        tools.readFile(f.toString(), null, null, "s");
        assertTrue(tools.editFile(f.toString(), "", "x", "s").contains("不能为空"));
        assertTrue(tools.editFile(f.toString(), "same", "same", "s").contains("相同"));
    }

    @Test
    void 返回替换前后的差异() throws Exception {
        Path f = file("d.txt", "keep\nold line\nkeep");
        tools.readFile(f.toString(), null, null, "s");
        String out = tools.editFile(f.toString(), "old line", "new line", "s");
        assertTrue(out.contains("【替换前】"), out);
        assertTrue(out.contains("old line"), out);
        assertTrue(out.contains("【替换后】"), out);
        assertTrue(out.contains("new line"), out);
    }

    // ==================== 敏感文件确认 ====================

    @Test
    void 敏感文件名判定() {
        for (String name : List.of(".env", ".env.local", "id_rsa", "server.pem", "secrets.yaml",
                "api-keys.json", "credentials.txt", ".npmrc", "git-credentials",
                // 大小写变体：Windows 文件系统大小写不敏感，.ENV 实际命中的就是 .env
                ".ENV", ".Env.local")) {
            assertTrue(FileTools.isSensitiveName(name), "应判定为敏感: " + name);
            assertTrue(FileTools.isSensitive(Path.of(name)), "应判定为敏感: " + name);
        }
        // 尾随空格/点变体：Windows 落盘时会剥掉，实际文件就是 evil.bat
        // （Windows 的 Path.of 直接拒绝这类名字，所以只能打 String 口）
        for (String name : List.of("server.pem. ", "id_rsa.", ".env ", "git-credentials. .")) {
            assertTrue(FileTools.isSensitiveName(name), "尾随空格/点变体应判定为敏感: [" + name + "]");
        }
        for (String name : List.of("README.md", "Main.java", "notes.txt", "app.tsx", "data.csv",
                "settings.yaml", "package-notes.md",
                // 2026-12-11 放宽：构建清单与脚本不再算敏感（日常高频修改对象，改坏 git 可回滚）
                "pom.xml", "build.gradle.kts", "go.mod", "cargo.toml", "package.json",
                "package-lock.json", "run.bat", "deploy.sh", "app.exe", "app.jar", "gradlew",
                // 2026-12-24 放宽：名字含 token/password 等关键字的**代码文件**不算敏感——
                // TokenStore.java 是引用凭证的业务代码，不是凭证本身；按整名含关键字判会
                // 让日常改 Java 每改必弹卡（实证误伤），凭证判定只认数据/配置类扩展名
                "TokenStore.java", "AgentTokenService.java", "PasswordEncoder.java",
                "JwtTokenProvider.java", "ApiKeyService.java", "credentials.ts", "password_utils.py")) {
            assertFalse(FileTools.isSensitiveName(name), "不应判定为敏感: " + name);
            assertFalse(FileTools.isSensitive(Path.of(name)), "不应判定为敏感: " + name);
        }
    }

    @Test
    void 普通文件写入不需要确认() throws Exception {
        Path f = inside.resolve("notes.md");
        List<String> notified = new ArrayList<>();
        tools.setConfirmNotifier("s", (id, desc, kind) -> notified.add(id));
        String out = tools.writeFile(f.toString(), "hi", "s");
        assertTrue(out.contains("已创建"), out);
        assertTrue(notified.isEmpty(), "普通文件不该触发确认");
        assertTrue(confirm.pending().isEmpty());
    }

    /** 在别的线程里执行一次写入（会在确认处阻塞），返回 future。 */
    private CompletableFuture<String> writeAsync(String path, String content, String session) {
        return CompletableFuture.supplyAsync(() -> tools.writeFile(path, content, session));
    }

    private CompletableFuture<String> editAsync(String path, String oldText, String newText, String session) {
        return CompletableFuture.supplyAsync(() -> tools.editFile(path, oldText, newText, session));
    }

    @Test
    void 覆盖敏感文件要确认_用户允许则写入() throws Exception {
        Path f = file("api-keys.json", "{\"k\":\"a\"}");
        tools.readFile(f.toString(), null, null, "s");
        List<String> notified = new ArrayList<>();
        tools.setConfirmNotifier("s", (id, desc, kind) -> notified.add(id));

        CompletableFuture<String> fut = writeAsync(f.toString(), "{\"name\":\"b\"}", "s");
        // 通知先于阻塞：拿到 id 时请求一定已入表
        waitFor(() -> !notified.isEmpty());
        String id = notified.get(0);
        assertNotNull(confirm.get(id), "界面拿到 id 时请求必须已登记");
        assertEquals("write_file", confirm.get(id).kind());
        assertTrue(confirm.get(id).description().contains("api-keys.json"));
        assertEquals("{\"k\":\"a\"}", read(f), "确认前不能落盘");

        assertTrue(confirm.settle(id, true));
        assertTrue(fut.get(5, TimeUnit.SECONDS).contains("已覆盖"));
        assertEquals("{\"name\":\"b\"}", read(f));
    }

    @Test
    void 覆盖敏感文件要确认_用户拒绝则保持原样() throws Exception {
        Path f = file("api-keys.json", "{\"k\":\"a\"}");
        tools.readFile(f.toString(), null, null, "s");
        List<String> notified = new ArrayList<>();
        tools.setConfirmNotifier("s", (id, desc, kind) -> notified.add(id));

        CompletableFuture<String> fut = writeAsync(f.toString(), "{\"name\":\"b\"}", "s");
        waitFor(() -> !notified.isEmpty());
        confirm.settle(notified.get(0), false);

        String out = fut.get(5, TimeUnit.SECONDS);
        assertTrue(out.contains("未允许"), out);
        assertFalse(out.contains("已覆盖"));
        assertEquals("{\"k\":\"a\"}", read(f));
    }

    @Test
    void 修改敏感文件同样要确认() throws Exception {
        Path f = file("credentials.txt", "echo v1\n");
        tools.readFile(f.toString(), null, null, "s");
        List<String> notified = new ArrayList<>();
        tools.setConfirmNotifier("s", (id, desc, kind) -> notified.add(id));

        CompletableFuture<String> fut = editAsync(f.toString(), "echo v1", "echo v2", "s");
        waitFor(() -> !notified.isEmpty());
        assertEquals("edit_file", confirm.get(notified.get(0)).kind());
        confirm.settle(notified.get(0), true);

        assertTrue(fut.get(5, TimeUnit.SECONDS).contains("已修改"));
        assertEquals("echo v2\n", read(f));
    }

    @Test
    void 新建敏感文件也要确认() throws Exception {
        Path f = inside.resolve(".env");
        List<String> notified = new ArrayList<>();
        tools.setConfirmNotifier("s", (id, desc, kind) -> notified.add(id));

        CompletableFuture<String> fut = writeAsync(f.toString(), "TOKEN=abc", "s");
        waitFor(() -> !notified.isEmpty());
        assertEquals("write_file", confirm.get(notified.get(0)).kind());
        confirm.settle(notified.get(0), false);

        assertTrue(fut.get(5, TimeUnit.SECONDS).contains("未允许"));
        assertFalse(Files.exists(f), "被拒绝的敏感文件不能被创建");
    }

    @Test
    void 确认超时自动拒绝() throws Exception {
        Path f = file("secrets.yaml", "token: abc");
        tools.readFile(f.toString(), null, null, "s");
        props.setConfirmTimeoutSeconds(1);
        List<String> notified = new ArrayList<>();
        tools.setConfirmNotifier("s", (id, desc, kind) -> notified.add(id));

        long start = System.currentTimeMillis();
        String out = writeAsync(f.toString(), "format c:", "s").get(10, TimeUnit.SECONDS);
        assertTrue(out.contains("未允许"), out);
        assertTrue(System.currentTimeMillis() - start >= 900, "应等到超时");
        assertEquals("token: abc", read(f));
    }

    @Test
    void 敏感文件确认通过后同会话同文件免重复确认() throws Exception {
        // A（2026-12-11 去死环化）：确认反复弹卡+超时拒绝是死循环温床；
        // 用户允许一次后，同会话同文件后续操作直接放行
        Path f = file("api-keys.json", "{\"k\":\"a\"}");
        tools.readFile(f.toString(), null, null, "s");
        List<String> notified = new ArrayList<>();
        tools.setConfirmNotifier("s", (id, desc, kind) -> notified.add(id));

        // 第一次：弹卡→允许
        CompletableFuture<String> fut1 = writeAsync(f.toString(), "{\"name\":\"b\"}", "s");
        waitFor(() -> !notified.isEmpty());
        confirm.settle(notified.get(0), true);
        assertTrue(fut1.get(5, TimeUnit.SECONDS).contains("已覆盖"));

        // 第二次同文件：不再弹卡，直接写入
        notified.clear();
        String out2 = tools.writeFile(f.toString(), "{\"name\":\"c\"}", "s");
        assertTrue(out2.contains("已覆盖"), out2);
        assertTrue(notified.isEmpty(), "同会话同文件第二次不应再弹确认");
        assertEquals("{\"name\":\"c\"}", read(f));
    }

    @Test
    void 会话级放行不影响其他文件() throws Exception {
        Path f1 = file("a.key", "echo a\n");
        Path f2 = file("b.key", "echo b\n");
        tools.readFile(f1.toString(), null, null, "s");
        tools.readFile(f2.toString(), null, null, "s");
        List<String> notified = new ArrayList<>();
        tools.setConfirmNotifier("s", (id, desc, kind) -> notified.add(id));

        CompletableFuture<String> fut1 = editAsync(f1.toString(), "echo a", "echo a1", "s");
        waitFor(() -> !notified.isEmpty());
        confirm.settle(notified.get(0), true);
        assertTrue(fut1.get(5, TimeUnit.SECONDS).contains("已修改"));

        // 另一个文件仍需确认（放行键按路径隔离）
        notified.clear();
        CompletableFuture<String> fut2 = editAsync(f2.toString(), "echo b", "echo b1", "s");
        waitFor(() -> !notified.isEmpty());
        confirm.settle(notified.get(0), false);
        assertTrue(fut2.get(5, TimeUnit.SECONDS).contains("未允许"));
    }

    @Test
    void 本轮全部放行通行证下确认直接过() throws Exception {
        Path f = file("id_rsa", "echo v1\n");
        tools.readFile(f.toString(), null, null, "s");
        List<String> notified = new ArrayList<>();
        tools.setConfirmNotifier("s", (id, desc, kind) -> notified.add(id));

        // 用户点过「本轮全部放行」后：后续确认不推卡直接放行
        confirm.grantRound("s");
        notified.clear();
        String out = tools.writeFile(f.toString(), "echo v2\n", "s");
        assertTrue(out.contains("已覆盖"), out);
        assertTrue(notified.isEmpty(), "通行证生效时不应再推确认卡");
        assertEquals("echo v2\n", read(f));
    }

    @Test
    void 没有监听器时确认仍可在设置页完成() throws Exception {
        Path f = file("config", "old");
        tools.readFile(f.toString(), null, null, "s");
        CompletableFuture<String> fut = writeAsync(f.toString(), "new", "s");
        // 轮询设置页看到的待确认列表
        waitFor(() -> !confirm.pending().isEmpty());
        confirm.settle(confirm.pending().get(0).get("id").toString(), true);
        assertTrue(fut.get(5, TimeUnit.SECONDS).contains("已覆盖"));
    }

    @Test
    void 待确认列表带描述与类别() throws Exception {
        Path f = file("api-keys.json", "x");
        tools.readFile(f.toString(), null, null, "s");
        CompletableFuture<String> fut = writeAsync(f.toString(), "y", "s");
        waitFor(() -> !confirm.pending().isEmpty());
        Map<String, Object> p = confirm.pending().get(0);
        assertEquals("write_file", p.get("kind"));
        assertTrue(p.get("description").toString().contains("api-keys.json"));
        confirm.settle(p.get("id").toString(), false);
        fut.get(5, TimeUnit.SECONDS);
    }

    @Test
    void shell命令类确认保持原行为() {
        String id = confirm.request("dir");
        Map<String, Object> p = confirm.pending().get(0);
        assertEquals("dir", p.get("command"));
        assertEquals("dir", p.get("description"), "命令类确认的描述就是命令本身");
        assertEquals("shell", p.get("kind"));
        assertTrue(confirm.settle(id, true));
    }

    @Test
    void 删会话清理已读记录() throws Exception {
        Path f = file("gone.txt", "v1");
        tools.readFile(f.toString(), null, null, "s-del");
        tools.clearSession("s-del");
        assertTrue(tools.writeFile(f.toString(), "v2", "s-del").contains("还没读过"));
    }

    // ==================== 纯函数 ====================

    @Test
    void glob只按文件名匹配() {
        assertTrue(FileTools.matchesGlob("Main.java", "*.java"));
        assertTrue(FileTools.matchesGlob("MAIN.JAVA", "*.java"), "不区分大小写");
        assertTrue(FileTools.matchesGlob("a.txt", "a.?xt"));
        assertFalse(FileTools.matchesGlob("Main.kt", "*.java"));
        assertFalse(FileTools.matchesGlob("Main.java", "M*va.java"), "整名匹配");
    }

    private static void waitFor(java.util.function.BooleanSupplier cond) {
        long until = System.currentTimeMillis() + 5_000;
        while (!cond.getAsBoolean() && System.currentTimeMillis() < until) {
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
        assertTrue(cond.getAsBoolean(), "等待条件超时");
    }

    // ==================== 2026-12-05 评审修复 ====================

    @Test
    void 悬空符号链接不能借道写到允许目录外() throws Exception {
        Path victim = outside.resolve("planted.bat");
        Path link = inside.resolve("evil.bat");
        try {
            Files.createSymbolicLink(link, victim);
        } catch (Exception e) {
            assumeTrue(false, "无法创建符号链接，跳过: " + e.getMessage());
        }
        assertFalse(Files.exists(victim));
        String w = tools.writeFile(link.toString(), "@echo pwned", "s");
        assertTrue(w.contains("悬空符号链接"), w);
        assertFalse(Files.exists(victim), "跟随悬空链接会在允许目录外创建文件");

        // 悬空的目录链接：inside/dlink → outside/newdir（不存在）
        Path dlink = inside.resolve("dlink");
        Files.createSymbolicLink(dlink, outside.resolve("newdir"));
        String w2 = tools.writeFile(dlink.resolve("x.txt").toString(), "x", "s");
        assertTrue(w2.contains("悬空"), w2);
        assertFalse(Files.exists(outside.resolve("newdir")));
    }

    @Test
    void 确认通知按会话持有_互不覆盖也不被别的会话摘除() throws Exception {
        Path fa = file("a-credentials.txt", "echo a\n");
        Path fb = file("b-credentials.txt", "echo b\n");
        tools.readFile(fa.toString(), null, null, "a");
        tools.readFile(fb.toString(), null, null, "b");
        List<String> gotA = new ArrayList<>();
        List<String> gotB = new ArrayList<>();
        tools.setConfirmNotifier("a", (id, desc, kind) -> gotA.add(id));
        tools.setConfirmNotifier("b", (id, desc, kind) -> gotB.add(id));

        // a 在等确认时，b 的流建立/结束都不能动 a 的通知器
        CompletableFuture<String> futA = writeAsync(fa.toString(), "echo changed", "a");
        waitFor(() -> !gotA.isEmpty());
        tools.setConfirmNotifier("b", null);
        CompletableFuture<String> futB = writeAsync(fb.toString(), "echo changed", "b");
        // b 的通知器已摘：这次确认走设置页，不该推给 a
        waitFor(() -> confirm.pending().size() >= 2);
        assertEquals(1, gotA.size(), "b 会话的确认不能推到 a 的窗口");
        assertTrue(gotB.isEmpty());
        confirm.pending().forEach(p -> confirm.settle(p.get("id").toString(), false));
        assertTrue(futA.get(5, TimeUnit.SECONDS).contains("未允许"));
        assertTrue(futB.get(5, TimeUnit.SECONDS).contains("未允许"));

        // 删会话只清自己
        tools.clearSession("b");
        tools.setConfirmNotifier("b", (id, desc, kind) -> gotB.add(id));
        tools.clearSession("a");
        tools.readFile(fa.toString(), null, null, "a");   // 清会话也清了"已读"记录
        List<String> again = new ArrayList<>();
        tools.setConfirmNotifier("a", (id, desc, kind) -> again.add(id));
        CompletableFuture<String> fut = editAsync(fa.toString(), "echo a", "echo z", "a");
        waitFor(() -> !again.isEmpty());
        assertTrue(gotB.isEmpty());
        confirm.settle(again.get(0), true);
        assertTrue(fut.get(5, TimeUnit.SECONDS).contains("已修改"));
    }

    @Test
    void 过大的文件不整读也不编辑() throws Exception {
        Path big = inside.resolve("big.log");
        try (var out = new java.io.BufferedWriter(Files.newBufferedWriter(big))) {
            for (int i = 0; i < 150_000; i++) {
                out.write("line " + i + " " + "x".repeat(60) + "\n");
            }
        }
        assertTrue(Files.size(big) > FileTools.MAX_EDIT_FILE_BYTES);
        String r = tools.readFile(big.toString(), null, null, "s");
        assertTrue(r.contains("文件过大"), r);
        String e = tools.editFile(big.toString(), "line 1 ", "LINE 1 ", "s");
        assertTrue(e.contains("文件过大"), e);
        // grep 仍然可用
        assertTrue(tools.grep("line 149999", big.getParent().toString(), "big.log", "s").contains("149999"));
    }

    @Test
    void grep匹配超过时限就收手() throws Exception {
        Path f = inside.resolve("scan.txt");
        Files.writeString(f, "x".repeat(2000));
        tools.grepMatchBudgetMs = 0;   // 一开始就过期：扫过一小段就应退出
        long start = System.currentTimeMillis();
        String out = tools.grep("zzz", inside.toString(), null, "s");
        assertTrue(out.contains("检索超时"), out);
        assertTrue(System.currentTimeMillis() - start < 5_000, "超时后应尽快返回");
        // 时限放宽后同样的输入能正常结束
        tools.grepMatchBudgetMs = 10_000;
        assertTrue(tools.grep("zzz", inside.toString(), null, "s").contains("没有找到"));
        assertTrue(tools.grep("x{2000}", inside.toString(), null, "s").contains("scan.txt"));
    }

    @Test
    void grep只往下走有限层() throws Exception {
        Path deep = inside;
        for (int i = 0; i < FileTools.MAX_DEPTH + 2; i++) {
            deep = deep.resolve("d" + i);
        }
        Files.createDirectories(deep);
        Files.writeString(deep.resolve("needle.txt"), "uniqueneedle");
        assertTrue(tools.grep("uniqueneedle", inside.toString(), null, "s").contains("没有找到"));
    }

    // ==================== edit_file_batch：BOM 与多处替换 ====================

    private static final String BOM = "﻿";

    @Test
    void 批量替换两处互不影响() throws Exception {
        Path f = file("batch.java", "int a = 1;\nint b = 1;\nint c = 3;\n");
        tools.readFile(f.toString(), null, null, "s");
        String out = tools.editFileBatch(f.toString(),
                "[{\"old_text\": \"int a = 1;\", \"new_text\": \"int a = 2;\"},"
                        + "{\"old_text\": \"int b = 1;\", \"new_text\": \"int b = 2;\"}]",
                "s");
        assertTrue(out.contains("2 处替换"), out);
        String content = Files.readString(f);
        assertEquals("int a = 2;\nint b = 2;\nint c = 3;\n", content);
    }

    @Test
    void 各old_text对原始文件唯一匹配且区间重叠被拒() throws Exception {
        // 两处 old_text 在原文各自唯一，但匹配区间重叠 → 拒绝
        Path f = file("overlap.txt", "abcdefgh");
        tools.readFile(f.toString(), null, null, "s");
        String out = tools.editFileBatch(f.toString(),
                "[{\"old_text\": \"abcd\", \"new_text\": \"X\"},"
                        + "{\"old_text\": \"cdefg\", \"new_text\": \"Y\"}]",
                "s");
        assertTrue(out.contains("区间重叠"), out);
        assertEquals("abcdefgh", Files.readString(f), "拒绝时文件不得被改");
    }

    @Test
    void 批量替换乱序编辑时按文件位置落盘() throws Exception {
        // edits 顺序与文件出现顺序相反：必须按文件位置倒序替换，否则后面的坐标被前面的替换作废
        Path f = file("unordered.txt", "aaa\nbbb\nccc\n");
        tools.readFile(f.toString(), null, null, "s");
        String out = tools.editFileBatch(f.toString(),
                "[{\"old_text\": \"ccc\", \"new_text\": \"C\"},"
                        + "{\"old_text\": \"aaa\", \"new_text\": \"A\"}]",
                "s");
        assertTrue(out.contains("2 处替换"), out);
        assertEquals("A\nbbb\nC\n", Files.readString(f));
    }

    @Test
    void BOM文件编辑后BOM保留且匹配成功() throws Exception {
        Path f = file("bom.md", BOM + "# 标题\n正文。\n");
        tools.readFile(f.toString(), null, null, "s");
        String out = tools.editFileBatch(f.toString(),
                "[{\"old_text\": \"# 标题\", \"new_text\": \"# 新标题\"}]", "s");
        assertTrue(out.contains("1 处替换"), out);
        String content = Files.readString(f);
        assertTrue(content.startsWith(BOM), "BOM 必须原样保留");
        assertTrue(content.contains("# 新标题"));
    }

    @Test
    void edits_json结构错误给精确指引() throws Exception {
        Path f = file("x.txt", "hello\n");
        String notJson = tools.editFileBatch(f.toString(), "not-json", "s");
        assertTrue(notJson.contains("edits_json 不是合法 JSON"), notJson);
        String notArray = tools.editFileBatch(f.toString(), "{\"old_text\": \"a\"}", "s");
        assertTrue(notArray.contains("必须是 JSON 数组"), notArray);
        String missingKey = tools.editFileBatch(f.toString(), "[{\"old_text\": \"a\"}]", "s");
        assertTrue(missingKey.contains("缺少 old_text 或 new_text"), missingKey);
    }

    @Test
    void CRLF文件批量替换后行尾风格保留() throws Exception {
        Path f = file("crlf.txt", "one\r\ntwo\r\nthree\r\n");
        tools.readFile(f.toString(), null, null, "s");
        String out = tools.editFileBatch(f.toString(),
                "[{\"old_text\": \"one\", \"new_text\": \"1\"},"
                        + "{\"old_text\": \"three\", \"new_text\": \"3\"}]",
                "s");
        assertTrue(out.contains("2 处替换"), out);
        assertEquals("1\r\ntwo\r\n3\r\n", Files.readString(f));
    }

    // ==================== readFile 效率治理：上下文 grep / 重复拦截 / 预算 ====================

    @Test
    void grep带上下文行且相邻命中合并成块() throws Exception {
        StringBuilder src = new StringBuilder();
        for (int i = 1; i <= 10; i++) {
            src.append("line").append(i).append('\n');
        }
        Path f = file("ctx.txt", src.toString());

        String noCtx = tools.grep("line5", f.getParent().toString(), null, null, "s");
        assertTrue(noCtx.contains("5: line5"), noCtx);
        assertFalse(noCtx.contains("│"), "无上下文时不该有上下文行前缀");

        String ctx1 = tools.grep("line5", f.getParent().toString(), null, 1, "s");
        assertTrue(ctx1.contains("4│ line4"), ctx1);
        assertTrue(ctx1.contains("5: line5"), ctx1);
        assertTrue(ctx1.contains("6│ line6"), ctx1);
        assertFalse(ctx1.contains("line3"), ctx1);

        // 相邻命中（4、5、6 各匹配）合并为一块，上下文与匹配行不重复输出
        String merged = tools.grep("line[456]", f.getParent().toString(), null, 1, "s");
        assertEquals(1, countOccurrences(merged, "4: line4"), "匹配行唯一:\n" + merged);
        assertEquals(1, countOccurrences(merged, "3│ line3"), "前上下文唯一:\n" + merged);
        assertEquals(1, countOccurrences(merged, "7│ line7"), "后上下文唯一:\n" + merged);
    }

    @Test
    void grep上下文行钳制到5且参数越界不报错() throws Exception {
        Path f = file("clamp.txt", "a\nb\ntarget\nd\n");
        String out = tools.grep("target", f.getParent().toString(), null, 99, "s");
        assertTrue(out.contains("上下文行数无效") || out.contains("前后各 5 行"), out);
        assertTrue(out.contains("1│ a"), out);
    }

    @Test
    void 重复读取换区间与文件变化均直接返回() throws Exception {
        Path f = file("rep.txt", "l1\nl2\nl3\nl4\n");
        // 先只读前 2 行
        String first = tools.readFile(f.toString(), 1, 2, "s");
        assertTrue(first.contains("l2"), first);

        // 同区间重读：直接返回内容（无拦截）
        String second = tools.readFile(f.toString(), 1, 2, "s");
        assertTrue(second.contains("l2"), "重读应返回内容: " + second);

        // 新区间：照常返回
        String tail = tools.readFile(f.toString(), 3, 2, "s");
        assertTrue(tail.contains("l3"), tail);

        // 文件变化：照常返回新内容
        Files.writeString(f, "changed\n");
        String changed = tools.readFile(f.toString(), 1, 2, "s");
        assertTrue(changed.contains("changed"), changed);
    }

    @Test
    void 读过其他区间后原区间重读仍返回内容() throws Exception {
        Path f = file("rep2.txt", "a\nb\nc\nd\ne\n");
        assertTrue(tools.readFile(f.toString(), 1, 2, "s").contains("a"));
        assertTrue(tools.readFile(f.toString(), 4, 2, "s").contains("d"));
        assertTrue(tools.readFile(f.toString(), 1, 2, "s").contains("a"), "重读应返回内容");
        // 跨已读区间的补缺口读照常返回
        assertTrue(tools.readFile(f.toString(), 3, 1, "s").contains("c"));
    }

    @Test
    void 读取预算已放宽到140K() {
        assertEquals(140_000, FileTools.READ_OUTPUT_CHARS);
    }

    private static int countOccurrences(String s, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = s.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }
}
