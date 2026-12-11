package top.dddpeter.himate.channel;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;

/**
 * 附件类型判定（DESIGN-FEISHU-ATTACHMENTS §3.4 / D4）。
 *
 * <p><b>MIME 嗅探优先</b>：按 magic bytes 判定真实类型，判不出才回退文件名扩展名，
 * 两者都判不出才回落 {@code bin}。嗅探优先于文件名——名为 {@code photo.jpg} 实为 PDF
 * 字节的文件按 {@code .pdf} 落盘（D4：把类型判定从「猜」变成「验」）。
 *
 * <p>magic bytes 表手写，不引第三方依赖（保持后端依赖精简；DESIGN §五 风险缓解项）。
 */
public final class AttachmentMime {

    /** 可执行文件与脚本扩展名黑名单（拒绝落盘，避免上游投递可执行载荷）。 */
    private static final Set<String> BLOCKED_EXTENSIONS = Set.of(
            "exe", "dll", "bat", "cmd", "ps1", "sh", "com", "scr", "msi", "jar");

    /** 可执行载荷的 MIME 黑名单（内容嗅探命中即拒收，与文件名无关）。 */
    private static final Set<String> BLOCKED_MIMES = Set.of(
            "application/x-msdownload",
            "application/x-dosexec",
            "application/vnd.microsoft.portable-executable",
            "application/x-msdos-program",
            "application/x-executable",
            "application/x-elf",
            "application/x-sh",
            "application/x-shellscript",
            "text/x-shellscript",
            "text/x-sh");

    /** MIME → 扩展名映射（嗅探命中后据此定扩展名）。 */
    private static final Map<String, String> MIME_TO_EXT = Map.ofEntries(
            Map.entry("image/png", "png"),
            Map.entry("image/jpeg", "jpg"),
            Map.entry("image/gif", "gif"),
            Map.entry("image/webp", "webp"),
            Map.entry("image/bmp", "bmp"),
            Map.entry("image/tiff", "tiff"),
            Map.entry("image/x-icon", "ico"),
            Map.entry("application/pdf", "pdf"),
            Map.entry("application/zip", "zip"),
            Map.entry("application/gzip", "gz"),
            Map.entry("application/msword", "doc"),
            Map.entry("application/vnd.ms-excel", "xls"),
            Map.entry("application/vnd.ms-powerpoint", "ppt"),
            Map.entry("application/vnd.openxmlformats-officedocument.wordprocessingml.document", "docx"),
            Map.entry("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "xlsx"),
            Map.entry("application/vnd.openxmlformats-officedocument.presentationml.presentation", "pptx"),
            Map.entry("application/json", "json"),
            Map.entry("application/xml", "xml"),
            Map.entry("text/plain", "txt"),
            Map.entry("text/csv", "csv"),
            Map.entry("text/markdown", "md"),
            Map.entry("text/html", "html"),
            Map.entry("video/mp4", "mp4"),
            Map.entry("video/quicktime", "mov"),
            Map.entry("audio/mpeg", "mp3"),
            Map.entry("audio/ogg", "ogg"),
            Map.entry("audio/wav", "wav"));

    private AttachmentMime() {
    }

    /**
     * 按 magic bytes 判定 MIME；判不出返回空串。
     *
     * @param data 文件字节（可为空）
     * @return MIME（如 {@code image/png}）；判不出返回 {@code ""}
     */
    public static String sniff(byte[] data) {
        if (data == null || data.length == 0) {
            return "";
        }
        // OOXML 家族先判：docx/xlsx/pptx 都是 zip 容器，靠容器内的特征条目名区分
        String office = sniffOffice(data);
        if (!office.isEmpty()) {
            return office;
        }
        if (startsWith(data, 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A)) {
            return "image/png";
        }
        if (startsWith(data, 0xFF, 0xD8, 0xFF)) {
            return "image/jpeg";
        }
        if (startsWith(data, 'G', 'I', 'F', '8')) {
            return "image/gif";
        }
        if (startsWith(data, 'R', 'I', 'F', 'F') && matchesAt(data, 8, "WEBP")) {
            return "image/webp";
        }
        if (startsWith(data, 'B', 'M')) {
            return "image/bmp";
        }
        if (startsWith(data, '%', 'P', 'D', 'F')) {
            return "application/pdf";
        }
        if (startsWith(data, 'P', 'K', 0x03, 0x04)) {
            return "application/zip";
        }
        if (matchesAt(data, 4, "ftyp")) {
            return "video/mp4";
        }
        if (startsWith(data, 'O', 'g', 'g', 'S')) {
            return "audio/ogg";
        }
        if (startsWith(data, 'I', 'D', '3')) {
            return "audio/mpeg";
        }
        if (startsWith(data, 0x1F, 0x8B)) {
            return "application/gzip";
        }
        // 可执行载荷：PE（Windows）与 ELF（Linux）——命中即被 isBlockedFile 拒收
        if (startsWith(data, 'M', 'Z')) {
            return "application/x-msdownload";
        }
        if (startsWith(data, 0x7F, 'E', 'L', 'F')) {
            return "application/x-executable";
        }
        return "";
    }

    /**
     * 落盘扩展名：先看文件名末段的扩展名（合法且不在黑名单），没有再按 MIME 映射。
     *
     * @param fileName 原始文件名（可为空）
     * @param mime     MIME（可为空）
     * @return 扩展名（小写、无点）；判不出返回空串
     */
    public static String extensionFor(String fileName, String mime) {
        String ext = extensionFromName(fileName);
        if (!ext.isEmpty() && !isBlockedExtension(ext)) {
            return ext;
        }
        return extensionForMime(mime);
    }

    /**
     * 落盘扩展名最终口径（D4）：<b>嗅探优先</b>——嗅探出的 MIME 决定扩展名；
     * 嗅探不出才回退文件名扩展名（合法且不在黑名单）；都没有则 {@code bin}。
     */
    public static String resolveExtension(String fileName, byte[] data) {
        String mime = sniff(data);
        if (!mime.isEmpty()) {
            String byMime = extensionForMime(mime);
            if (!byMime.isEmpty() && !isBlockedExtension(byMime)) {
                return byMime;
            }
        }
        String ext = extensionFromName(fileName);
        if (!ext.isEmpty() && !isBlockedExtension(ext)) {
            return ext;
        }
        return "bin";
    }

    /** 可执行文件/脚本扩展名是否在黑名单（大小写与前导点不敏感）。 */
    public static boolean isBlockedExtension(String ext) {
        if (ext == null) {
            return false;
        }
        String e = ext.trim().toLowerCase();
        if (e.startsWith(".")) {
            e = e.substring(1);
        }
        return BLOCKED_EXTENSIONS.contains(e);
    }

    /**
     * 该附件是否属于<b>必须拒收</b>的类型（可执行文件与脚本，DESIGN §3.4 白名单口径）。
     *
     * <p>两条判据：①原始文件名的扩展名在黑名单；②内容嗅探出的 MIME 是可执行载荷。
     * ②不可省——文件名可以随便改，只有 magic bytes 骗不过去。
     *
     * <p>注意：不能拿 {@link #resolveExtension} 的结果来判黑名单——它内部已把黑名单扩展名
     * 过滤成 {@code bin}，事后查永远查不中（这是本方法存在的原因）。
     */
    public static boolean isBlockedFile(String fileName, byte[] data) {
        return isBlockedExtension(extensionFromName(fileName)) || BLOCKED_MIMES.contains(sniff(data));
    }

    /** MIME → 扩展名；未知 MIME 返回空串。 */
    private static String extensionForMime(String mime) {
        if (mime == null || mime.isBlank()) {
            return "";
        }
        String key = mime.trim().toLowerCase();
        int semi = key.indexOf(';');
        if (semi > 0) {
            key = key.substring(0, semi).trim();
        }
        return MIME_TO_EXT.getOrDefault(key, "");
    }

    /** 文件名末段的字母数字扩展名（防注入口径与 FileStorageService 一致）；无合法扩展名返回空串。 */
    private static String extensionFromName(String fileName) {
        if (fileName == null) {
            return "";
        }
        String name = fileName.trim();
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) {
            return "";
        }
        String raw = name.substring(dot + 1).toLowerCase().trim();
        return raw.matches("[a-z0-9]{1,10}") ? raw : "";
    }

