package top.dddpeter.himate.a2a;

import org.springframework.stereotype.Service;
import top.dddpeter.himate.skills.SkillRegistry;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Agent Card 动态生成（PLAN-A2A）：url 按请求 Host 头拼（桌面版端口漂移不写死），
 * skills = 内置能力表 + SkillRegistry 已启用技能。
 */
@Service
public class A2aAgentCardService {

    private final SkillRegistry skillRegistry;

    public A2aAgentCardService(SkillRegistry skillRegistry) {
        this.skillRegistry = skillRegistry;
    }

    /** 生成 Agent Card（A2A v1.0，PLAN-A2A-V1 #1）：supportedInterfaces 为权威字段，url 保留给 pre-1.0 客户端。 */
    public Map<String, Object> card(String scheme, String host) {
        String url = (scheme == null ? "http" : scheme) + "://" + (host == null ? "127.0.0.1" : host) + "/a2a";
        Map<String, Object> iface = new LinkedHashMap<>();
        iface.put("url", url);
        iface.put("protocolBinding", "JSONRPC");
        iface.put("protocolVersion", "1.0");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", "HiMate");
        m.put("description", "Personal Agent：对话、文档问答、联网调研、文件与本地命令执行");
        m.put("url", url);
        m.put("version", "0.3.12");
        m.put("supportedInterfaces", List.of(iface));
        m.put("capabilities", Map.of("streaming", true, "pushNotifications", false, "stateTransitionHistory", true));
        m.put("defaultInputModes", List.of("text/plain"));
        m.put("defaultOutputModes", List.of("text/plain", "application/json"));
        m.put("securitySchemes", Map.of("bearer", Map.of("type", "http", "scheme", "bearer")));
        m.put("security", List.of(Map.of("bearer", List.of())));
        m.put("skills", A2aProtocolMapper.skills(skillRegistry.active()));
        return m;
    }
}
