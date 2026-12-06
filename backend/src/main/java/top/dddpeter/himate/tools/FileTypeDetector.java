package top.dddpeter.himate.tools;

/**
 * 上传文件的类型判定（纯函数，便于单测）。
 *
 * <p>只做「扩展名 → 内部类型标记」与「扩展名 → MIME」两件事：
 * 内部类型标记决定后续链路（文档解析 / 多模态图片 / 未知），MIME 用于视觉模型的图片输入。
 */
public final class FileTypeDetector {

    /** 内部类型：文档问答（PDF/Word/PPT/纯文本）。 */
    public static final String TYPE_DOCUMENT = "document";
    /** 内部类型：图片（多模态理解）。 */
    public static final String TYPE_IMAGE = "image";
    /** 内部类型：无法识别。 */
    public static final String TYPE_UNKNOWN = "unknown";

    private FileTypeDetector() {
    }

    /**
     * 判定内部类型：pdf / word / ppt / txt 或 image（多模态），否则 unknown。
     *
     * <p>注意返回值沿用既有语义（pdf/word/ppt/txt 是文档解析器的入参），
     * 图片统一返回 {@link #TYPE_IMAGE}，由调用方分流到多模态链路。
     */
    public static String guess(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return TYPE_UNKNOWN;
        }
        String lower = fileName.toLowerCase();
        if (lower.endsWith(".pdf")) {
            return "pdf";
        }
        if (lower.endsWith(".docx") || lower.endsWith(".doc")) {
            return "word";
        }
        if (lower.endsWith(".pptx") || lower.endsWith(".ppt")) {
            return "ppt";
        }
        if (lower.endsWith(".txt")) {
            return "txt";
        }
        if (isImageFile(lower)) {
            return TYPE_IMAGE;
        }
        return TYPE_UNKNOWN;
    }

    /** 是否图片扩展名。 */
    public static boolean isImageFile(String fileName) {
        if (fileName == null) {
            return false;
        }
        String lower = fileName.toLowerCase();
        return lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg")
                || lower.endsWith(".webp") || lower.endsWith(".gif");
    }

    /** 图片 MIME（未知图片扩展名回退 image/png）。 */
    public static String imageMimeType(String fileName) {
        String lower = fileName == null ? "" : fileName.toLowerCase();
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (lower.endsWith(".webp")) {
            return "image/webp";
        }
        if (lower.endsWith(".gif")) {
            return "image/gif";
        }
        return "image/png";
    }
}
