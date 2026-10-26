package com.example.digitalemployee.media;

/**
 * 媒体生成能力类型。
 *
 * <p>每个 {@link MediaProvider} 声明自己支持的能力集合，编排层按能力查找 provider。
 * 新增能力类型只需在此枚举追加，不影响已有 provider。
 */
public enum MediaCapability {
    /** 文生图。 */
    IMAGE,
    /** 文本转语音。 */
    TTS,
    /** PPT/演示文稿生成。 */
    PPT
}
