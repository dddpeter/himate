package top.dddpeter.himate.channel;

import com.lark.oapi.core.response.BaseResponse;
import com.lark.oapi.service.im.v1.model.CreateMessageResp;
import com.lark.oapi.service.im.v1.model.CreateMessageRespBody;
import com.lark.oapi.service.im.v1.model.ReplyMessageResp;
import com.lark.oapi.service.im.v1.model.ReplyMessageRespBody;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * FeishuChannel.extractMessageId 单测（评审 R2 复审）：postInteractive 必须从 SDK 响应
 * 提取真实 om_xxx——回归 null 时空卡撤回必失败、「正在思考…」卡永久残留（变异测可杀）。
 */
class FeishuChannelExtractMessageIdTest {

    @Test
    void create分支提取messageId() {
        CreateMessageResp resp = new CreateMessageResp();
        CreateMessageRespBody body = new CreateMessageRespBody();
        body.setMessageId("om_create_1");
        resp.setData(body);
        assertEquals("om_create_1", FeishuChannel.extractMessageId(resp));
    }

    @Test
    void reply分支提取messageId() {
        ReplyMessageResp resp = new ReplyMessageResp();
        ReplyMessageRespBody body = new ReplyMessageRespBody();
        body.setMessageId("om_reply_1");
        resp.setData(body);
        assertEquals("om_reply_1", FeishuChannel.extractMessageId(resp));
    }

    @Test
    void data为空或未知类型回退null() {
        assertNull(FeishuChannel.extractMessageId(new CreateMessageResp()), "data 未设置 → null");
        assertNull(FeishuChannel.extractMessageId(new BaseResponse<Object>() {
        }), "非 create/reply 类型 → null");
    }
}
