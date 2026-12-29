package top.dddpeter.himate.tools;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;

/**
 * 提交前的文件类型门禁（PLAN-GIT-BINARY-POLICY）：按资产性质分类，不按「含不含 NUL」一刀切。
 *
 * <p><b>为什么不再一刀切</b>：旧口径是「前 8KB 出现 NUL 就拒」，PNG / ICO / PDF / DOCX / WOFF2
 * 一律命中（本机实测 10KB 的 favicon-192.png 头部就有 35 个 NUL），项目自己的内嵌字体与图标
 * 因此提不上去。但数据资产与可执行物的风险性质完全不同：
 * <ul>
 *   <li><b>数据资产</b>（图片/文档/字体）：进历史只影响仓库体积，且随时可回退，属正常业务内容；</li>
 *   <li><b>可执行物/中间产物</b>（exe/so/class/jar）：是供应链风险面，本就不该由 agent 自主提交；</li>
 *   <li><b>未知类型</b>：回退 NUL 嗅探，命中仍按可执行物对待。</li>
 * </ul>
 *
 * <p><b>唯一判定源</b>：{@code GitTools}（Agent 工具，通道 A/B）与 {@code GitPanelService}
 * （Git 面板）都调 {@link #review(Path)}。历史上三处各写一份嗅探实现，{@code gitStage}
 * 因此漏掉整项检查、制造出「能 add 不能 commit」的卡死暂存区——单点判定是防漂移的手段。
 */
public final class BinaryGuard {

    /** 数据资产类大小上限：图片/文档/字体这类内容 10MB 够用，超了多半是误放产物。 */
    public static final long MAX_DATA_ASSET_BYTES = 10L * 1024 * 1024;
    /** 未知类型大小上限：维持原 5MB 口径，不因本次放宽而抬高未知面。 */
    public static final long MAX_OTHER_BYTES = 5L * 1024 * 1024;
    /** 二进制嗅探字节数：前 8KB 内出现 NUL 即判二进制（与 git 自身口径一致）。 */
    private static final int SNIFF_BYTES = 8192;

    /**
     * 数据资产：正常业务内容，按 {@link #MAX_DATA_ASSET_BYTES} 判上限后放行。
     *
     * <p>含 svg 是因为它虽是文本，但属设计资源、与图片同待遇；含字体是因为前端内嵌字体
     * （IBM Plex Sans / JetBrains Mono 共 77KB WOFF2）是本项目的硬需求。
     */
    private static final Set<String> DATA_ASSET_EXTENSIONS = Set.of(
            // 位图 / 矢量图
            "png", "jpg", "jpeg", "gif", "webp", "bmp", "ico", "svg", "tif", "tiff", "avif",
            // 办公文档（本项目的 PPT/文档产物）
            "pdf", "docx", "xlsx", "pptx", "doc", "odt", "ods", "odp",
            // 字体
            "ttf", "otf", "woff", "woff2");

    /**
     * 可执行物/中间产物：不受大小阈值约束，一律硬拒。
     *
     * <p>{@code bin} 在列（保持旧行为：{@code blob.bin} 这类测试样本继续被拒）；
     * {@code wasm} 与 {@code jar} 同属可分发的可执行载荷。
     */
    private static final Set<String> OPAQUE_EXTENSIONS = Set.of(
            // 本机可执行
            "exe", "dll", "so", "dylib", "msi", "msix", "dmg", "app",
            // 字节码 / 打包产物
            "class", "jar", "war", "ear", "wasm", "pyc",
            // 链接产物 / 内核模块
            "o", "obj", "ko", "lib", "a", "pdb",
            // 无扩展名工具的通用二进制后缀
            "bin");

    private BinaryGuard() {
    }

    /** 文件类型分档。 */
    public enum Kind {
        /** 纯文本：放行。 */
        TEXT,
        /** 数据资产：按 10MB 上限判。 */
        DATA_ASSET,
        /** 可执行物/中间产物：硬拒。 */
        OPAQUE
    }

    /**
     * 提交前体检：{@code null} 表示放行，否则返回可直接回给用户/模型的中文拒绝原因（带出路）。
     *
     * <p>判定顺序是「扩展名优先，未知才嗅探」：扩展名是显式声明，比字节特征更可靠——
     * 一个 {@code .png} 也可能因为容器格式的不同而前 8KB 恰好没有 NUL，靠嗅探会漏；反过来
     * 文本文件里出现 NUL（少见但可能）也不该推翻它自己的 {@code .java} 后缀。
     */
    public static String review(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            // 目录/符号链接/已被 git rm 的路径：无法判定就不拦。删除不增加仓库体积。
            return null;
        }
        Kind kind = classify(file);
        long size = sizeOf(file);
        String name = fileNameOf(file);
        if (kind == Kind.OPAQUE) {
            return "拒绝提交：" + name + " 是可执行物/二进制（扩展名 "
                    + extensionOf(name) + "），不允许由 agent 自主提交——"
                    + "这是供应链风险面，需要提交请用户手工 git add/commit。";
        }
        if (kind == Kind.DATA_ASSET && size > MAX_DATA_ASSET_BYTES) {
            return "拒绝提交：" + name + " 有 " + toMb(size) + "MB，超过数据资产类 "
                    + toMb(MAX_DATA_ASSET_BYTES) + "MB 上限。出路："
                    + "（1）确认该文件是否该进版本库，必要时改用外部存储；"
                    + "（2）确实需要则请用户手工 git add/commit（大文件进历史难以清除）。";
        }
        if (kind == Kind.TEXT && size > MAX_OTHER_BYTES) {
            return "拒绝提交：" + name + " 有 " + toMb(size) + "MB，超过 "
                    + toMb(MAX_OTHER_BYTES) + "MB 上限。出路："
                    + "（1）用 gitStage 剔除该路径后只提交其余文件；"
                    + "（2）确实需要则请用户手工 git add/commit（大文件进历史难以清除）。";
        }
        return null;
    }

    /** 按扩展名分档；未知扩展名回退 NUL 嗅探（命中按可执行物对待）。 */
    static Kind classify(Path file) {
        String ext = extensionOf(fileNameOf(file));
        if (DATA_ASSET_EXTENSIONS.contains(ext)) {
            return Kind.DATA_ASSET;
        }
        if (OPAQUE_EXTENSIONS.contains(ext)) {
            return Kind.OPAQUE;
        }
        return looksBinary(file) ? Kind.OPAQUE : Kind.TEXT;
    }

    /** 前 {@link #SNIFF_BYTES} 字节内是否出现 NUL。读失败时降级为「不是二进制」，不炸调用方。 */
    static boolean looksBinary(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            byte[] head = in.readNBytes(SNIFF_BYTES);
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

    /** 取小写扩展名；无扩展名或点号在首位（.gitignore）返回空串。 */
    private static String extensionOf(String name) {
        int dot = name.lastIndexOf('.');
        if (dot <= 0 || dot == name.length() - 1) {
            return "";
        }
        return name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String fileNameOf(Path file) {
        Path name = file.getFileName();
        return name == null ? file.toString() : name.toString();
    }

    private static long sizeOf(Path file) {
        try {
            return Files.size(file);
        } catch (IOException e) {
            return 0L;
        }
    }

    private static long toMb(long bytes) {
        return Math.max(1L, bytes / 1024 / 1024);
    }
}
