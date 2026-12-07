package top.dddpeter.himate.cron;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import top.dddpeter.himate.db.CronJobStore;
import top.dddpeter.himate.model.ChatResponse;
import top.dddpeter.himate.memory.SessionMessageStore;
import top.dddpeter.himate.tools.HitlPolicyService;
import top.dddpeter.himate.service.HiMateService;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** cron AGENT 投递语义单测（评审 C2）：chat 失败时不得残留任何消息副本。 */
class CronDeliveryTest {

    private CronJobStore.CronJob agentJob() {
        return new CronJobStore.CronJob("j1", "任务", "* * * * *", "s1", "做点事", "AGENT", null, true, 0, "", "", 0);
    }

    @Test
    void chat失败落一条失败通知气泡() {
        SessionMessageStore ms = Mockito.mock(SessionMessageStore.class);
        HiMateService hs = Mockito.mock(HiMateService.class);
        HitlPolicyService hp = Mockito.mock(HitlPolicyService.class);
        when(hp.policyOf("s1")).thenReturn(new HitlPolicyService.Policy("auto", List.of()));
        when(hs.chat(any())).thenReturn(ChatResponse.error("该会话正在处理上一个请求", "s1"));
        when(ms.load(anyString())).thenAnswer(inv -> new ArrayList<>());
        CronDelivery d = new CronDelivery(ms, hs, hp);

        CronDelivery.Result r = d.deliver(agentJob());

        assertFalse(r.ok());
        // 评审 C2：不落孤儿用户气泡；易用性：落一条独立的失败通知（role=assistant）
        org.mockito.ArgumentCaptor<List<Object>> captor = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(ms, times(1)).save(eq("s1"), captor.capture());
        Map<String, Object> notice = lastMessage(captor.getValue());
        assertEquals("assistant", notice.get("role"));
        assertTrue(String.valueOf(notice.get("content")).contains("失败"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> lastMessage(List<Object> messages) {
        return (Map<String, Object>) messages.get(messages.size() - 1);
    }

    @Test
    void chat成功落用户与助手副本() {
        SessionMessageStore ms = Mockito.mock(SessionMessageStore.class);
        HiMateService hs = Mockito.mock(HiMateService.class);
        HitlPolicyService hp = Mockito.mock(HitlPolicyService.class);
        when(hp.policyOf("s1")).thenReturn(new HitlPolicyService.Policy("auto", List.of()));
        ChatResponse ok = ChatResponse.builder().type("text").content("搞定").sessionId("s1").build();
        when(hs.chat(any())).thenReturn(ok);
        when(ms.load(anyString())).thenAnswer(inv -> new ArrayList<>());
        CronDelivery d = new CronDelivery(ms, hs, hp);

        CronDelivery.Result r = d.deliver(agentJob());

        assertTrue(r.ok());
        org.mockito.ArgumentCaptor<List<Object>> captor = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(ms, Mockito.times(2)).save(eq("s1"), captor.capture());
        List<List<Object>> saves = captor.getAllValues();
        assertEquals("user", roleOf(saves.get(0)));
        assertEquals("assistant", roleOf(saves.get(1)));
    }

    @SuppressWarnings("unchecked")
    private static String roleOf(List<Object> messages) {
        var first = (java.util.Map<String, Object>) messages.get(messages.size() - 1);
        return String.valueOf(first.get("role"));
    }
}