    /** OOXML 家族嗅探：zip 容器里的特征条目名（docx/xlsx/pptx 的区分点）。 */
    private static String sniffOffice(byte[] data) {
        if (!startsWith(data, 'P', 'K')) {
            return "";
        }
        if (containsAscii(data, "word/document.xml")) {
            return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
        }
        if (containsAscii(data, "xl/workbook.xml")) {
            return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
        }
        if (containsAscii(data, "ppt/presentation.xml")) {
            return "application/vnd.openxmlformats-officedocument.presentationml.presentation";
        }
        return "";
    }

    /** 字节序列是否以给定前缀开头。 */
    private static boolean startsWith(byte[] data, int... prefix) {
        if (data.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if ((data[i] & 0xFF) != (prefix[i] & 0xFF)) {
                return false;
            }
        }
        return true;
    }

    /** 指定偏移处是否匹配 ASCII 串。 */
    private static boolean matchesAt(byte[] data, int offset, String text) {
        byte[] target = text.getBytes(StandardCharsets.US_ASCII);
        if (offset < 0 || data.length < offset + target.length) {
            return false;
        }
        for (int i = 0; i < target.length; i++) {
            if (data[offset + i] != target[i]) {
                return false;
            }
        }
        return true;
    }

    /** 字节序列里是否含 ASCII 串（zip 容器内的条目名是明文）。 */
    private static boolean containsAscii(byte[] data, String text) {
        byte[] target = text.getBytes(StandardCharsets.US_ASCII);
        int len = target.length;
        if (len == 0 || data.length < len) {
            return false;
        }
        int last = data.length - len;
        for (int i = 0; i <= last; i++) {
            if (data[i] != target[0]) {
                continue;
            }
            int j = 1;
            while (j < len && data[i + j] == target[j]) {
                j++;
            }
            if (j == len) {
                return true;
            }
        }
        return false;
    }
}
