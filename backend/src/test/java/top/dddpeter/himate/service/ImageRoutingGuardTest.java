package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 画图路由双守门：
 * 1) 结构图排除——「画一张线框图/架构图」语义是分析+绘制结构图，走 chat 不走文生图
 *    （事故案例：润色器反问架构细节，整段问句被当描述喂给文生图产出废图）；
 * 2) 润色守门——润色器输出澄清提问视为违约，降级用用户原话。
 */
class ImageRoutingGuardTest {

    // ==================== isStructureDiagramRequest ====================

    @Test
    void 结构图请求命中排除() {
        assertTrue(HiMateService.isStructureDiagramRequest("画一张线框图准确描述我们这个软件的架构"),
                "本次事故原话必须命中");
        assertTrue(HiMateService.isStructureDiagramRequest("帮我画一张系统架构图"));
        assertTrue(HiMateService.isStructureDiagramRequest("画个登录流程图"));
        assertTrue(HiMateService.isStructureDiagramRequest("绘制微服务时序图"));
        assertTrue(HiMateService.isStructureDiagramRequest("用mermaid画一张思维导图"));
        assertTrue(HiMateService.isStructureDiagramRequest("画一张数据库ER图"));
        assertTrue(HiMateService.isStructureDiagramRequest("draw a UML class diagram"),
                "英文 uml 词命中");
    }

    @Test
    void 普通画图请求不误伤() {
        assertFalse(HiMateService.isStructureDiagramRequest("帮我画一张猫"), "纯物象生图不受影响");
        assertFalse(HiMateService.isStructureDiagramRequest("画一张赛博朋克风格的城市海报"));
        assertFalse(HiMateService.isStructureDiagramRequest("生成一张头像"));
        assertFalse(HiMateService.isStructureDiagramRequest("图神经网络是什么"), "无画图词，双条件不满足");
        assertFalse(HiMateService.isStructureDiagramRequest(null));
    }

    @Test
    void 单独结构图词不触发排除() {
        // 没有画图词就不是本守门的事——比如「解释一下架构图和部署图的区别」是纯问答，
        // classifyIntent 本就不会命中 IMAGE_KEYS 进媒体
        assertFalse(HiMateService.isStructureDiagramRequest("解释一下架构图和部署图的区别"));
    }

    // ==================== looksLikeClarification ====================

    @Test
    void 澄清提问被识别() {
        assertTrue(HiMateService.looksLikeClarification(
                "我很乐意帮你画线框图！不过我需要先了解你们软件的架构信息。请提供以下内容：1. 系统组成"),
                "本次事故润色器的真实输出必须被拦下");
        assertTrue(HiMateService.looksLikeClarification("请描述想要的画面风格"));
        assertTrue(HiMateService.looksLikeClarification("你需要哪些信息？"));
        assertTrue(HiMateService.looksLikeClarification("想要什么内容的插画？"), "含问号");
        assertTrue(HiMateService.looksLikeClarification("What style do you want?"), "英文问号");
    }

    @Test
    void 正常生图描述不误拦() {
        assertFalse(HiMateService.looksLikeClarification("一只橘猫坐在窗台上看雨，暖色调，电影质感光影"));
        assertFalse(HiMateService.looksLikeClarification("赛博朋克风格的未来城市夜景，霓虹灯，雨后街道倒影"));
        assertFalse(HiMateService.looksLikeClarification(""));
        assertFalse(HiMateService.looksLikeClarification(null));
    }
}
