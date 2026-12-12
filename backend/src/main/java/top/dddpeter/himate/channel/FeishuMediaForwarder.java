package top.dddpeter.himate.channel;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.tools.FileStorageService;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 飞书媒体直传（2026-12-12）：回复文本里的 {@code /files/...} 本地链接对飞书侧不可达
 * （本机地址，HiMateService 收尾拼的媒体链接、模型自写的产物链接同病），改为
 * 「扫描引用 → 上传飞书 → 以图片/文件消息通道送达」，正文链接替换为占位注记。
 *
 * <p>两段式 API 供同步/流式两条出站路径共用：
 * <ul>
 *   <li>{@link #strip(String)} 快操作（无网络）：扫描引用、解析本地文件、按类型分类，
 *       可送达的替换为注记并收集成待发送清单；解析不了/不存在的保留原文</li>
 *   <li>{@link #sendRefs(List, String, String)} 网络层：逐个上传发送；单条失败补发文字回执</li>
 * </ul>
 * 线程纪律：流式路径在 onFinal 里只调 strip（文件 stat 级开销）后立即委托封卡，
 * sendRefs 丢后台线程——上传的网络往返不占 token 回调线程（StreamCardObserver 契约）。
 */
@Component
public class FeishuMediaForwarder {

    private static final Logger log = LoggerFactory.getLogger(FeishuMediaForwarder.class);

    /** 可直传图片扩展（飞书 im/v1/images 支持的位图家族；svg/pdf 等走文件通道）。 */
    static final Set<String> IMAGE_EXTS = Set.of("png", "jpg", "jpeg", "gif", "bmp", "webp");
    /** 音频扩展（file_type 一律按官方枚举 opus 上传，非 opus 编码为 best-effort，失败降级）。 */
    static final Set<String> AUDIO_EXTS = Set.of("opus", "mp3", "wav", "m4a", "aac", "flac", "ogg");
    /** 视频扩展（file_type=mp4）。 */
    static final Set<String> VIDEO_EXTS = Set.of("mp4", "mov", "m4v", "avi", "mkv", "webm");
    /** 办公文档扩展 → 飞书 file_type 映射（官方枚举 pdf/doc/xls/ppt）。 */
    static final Set<String> DOC_EXTS = Set.of("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx");

    /** markdown 链接（含图片 {@code ![alt](/files/x)} 与普通 {@code [text](/files/x)}）。 */
    private static final Pattern MD_LINK =
            Pattern.compile("!?\\[([^\\]]*)\\]\\(\\s*(/files/[^)\\s]+)\\s*\\)");
    /** 裸路径（markdown 已覆盖的范围由重叠检查跳过；文件名字符集口径对齐存储落盘名）。 */
    private static final Pattern BARE_PATH = Pattern.compile("/files/[A-Za-z0-9._\\-\\u4e00-\\u9fa5]+");

    private final FeishuChannel feishuChannel;
    private final FileStorageService storage;

    public FeishuMediaForwarder(FeishuChannel feishuChannel, FileStorageService storage) {
        this.feishuChannel = feishuChannel;
        this.storage = storage;
    }

    /** 扫描出的媒体引用（url/原文/本地路径/文件名/分类）。 */
    record MediaRef(String url, String original, Path local, String fileName, String category) {
        boolean forwardable() {
            return local != null && !"unsupported".equals(category);
        }
    }

    /** strip 结果：清理后的正文 + 待发送清单。 */
    record StripResult(String text, List<MediaRef> refs) {
        static final StripResult EMPTY = new StripResult(null, List.of());
    }

    /** strip 内部暂存：引用 + 替换注记 + 原文区间（按 start 排序拼接）。 */
    private record Pending(MediaRef ref, String replacement, int start, int end) {
    }

    /**
     * 快操作剥离：扫描正文里的 {@code /files/...} 引用（markdown 链接优先、裸路径补扫），
     * 可送达的替换为「已随消息发送」注记并收集；不可达（文件不存在/穿越/不支持类型）保留原文。
     * 纯本地操作（无网络），流式 onFinal 可安全调用。
     */
    public StripResult strip(String text) {
        return stripCore(text, storage.getRootPath());
    }

    /** 纯函数核心（storageRoot 注入便于单测）。 */
    static StripResult stripCore(String text, String storageRoot) {
        if (text == null || !text.contains("/files/")) {
            return new StripResult(text, List.of());
        }
        List<Pending> pending = new ArrayList<>();
        // 同 URL 重复出现：注记全部替换，refs 端 distinct 去重只发一次
        List<int[]> taken = new ArrayList<>();
        Matcher md = MD_LINK.matcher(text);
        while (md.find()) {
            String url = md.group(2);
            MediaRef ref = toRef(url, md.group(0), storageRoot);
            if (ref == null) {
                continue; // 解析不了保留原文
            }
            taken.add(new int[]{md.start(), md.end()});
            pending.add(new Pending(ref, replacement(ref), md.start(), md.end()));
        }
        Matcher bare = BARE_PATH.matcher(text);
        outer:
        while (bare.find()) {
            for (int[] r : taken) {
                if (bare.start() < r[1] && bare.end() > r[0]) {
                    continue outer; // 已被 markdown 链接覆盖
                }
            }
            String url = bare.group();
            MediaRef ref = toRef(url, url, storageRoot);
            if (ref == null) {
                continue;
            }
            taken.add(new int[]{bare.start(), bare.end()});
            pending.add(new Pending(ref, replacement(ref), bare.start(), bare.end()));
        }
        if (pending.isEmpty()) {
            return new StripResult(text, List.of());
        }
        // 不可直传的引用（unsupported）不进清单但也不该留死链接？——保留原文，用户至少看得到文件名，
        // 补发失败回执的能力留给日志；此处只按区间拼接可替换部分
        // Stream.toList() 是不可变 List，后面要 sort——必须收集进可变 ArrayList
        List<Pending> replaceable = pending.stream().filter(p -> p.ref().forwardable())
                .collect(java.util.stream.Collectors.toCollection(java.util.ArrayList::new));
        if (replaceable.isEmpty()) {
            return new StripResult(text, List.of());
        }
        replaceable.sort(Comparator.comparingInt(Pending::start));
        StringBuilder sb = new StringBuilder();
        int idx = 0;
        for (Pending p : replaceable) {
            sb.append(text, idx, p.start()).append(p.replacement());
            idx = p.end();
        }
        sb.append(text.substring(idx));
        // 同 URL 重复出现：注记全部替换，refs 按 url 去重只发一次
        //（不能对整条 MediaRef distinct：original 是完整 markdown 串，重复出现时必不相同）
        List<MediaRef> refs = new ArrayList<>();
        Set<String> seenUrls = new HashSet<>();
        for (Pending p : replaceable) {
            if (seenUrls.add(p.ref().url())) {
                refs.add(p.ref());
            }
        }
        return new StripResult(sb.toString(), refs);
    }

    /**
     * 网络层：逐个上传并发送（图片走 image 通道，其余走 file 通道，引用触发消息失败降级普通发送）。
     * 单条失败补发文字回执（strip 已把链接换成注记，失败必须让用户知道媒体没到）。
     * 阻塞方法：流式路径放后台线程调，同步路径在渠道派发线程池内直调。
     */
    public void sendRefs(List<MediaRef> refs, String chatId, String replyToMessageId) {
        if (refs == null || refs.isEmpty()) {
            return;
        }
        for (MediaRef ref : refs) {
            if (!ref.forwardable()) {
                continue;
            }
            try {
                boolean sent = forwardOne(ref, chatId, replyToMessageId);
                if (!sent) {
                    fallback(chatId, ref);
                }
            } catch (Exception e) {
                log.warn("飞书媒体发送异常: {} {}", ref.fileName(), e.getMessage());
                fallback(chatId, ref);
            }
        }
    }

    /** 单条转发：按分类上传 + 发送。返回是否完整送达。 */
    private boolean forwardOne(MediaRef ref, String chatId, String replyToMessageId) {
        if ("image".equals(ref.category())) {
            String key = feishuChannel.uploadImage(ref.local());
            return key != null && feishuChannel.sendImageMessage(chatId, replyToMessageId, key);
        }
        String key = feishuChannel.uploadFile(ref.local(), ref.fileName(), fileTypeOf(ref.fileName()));
        return key != null && feishuChannel.sendFileMessage(chatId, replyToMessageId, key);
    }

    /** 发送失败回执（strip 已替换原链接，回执兜底说明媒体未送达）。 */
    private void fallback(String chatId, MediaRef ref) {
        try {
            feishuChannel.sendText(new ChannelTarget(FeishuChannel.TYPE, chatId),
                    "（媒体发送失败：" + ref.fileName() + "）");
        } catch (Exception e) {
            log.warn("飞书媒体失败回执发送失败: {} {}", ref.fileName(), e.getMessage());
        }
    }

    /** url → 媒体引用；文件不存在/路径越界/类型不支持时 local/category 相应为 null/unsupported（保留原文）。 */
    private static MediaRef toRef(String url, String original, String storageRoot) {
        Path local = resolveLocal(url, storageRoot);
        if (local == null || !Files.isRegularFile(local)) {
            return new MediaRef(url, original, null, url.startsWith("/files/")
                    ? url.substring("/files/".length()) : url, "unsupported");
        }
        String fileName = local.getFileName().toString();
        return new MediaRef(url, original, local, fileName, classify(fileName));
    }

    /**
     * {@code /files/<存储相对路径>} → 存储根下真实路径（静态，便于单测）。
     * URL 解码后归一化，{@code ..} 穿越与越界一律拒绝（返回 null）；解析异常返回 null。
     */
    static Path resolveLocal(String url, String storageRoot) {
        try {
            String rel = url.startsWith("/files/") ? url.substring("/files/".length()) : url;
            rel = java.net.URLDecoder.decode(rel, java.nio.charset.StandardCharsets.UTF_8);
            if (rel.isBlank()) {
                return null;
            }
            Path root = Path.of(storageRoot).toAbsolutePath().normalize();
            Path p = root.resolve(rel).normalize();
            return p.startsWith(root) ? p : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 按扩展名分类：image / audio / video / office（pdf/doc/xls/ppt 家族）/ unsupported。 */
    static String classify(String fileName) {
        String ext = extOf(fileName);
        if (IMAGE_EXTS.contains(ext)) {
            return "image";
        }
        if (AUDIO_EXTS.contains(ext) || VIDEO_EXTS.contains(ext) || DOC_EXTS.contains(ext)) {
            return "file";
        }
        return "unsupported";
    }

    /** 飞书 file_type 映射（官方枚举 opus/mp4/pdf/doc/xls/ppt；其余已在 classify 拦下）。 */
    static String fileTypeOf(String fileName) {
        return switch (extOf(fileName)) {
            case "pdf" -> "pdf";
            case "doc", "docx" -> "doc";
            case "xls", "xlsx" -> "xls";
            case "ppt", "pptx" -> "ppt";
            case "mp4", "mov", "m4v", "avi", "mkv", "webm" -> "mp4";
            default -> "opus"; // 音频家族
        };
    }

    /** 成功后的正文注记（不带 markdown 链接语义，卡片/文本都按纯文本渲染）。 */
    private static String replacement(MediaRef ref) {
        return "image".equals(ref.category())
                ? "[图片已随消息发送]"
                : "[文件已随消息发送：" + ref.fileName() + "]";
    }

    private static String extOf(String fileName) {
        int dot = fileName == null ? -1 : fileName.lastIndexOf('.');
        return dot < 0 ? "" : fileName.substring(dot + 1).toLowerCase();
    }
}
